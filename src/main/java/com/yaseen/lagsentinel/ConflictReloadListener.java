package com.yaseen.lagsentinel;

import net.fabricmc.fabric.api.resource.IdentifiableResourceReloadListener;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.*;
import net.minecraft.util.profiling.ProfilerFiller;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** The resource manager is used only within its reload lifecycle, on the preparation executor. */
final class ConflictReloadListener implements IdentifiableResourceReloadListener {
    private final boolean client;
    ConflictReloadListener(boolean client){this.client=client;}
    @Override public ResourceLocation getFabricId() {
        return ResourceLocation.fromNamespaceAndPath(LagSentinel.MODID, client ? "client_conflict_audit" : "server_conflict_audit");
    }
    @Override public CompletableFuture<Void> reload(PreparationBarrier barrier, ResourceManager manager,
            ProfilerFiller preparationsProfiler, ProfilerFiller reloadProfiler,
            Executor backgroundExecutor, Executor gameExecutor) {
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
            ResourceLocation key=ResourceLocation.tryParse(id);
            return key==null?Optional.empty():manager.getResource(key).map(ResourceBlob::new);
        }
    }
}
