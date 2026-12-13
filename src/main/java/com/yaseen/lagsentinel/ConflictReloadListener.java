package com.yaseen.lagsentinel;

import net.fabricmc.fabric.api.resource.IdentifiableResourceReloadListener;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** The resource manager is used only within its reload lifecycle, on the preparation executor. */
final class ConflictReloadListener implements IdentifiableResourceReloadListener {
    private final boolean client;
    ConflictReloadListener(boolean client){this.client=client;}
    @Override public Identifier getFabricId() {
        return Identifier.fromNamespaceAndPath(LagSentinel.MODID,
                client ? "conflict_reload_client" : "conflict_reload_server");
    }
    @Override public CompletableFuture<Void> reload(SharedState state, Executor backgroundExecutor,
            PreparationBarrier barrier, Executor gameExecutor) {
        ResourceManager manager = state.resourceManager();
        return CompletableFuture.runAsync(()->{
            if(DiagnosticsConfig.conflictDetection() && DiagnosticsConfig.conflictResourceAudit())
                ConflictDiagnostics.audit(new ResourceView(manager),client);
        },backgroundExecutor).thenCompose(barrier::wait);
    }
    private record ResourceBlob(Resource resource) implements ConflictResourceAudit.Blob {
        public String pack(){return resource.sourcePackId();}
        public InputStream open() throws IOException{return resource.open();}
    }
    private record ResourceView(ResourceManager manager) implements ConflictResourceAudit.View {
        public Map<String,List<ConflictResourceAudit.Blob>> stacks(String folder,String suffix) {
            Map<String,List<ConflictResourceAudit.Blob>> out=new TreeMap<>();
            manager.listResourceStacks(folder, id->id.getPath().endsWith(suffix)).forEach((id,stack)->{
                List<ConflictResourceAudit.Blob> blobs=new ArrayList<>();
                for(Resource r:stack)blobs.add(new ResourceBlob(r));
                out.put(id.toString(),List.copyOf(blobs));
            });return out;
        }
        public Optional<ConflictResourceAudit.Blob> find(String id) {
            Identifier key=Identifier.tryParse(id);
            return key==null?Optional.empty():manager.getResource(key).map(ResourceBlob::new);
        }
    }
}
