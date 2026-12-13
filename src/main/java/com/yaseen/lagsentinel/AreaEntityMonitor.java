package com.yaseen.lagsentinel;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Entity glitch detection and explosion evidence.
 *
 * <p>1.0.0 privacy: the player-relative half of this class was removed entirely - the +/-10
 * block near-entity cube, its per-second ENTITY_SNAPSHOT census and the LAG_AREA_* incident rows.
 * A roster of entities around the player, with positions relative to the player, describes the
 * player's base and movements; it never attributed a single freeze to a mod. Observers exist only to
 * decide whether an explosion is close enough to be worth recording - that decision never reaches the
 * log. Entity glitch detection is unchanged: it describes entities, not the person playing.
 */
final class AreaEntityMonitor {
    private static final AtomicLong IDS = new AtomicLong();
    private static final Map<String, State> STATES = new ConcurrentHashMap<>();
    private static long session = -1;
    private AreaEntityMonitor() {}

    /** Where an explosion check is anchored. The anchor itself is never written. */
    record Observer(String dimension, int chunkX, int chunkZ, int radius) {
        static Observer of(Player p, int radius) {
            return new Observer(p.level().dimension().identifier().toString(),
                    p.chunkPosition().x(), p.chunkPosition().z(), Math.max(0, radius));
        }
        boolean contains(String dim, int cx, int cz, int r) {
            return dimension.equals(dim) && Math.abs((long)cx-chunkX) <= r && Math.abs((long)cz-chunkZ) <= r;
        }
    }
    private static final class Incident {
        final long id, onset, detected;
        final String reason;
        Incident(long id,long onset,long detected,String reason) {this.id=id;this.onset=onset;this.detected=detected;this.reason=reason;}
    }
    private static final class State {
        volatile List<Observer> observers=List.of();
        long scanNs;
        Incident active;
        long lastHitchNs=Long.MIN_VALUE;
        long lastCompletedOnset=Long.MIN_VALUE, lastCompletedThrough=Long.MIN_VALUE;
    }
    private static synchronized void ensureSession() {
        if (session != DiagnosticsLog.sessionId()) {
            STATES.clear(); session=DiagnosticsLog.sessionId();
        }
    }
    static void reset(String side) { STATES.remove(side); }

    static void begin(String side, List<Observer> observers, long now) {
        ensureSession();
        State state=STATES.computeIfAbsent(side,k->new State());
        state.observers=List.copyOf(observers); state.scanNs=now;
        EntityGlitchDetector.beginScan(side, DiagnosticsLog.sessionId());
    }

    /** Glitch check only. Nothing about the entity is cached for incident snapshots any more. */
    static void capture(String side, Entity e) {
        State state=STATES.get(side);
        if (state==null) return;
        UUID uuid=e.getUUID();
        String type=LagSentinel.entityTypeId(e);
        double ex=e.getX(), ey=e.getY(), ez=e.getZ();
        var delta=e.getDeltaMovement();
        double vx=delta.x, vy=delta.y, vz=delta.z;
        double health=e instanceof LivingEntity l?l.getHealth():Double.NaN;
        double maxHealth=e instanceof LivingEntity l?l.getMaxHealth():Double.NaN;
        EntityGlitchDetector.Glitch glitch=EntityGlitchDetector.observe(side,uuid,type,ex,ey,ez,vx,vy,vz,
                e instanceof LivingEntity,health,maxHealth,e.isAlive(),e.tickCount,state.scanNs);
        if(glitch!=null) DiagnosticsLog.log("ENTITY_GLITCH side="+side+" type="+type+" rule="+glitch.rule()
                +" "+glitch.detail()+" verdict=STRONG");
        // nan_position and duplicate_uuid crash the game or corrupt the world: they warn red, the rest yellow
        if(glitch!=null) WarningSystem.glitch(side, glitch.rule(), type,
                glitch.detail());
    }
    static void end(String side) {
        State state=STATES.get(side);if(state==null)return;
        EntityGlitchDetector.endScan(side);
    }

    private static String fmt(double value) {
        return Double.isNaN(value) ? "unknown" : String.format(Locale.ROOT, "%.2f", value);
    }

    static void start(String side,long onset,long detected,String reason) {
        State state=STATES.get(side);if(state==null)return;
        synchronized(state) {
            // Consecutive hitches belong to one incident. Only five seconds of recovery close it.
            state.lastHitchNs = Math.max(state.lastHitchNs, detected);
            if(state.active!=null || onset<=state.lastCompletedOnset || onset<=state.lastCompletedThrough)return;
            state.active=new Incident(IDS.incrementAndGet(),onset,detected,reason);
        }
        // the incident window is still tracked so pending()/finish() keep their meaning; nothing is
        // written here since the LAG_AREA_* rows were removed
    }
    static boolean pending(String side) {
        State state=STATES.get(side);if(state==null)return false;
        synchronized(state){return state.active!=null;}
    }
    static void finish(String side,long recovered) {
        State state=STATES.get(side);if(state==null)return;
        synchronized(state) {
            if(state.active==null)return;
            if (state.lastHitchNs != Long.MIN_VALUE && recovered - state.lastHitchNs < 5_000_000_000L) return;
            state.lastCompletedOnset=state.active.onset;state.lastCompletedThrough=state.active.detected;state.active=null;
        }
    }
    static void completedHitch(String side,long onset,long recovered,String reason) {
        start(side,onset,recovered,reason); // watchdog might already have opened the incident
    }

    static void explosionSound(String dimension, double x, double y, double z, String soundId) {
        State state=STATES.get("client");if(state==null)return;
        int cx=(int)Math.floor(x/16.0),cz=(int)Math.floor(z/16.0);
        for(Observer observer:state.observers) {
            if(!observer.contains(dimension,cx,cz,observer.radius))continue;
            // privacy: the containment decision stays inside the mod - the log carries no observer
            // identity, no blast position and no distance to the player
            DiagnosticsLog.log("OBSERVED_EXPLOSION_SOUND side=client"
                +" sound_id="+DiagnosticsLog.clean(soundId)+" evidence=sound_only detonation_confirmed=false");
            break;
        }
    }

    static void explosion(String side, String dimension, double x,double y,double z,float radius,
                          String source,int blocks,int entities,boolean cancelled) {
        State state=STATES.get(side);if(state==null)return;
        for(Observer observer:state.observers) {
            int cx=(int)Math.floor(x/16.0),cz=(int)Math.floor(z/16.0);
            if(!observer.contains(dimension,cx,cz,observer.radius))continue;
            if("server".equals(side)) {
                // the server-side blast feeds the EXPLOSION_INCIDENT builder directly; position and
                // source stay inside the mod, so the incident line carries evidence without a place
                LogPolicy.noteServerExplosion(x, y, z, source, blocks, entities, System.currentTimeMillis());
            } else {
                DiagnosticsLog.log("OBSERVED_EXPLOSION side="+side
                        +" radius="+(Float.isNaN(radius)?"unknown":radius)+" source="+source+" affected_blocks="+blocks+" affected_entities="+entities
                        +" cancelled="+cancelled);
            }
            break;
        }
    }
}
