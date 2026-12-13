package com.yaseen.lagsentinel;

import com.google.gson.*;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;

/** Validates the effective resource view, including external packs, without touching game objects. */
final class ConflictResourceAudit {
    interface View {
        Map<String,List<Blob>> stacks(String folder, String suffix);
        Optional<Blob> find(String id);
    }
    interface Blob { String pack(); InputStream open() throws IOException; }
    private static final java.util.regex.Pattern REFERENCE_FIELD=java.util.regex.Pattern.compile("referenced_by=([a-z0-9_.-]+:[a-z0-9_./-]+(?:\\.json)?)");
    private static final java.util.regex.Pattern RESOURCE_REFERENCE=java.util.regex.Pattern.compile("[a-z0-9_.-]+:(?:models|blockstates|advancements|recipes|loot_tables|tags/[a-z0-9_]+)/[a-z0-9_./-]+\\.json");
    private final View view;
    private final Consumer<ConflictFinding> sink;
    private final Map<String,JsonObject> models = new HashMap<>();
    private final Set<String> referencedModels = new HashSet<>();
    private final Set<String> templateModels = new HashSet<>();
    private final Set<String> invalidModels = new HashSet<>();
    private record Cached(String hash, JsonObject json, String error) {}
    private final Map<String,Cached> cache = new HashMap<>();
    private final IdentityHashMap<Blob,String> sourceKeys = new IdentityHashMap<>();
    private final Map<String,Blob> effective = new HashMap<>();
    private final Map<String,Optional<Blob>> lookups = new HashMap<>();
    private int cacheHits, resourcesListed, resourcesVisited, unknownLoaders;
    private final Set<String> limitReasons = new TreeSet<>();
    private int reads;
    private long bytesRead;
    private boolean limited;
    private final long deadline = System.nanoTime() + 60_000_000_000L;
    private static final int LIMIT = 120_000, BYTE_LIMIT = 2 * 1024 * 1024;
    ConflictResourceAudit(View view, Consumer<ConflictFinding> sink) {this.view=view;this.sink=sink;}
    void run(boolean client) {
        if(client) {
            auditStacks("models",".json",false); auditStacks("blockstates",".json",false);
            auditStacks("textures",".png",false); auditStacks("atlases",".json",false);
            for (JsonObject obj : models.values()) if (obj.has("parent") && obj.get("parent").isJsonPrimitive()) {
                String parent = modelId(obj.get("parent").getAsString());
                if (parent != null) templateModels.add(parent);
            }
            for(String model:new ArrayList<>(models.keySet())) {
                if (limited || System.nanoTime() > deadline) {limit("time_or_prior_budget");break;}
                if (models.get(model) != null && models.get(model).has("loader")) {
                    inspectCustom(model,models.get(model));continue;
                }
                Map<String,String> textures = new LinkedHashMap<>();
                if (!resolveModel(model, new LinkedHashSet<>(), textures,0)) {
                    finding("CUSTOM_MODEL_CHAIN_SKIPPED",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                            model,List.of(),"custom_loader_in_parent_chain","vanilla_texture_semantics_not_assumed");
                    continue;
                }
                if (templateModels.contains(model) && !referencedModels.contains(model) && !model.contains(":models/item/")) {
                    finding("MODEL_TEMPLATE_DEFERRED",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.OBSERVED,
                            model,List.of(),"parent_template_validated_in_child_context","unbound_parent_variables_are_not_missing_child_textures");
                    continue;
                }
                for(String key:textures.keySet()) resolveTexture(model,key,textures,new HashSet<>());
                JsonElement elements = inheritedElements(model,new HashSet<>(),0);
                if(elements!=null) inspectFaces(model,elements,textures);
            }
        } else {
            // 1.20.1 uses plural recipes/loot_tables. Tags merge unless replace:true.
            auditStacks("recipes",".json",false); auditStacks("loot_tables",".json",false);
            auditStacks("tags",".json",true); auditStacks("advancements",".json",false);
        }
        if(limited) finding("RESOURCE_AUDIT_LIMIT",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                "resource_reload",List.of(),"reasons="+String.join(",",limitReasons)+",listed="+resourcesListed+",visited="+resourcesVisited,"partial_scan_not_proof_of_no_errors");
    }
    private void limit(String reason) {limited=true;limitReasons.add(reason);}
    private Optional<Blob> find(String id) {
        if(effective.containsKey(id))return Optional.of(effective.get(id));
        return lookups.computeIfAbsent(id,view::find);
    }
    private Cached data(String id,Blob blob) throws IOException {
        String key=sourceKeys.computeIfAbsent(blob,b->id+"|"+b.pack()+"|lookup");
        Cached existing=cache.get(key);if(existing!=null){cacheHits++;return existing;}
        if(reads>=LIMIT || bytesRead>256L*1024*1024 || System.nanoTime()>deadline) {
            limit(reads>=LIMIT?"distinct_read_budget":bytesRead>256L*1024*1024?"byte_budget":"time_budget");throw new IOException("audit_budget");
        }
        reads++;
        // Cooperative pauses on the reload preparation executor, never the game thread.
        if (reads%256==0) {java.util.concurrent.locks.LockSupport.parkNanos(500_000L);if(Thread.currentThread().isInterrupted()){limit("interrupted");throw new IOException("interrupted");}}
        Cached result;
        try(InputStream in=blob.open()) {
            boolean png=id.endsWith(".png");byte[] b=in.readNBytes(png?33:BYTE_LIMIT+1);bytesRead+=b.length;
            if(!png && b.length>BYTE_LIMIT){limit("resource_size_budget");throw new IOException("resource_size_budget");}
            if(png) result=new Cached(null,null,ConflictScanner.validPngHeader(b)?null:"invalid_png_header");
            else {
                String hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
                try {
                    JsonElement e=JsonParser.parseString(new String(b,java.nio.charset.StandardCharsets.UTF_8));
                    result=e.isJsonObject()?new Cached(hash,e.getAsJsonObject(),null):new Cached(hash,null,"expected_object");
                }catch(RuntimeException e){result=new Cached(hash,null,e.getClass().getSimpleName()+":"+Objects.toString(e.getMessage(),"unknown"));}
            }
        }catch(IOException e){result=new Cached(null,null,e.getClass().getSimpleName());}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IOException(impossible);}
        cache.put(key,result);
        return result;
    }
    private void auditStacks(String folder,String suffix,boolean tag) {
        Map<String,List<Blob>> stacks=view.stacks(folder,suffix);
        resourcesListed+=stacks.size();
        for(var e:stacks.entrySet()) {
            if(limited || System.nanoTime()>deadline) {if(!limited)limit("time_budget");break;}
            String id=e.getKey();List<Blob> blobs=e.getValue();if(blobs.isEmpty())continue;
            resourcesVisited++;
            for(int i=0;i<blobs.size();i++)sourceKeys.put(blobs.get(i),id+"|"+blobs.get(i).pack()+"|"+i);
            effective.put(id,blobs.get(blobs.size()-1));
            List<String> packs=blobs.stream().map(Blob::pack).toList();
            // ResourceManager stack order is lower to higher priority; final element is effective for normal resources.
            if(blobs.size()>1) {
                boolean different=false, known=!suffix.equals(".png");
                if(known) try {
                    String first=null;
                    for(Blob blob:blobs) {
                        String hash=data(id,blob).hash();
                        if(hash==null){known=false;break;}
                        if(first==null)first=hash;else if(!first.equals(hash))different=true;
                    }
                }catch(Exception ex){known=false;}
                finding(tag?"ACTIVE_TAG_STACK":"ACTIVE_RESOURCE_STACK",
                        !tag && known && different?ConflictFinding.Risk.MEDIUM:ConflictFinding.Risk.LOW,
                        ConflictFinding.Confidence.OBSERVED,id,packs,
                        "stack_size="+blobs.size()+",top_pack="+blobs.get(blobs.size()-1).pack()+",different_bytes="+(known?different:"unknown"),
                        tag?"tags_merge_replace_and_conditions_need_game_loader_semantics":"observed_pack_precedence_not_proof_of_gameplay_breakage_or_mod_guilt");
            }
            if(suffix.equals(".png")) {
                // Header validation is cheap; never decode arbitrary huge dimensions here.
                try {
                    Cached content=data(id,blobs.get(blobs.size()-1));
                    if(content.error()!=null) finding(content.error().equals("invalid_png_header")?"ACTIVE_TEXTURE_INVALID":"RESOURCE_READ_FAILED",
                            ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,id,List.of(blobs.get(blobs.size()-1).pack()),
                            content.error(),"header_or_read_observation_not_render_failure");
                }catch(IOException ex){if(!limited)finding("RESOURCE_READ_FAILED",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                        id,packs,ex.getClass().getSimpleName(),"no_mod_attribution");}
                continue;
            }
            JsonObject obj=null;
            if(tag) {
                for(Blob b:blobs) {
                    JsonObject parsed=parse(id,b);
                    if(parsed!=null) {
                        if(parsed.has("replace") && parsed.get("replace").isJsonPrimitive()
                                && parsed.get("replace").getAsBoolean())
                            finding("ACTIVE_TAG_REPLACE",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                                    id,List.of(b.pack()),"replace_true","intentional_replacement_possible_not_a_confirmed_fault");
                        inspectTagReferences(id,b.pack(),parsed);
                    }
                }
            } else obj=parse(id,blobs.get(blobs.size()-1));
            if(folder.equals("models") && obj!=null) models.put(id,obj);
            if(folder.equals("blockstates") && obj!=null) inspectBlockstate(id,obj);
            if(folder.equals("atlases") && obj!=null) inspectAtlas(id,blobs.get(blobs.size()-1).pack(),obj);
            if(folder.equals("recipes") && obj!=null) inspectRecipe(id,blobs.get(blobs.size()-1).pack(),obj);
            if(folder.equals("advancements") && obj!=null) inspectAdvancement(id,blobs.get(blobs.size()-1).pack(),obj);
            if(folder.equals("loot_tables") && obj!=null) inspectLootTableReferences(id,blobs.get(blobs.size()-1).pack(),obj);
        }
    }
    /** Validate only stable vanilla resource references; unknown modded schemas are left unresolved. */
    private void inspectRecipe(String id,String pack,JsonObject recipe) {
        if(!recipe.has("type") || !recipe.get("type").isJsonPrimitive()) return;
        String type=recipe.get("type").getAsString();
        if(!type.startsWith("minecraft:")) return;
        String path=type.substring("minecraft:".length());
        List<String> missing=new ArrayList<>();
        switch(path) {
            case "crafting_shaped" -> { requireArray(recipe,"pattern",missing);requireObject(recipe,"key",missing);requireObject(recipe,"result",missing); }
            case "crafting_shapeless" -> { requireArray(recipe,"ingredients",missing);requireObject(recipe,"result",missing); }
            case "smelting","blasting","smoking","campfire_cooking" -> {
                requireIngredient(recipe,"ingredient",missing);requireResult(recipe,missing);
                if(!recipe.has("cookingtime") || !recipe.get("cookingtime").isJsonPrimitive())missing.add("cookingtime");
            }
            case "stonecutting" -> { requireIngredient(recipe,"ingredient",missing);requireResult(recipe,missing); }
            case "smithing_transform" -> {requireIngredient(recipe,"template",missing);requireIngredient(recipe,"base",missing);requireIngredient(recipe,"addition",missing);requireResult(recipe,missing);}
            case "smithing_trim" -> {requireIngredient(recipe,"template",missing);requireIngredient(recipe,"base",missing);requireIngredient(recipe,"addition",missing);}
            default -> { return; }
        }
        if(!missing.isEmpty()) finding("RECIPE_SCHEMA_INVALID",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                id,List.of(pack),"type="+type+",missing_or_invalid_fields="+String.join("+",missing),
                "known_vanilla_recipe_shape_only_custom_recipe_semantics_not_guessed");
    }
    private static void requireArray(JsonObject obj,String key,List<String> missing) {
        if(!obj.has(key)||!obj.get(key).isJsonArray())missing.add(key);
    }
    private static void requireObject(JsonObject obj,String key,List<String> missing) {
        if(!obj.has(key)||!obj.get(key).isJsonObject())missing.add(key);
    }
    private static void requireIngredient(JsonObject obj,String key,List<String> missing) {
        if(!obj.has(key)||!(obj.get(key).isJsonObject()||obj.get(key).isJsonArray()))missing.add(key);
    }
    private static void requireResult(JsonObject obj,List<String> missing) {
        if(!obj.has("result")||!(obj.get("result").isJsonObject()||obj.get("result").isJsonPrimitive()))missing.add("result");
    }
    private void inspectAdvancement(String id,String pack,JsonObject advancement) {
        if(advancement.has("parent") && advancement.get("parent").isJsonPrimitive()) {
            String parent=advancement.get("parent").getAsString();
            String ref=dataFileId(parent,"advancements");
            if(ref!=null && find(ref).isEmpty()) finding("ADVANCEMENT_PARENT_MISSING",ConflictFinding.Risk.MEDIUM,
                    ConflictFinding.Confidence.OBSERVED,ref,List.of(pack),"parent="+parent+",referenced_by="+id,
                    "parent_may_be_supplied_by_a_dynamic_or_external_pack_not_found_in_effective_view");
        }
        JsonElement rewards=advancement.get("rewards");
        if(rewards!=null && rewards.isJsonObject()) {
            JsonElement recipes=rewards.getAsJsonObject().get("recipes");
            if(recipes!=null && recipes.isJsonArray()) for(JsonElement e:recipes.getAsJsonArray()) if(e.isJsonPrimitive()) {
                String ref=dataFileId(e.getAsString(),"recipes");
                if(ref!=null && find(ref).isEmpty()) finding("ADVANCEMENT_RECIPE_MISSING",ConflictFinding.Risk.MEDIUM,
                        ConflictFinding.Confidence.OBSERVED,ref,List.of(pack),"reward_recipe="+e.getAsString()+",referenced_by="+id,
                        "recipe_may_be_registered_or_generated_dynamically_not_found_as_a_json_resource");
            }
        }
    }
    private void inspectLootTableReferences(String id,String pack,JsonElement value) {
        inspectLootTableReferences(id, pack, value, 0);
    }
    /** Audit M11: an untrusted JSON tree is walked with an explicit depth limit, never to stack overflow. */
    private void inspectLootTableReferences(String id,String pack,JsonElement value,int depth) {
        if (depth > 64) {
            finding("RESOURCE_JSON_DEPTH_LIMIT",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                    id,List.of(pack),"depth_64","recursive_loot_table_walk_stopped_at_the_limit");
            return;
        }
        if(value.isJsonObject()) {
            JsonObject obj=value.getAsJsonObject();
            if(obj.has("type") && obj.get("type").isJsonPrimitive()
                    && obj.get("type").getAsString().equals("minecraft:loot_table")
                    && obj.has("name") && obj.get("name").isJsonPrimitive()) {
                String ref=dataFileId(obj.get("name").getAsString(),"loot_tables");
                if(ref!=null && find(ref).isEmpty()) finding("LOOT_TABLE_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,
                        ConflictFinding.Confidence.OBSERVED,ref,List.of(pack),"referenced_by="+id,
                        "loot_table_may_be_generated_by_a_mod_not_found_in_effective_resource_view");
            }
            for(JsonElement child:obj.asMap().values())inspectLootTableReferences(id,pack,child,depth+1);
        } else if(value.isJsonArray()) for(JsonElement child:value.getAsJsonArray())inspectLootTableReferences(id,pack,child,depth+1);
    }
    private void inspectTagReferences(String id,String pack,JsonObject tag) {
        int marker=id.indexOf(":tags/");if(marker<0)return;
        String rest=id.substring(marker+6);
        int slash=rest.indexOf('/');if(slash<=0)return;
        String registryFolder=rest.substring(0,slash);
        JsonElement values=tag.get("values");if(values==null||!values.isJsonArray())return;
        for(JsonElement value:values.getAsJsonArray()) {
            String ref=null;boolean optional=false;
            if(value.isJsonPrimitive() && value.getAsJsonPrimitive().isString())ref=value.getAsString();
            else if(value.isJsonObject()) {
                JsonObject item=value.getAsJsonObject();
                if(item.has("id")&&item.get("id").isJsonPrimitive())ref=item.get("id").getAsString();
                optional=item.has("required") && item.get("required").isJsonPrimitive() && !item.get("required").getAsBoolean();
            }
            if(ref==null||!ref.startsWith("#")||optional)continue;
            String target=tagFileId(ref.substring(1),registryFolder);
            if(target!=null && find(target).isEmpty()) finding("TAG_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,
                    ConflictFinding.Confidence.OBSERVED,target,List.of(pack),"referenced_by="+id+",tag_reference="+ref,
                    "tag_registry_folder_inferred_from_declaring_tag_optional_entries_excluded");
        }
    }
    private void inspectAtlas(String id,String pack,JsonObject atlas) {
        JsonElement sources=atlas.get("sources");if(sources==null||!sources.isJsonArray())return;
        for(JsonElement source:sources.getAsJsonArray()) {
            if(!source.isJsonObject())continue;
            JsonObject obj=source.getAsJsonObject();
            String type=obj.has("type")&&obj.get("type").isJsonPrimitive()?obj.get("type").getAsString():"";
            if(!type.endsWith(":single") && !type.equals("single"))continue;
            if(!obj.has("resource")||!obj.get("resource").isJsonPrimitive())continue;
            String texture=textureId(obj.get("resource").getAsString());
            if(texture!=null && find(texture).isEmpty()) finding("TEXTURE_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,
                    ConflictFinding.Confidence.OBSERVED,texture,List.of(pack),"referenced_by="+id+",atlas_source=single",
                    "atlas_resource_reference_not_proof_that_texture_was_requested_at_runtime");
        }
    }
    private static String dataFileId(String value,String folder) {
        String[] p=value.split(":",-1);if(p.length>2)return null;
        String ns=p.length==2?p[0]:"minecraft",path=p.length==2?p[1]:p[0];
        if(!ns.matches("[a-z0-9_.-]+")||!path.matches("[a-z0-9/._-]+")||path.contains("..")||path.startsWith("/"))return null;
        return ns+":"+folder+"/"+path+".json";
    }
    private static String tagFileId(String value,String registryFolder) {
        String[] p=value.split(":",-1);if(p.length>2)return null;
        String ns=p.length==2?p[0]:"minecraft",path=p.length==2?p[1]:p[0];
        if(!ns.matches("[a-z0-9_.-]+")||!path.matches("[a-z0-9/._-]+")||path.contains("..")||path.startsWith("/"))return null;
        return ns+":tags/"+registryFolder+"/"+path+".json";
    }

    private JsonObject parse(String id,Blob blob) {
        try {
            Cached content=data(id,blob);
            if(content.error()!=null) {
                if(!limited) finding("ACTIVE_JSON_INVALID_OR_UNREADABLE",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                        id,List.of(blob.pack()),content.error(),"schema_and_custom_loader_not_evaluated");
                return null;
            }
            return content.json();
        }catch(IOException e){return null;}
    }
    private void inspectBlockstate(String id,JsonElement value) {
        inspectBlockstate(id, value, 0);
    }
    /** Audit M11: explicit depth limit for the blockstate walk. */
    private void inspectBlockstate(String id,JsonElement value,int depth) {
        if (depth > 64) {
            finding("RESOURCE_JSON_DEPTH_LIMIT",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                    id,List.of(),"depth_64","recursive_blockstate_walk_stopped_at_the_limit");
            return;
        }
        if(value.isJsonObject()) for(var e:value.getAsJsonObject().entrySet()) {
            if(e.getKey().equals("model") && e.getValue().isJsonPrimitive()) {
                String ref=modelId(e.getValue().getAsString());
                if(ref==null) finding("MODEL_REFERENCE_INVALID",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                        id,List.of(),"invalid_model_identifier","custom_loader_possible");
                else if (ref != null) {
                    referencedModels.add(ref);
                    if(find(ref).isEmpty()) finding("MODEL_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                        ref,List.of(),"referenced_by="+id,"absent_from_effective_resource_manager_custom_generated_models_possible");
                }
            }else inspectBlockstate(id,e.getValue(),depth+1);
        } else if(value.isJsonArray()) for(JsonElement e:value.getAsJsonArray()) inspectBlockstate(id,e,depth+1);
    }
    private boolean resolveModel(String id,Set<String> path,Map<String,String> textures,int depth) {
        if(depth>64){finding("MODEL_PARENT_DEPTH_LIMIT",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,id,List.of(),"depth_64","partial_chain");return true;}
        if(!path.add(id)) {finding("MODEL_PARENT_CYCLE",ConflictFinding.Risk.HIGH,ConflictFinding.Confidence.OBSERVED,
                id,List.of(),"cyclic_json_parent_chain","custom_loader_may_ignore_parent_no_mod_attribution");return true;}
        JsonObject obj=models.get(id);
        if(obj==null && !invalidModels.contains(id)) {
            Optional<Blob> b=find(id);
            if(b.isPresent()) {obj=parse(id,b.get());if(obj!=null)models.put(id,obj);else invalidModels.add(id);}
        }
        if(obj==null) {path.remove(id);return true;}
        if(obj.has("loader")) {inspectCustom(id,obj);path.remove(id);return false;} // custom geometry/texture semantics are not vanilla's.
        try {
            if(obj.has("parent")) {
                String parent=obj.get("parent").getAsString();
                if(!Set.of("builtin/generated","builtin/entity","builtin/block","minecraft:builtin/generated","minecraft:builtin/entity","minecraft:builtin/block").contains(parent)) {
                    String target=modelId(parent);
                    if(target==null) finding("MODEL_PARENT_INVALID",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,id,List.of(),"invalid_parent_identifier","no_mod_attribution");
                    else if(find(target).isEmpty()) finding("MODEL_PARENT_MISSING",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                            target,List.of(),"referenced_by="+id,"missing_effective_file_custom_generated_model_possible");
                    else if (!resolveModel(target,path,textures,depth+1)) {path.remove(id);return false;}
                }
            }
            if(obj.has("textures")&&obj.get("textures").isJsonObject()) for(var e:obj.getAsJsonObject("textures").entrySet())
                if(e.getValue().isJsonPrimitive()) textures.put(e.getKey(),e.getValue().getAsString());
        } catch(RuntimeException e) {finding("MODEL_FIELD_INVALID",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,id,List.of(),e.getClass().getSimpleName(),"custom_loader_semantics_not_evaluated");}
        path.remove(id);
        return true;
    }
    private final Set<String> customSeen=new HashSet<>();
    private void inspectCustom(String id,JsonObject obj) {
        if(!customSeen.add(id))return;
        String loader=obj.get("loader").isJsonPrimitive()?obj.get("loader").getAsString():"invalid";
        // Only explicit OBJ geometry paths are safe to check without executing a geometry loader.
        if(loader.equals("forge:obj") && obj.has("model") && obj.get("model").isJsonPrimitive()) {
            String value=obj.get("model").getAsString();
            String ref=resourceId(value,"","");
            if(ref==null)finding("CUSTOM_GEOMETRY_REFERENCE_INVALID",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                    id,List.of(),"loader=forge:obj,invalid_model_path","no_custom_loader_execution");
            else if(find(ref).isEmpty())finding("CUSTOM_GEOMETRY_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                    ref,List.of(),"referenced_by="+id+",loader=forge:obj","explicit_file_reference_only_render_failure_not_proven");
        }else {unknownLoaders++;finding("CUSTOM_LOADER_UNSUPPORTED",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                id,List.of(),"loader="+loader,"syntax_checked_geometry_semantics_not_executed");}
    }
    private JsonElement inheritedElements(String id, Set<String> trail, int depth) {
        if (depth > 64 || !trail.add(id)) return null;
        JsonObject obj = models.get(id);
        if (obj == null || obj.has("loader")) return null;
        if (obj.has("elements")) return obj.get("elements");
        if (obj.has("parent") && obj.get("parent").isJsonPrimitive()) {
            String parent = modelId(obj.get("parent").getAsString());
            if (parent != null) return inheritedElements(parent,trail,depth+1);
        }
        return null;
    }
    boolean complete() { return !limited; }
    int reads() { return reads; }
    String coverage() {return " listed="+resourcesListed+" visited="+resourcesVisited+" unvisited="+(resourcesListed-resourcesVisited)
            +" cache_hits="+cacheHits+" bytes_read="+bytesRead+" batches="+((reads+255)/256)+" unknown_loaders="+unknownLoaders
            +" limit_reasons="+ConflictFinding.safe(String.join(",",limitReasons));}
    private void resolveTexture(String model,String key,Map<String,String> textures,Set<String> trail) {
        if (trail.size() >= 64) {
            finding("TEXTURE_ALIAS_DEPTH_LIMIT",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                    model,List.of(),"alias_depth_64","partial_chain_not_a_missing_texture_claim");
            limit("texture_alias_depth");return;
        }
        if(!trail.add(key)) {finding("TEXTURE_VARIABLE_CYCLE",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                model+"#"+key,List.of(),"cyclic_texture_alias","json_graph_evidence_not_render_observation");return;}
        String value=textures.get(key);
        if(value==null) {finding("TEXTURE_VARIABLE_UNRESOLVED",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                model+"#"+key,List.of(),"texture_variable_missing_from_parent_chain","model_may_not_be_used_custom_loader_possible");return;}
        if(value.startsWith("#")){resolveTexture(model,value.substring(1),textures,trail);return;}
        String id=textureId(value);
        if(id==null) finding("TEXTURE_REFERENCE_INVALID",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                model,List.of(),"invalid_texture_identifier","no_mod_attribution");
        else if(!value.equals("minecraft:missingno") && !value.equals("missingno") && find(id).isEmpty())
            finding("TEXTURE_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                    id,List.of(),"referenced_by="+model,"file_absent_not_proof_that_pink_black_was_rendered_or_of_mod_fault");
    }
    private void inspectFaces(String model,JsonElement e,Map<String,String> textures) {
        if(e.isJsonObject()) for(var field:e.getAsJsonObject().entrySet()) {
            if(field.getKey().equals("texture") && field.getValue().isJsonPrimitive()) {
                String v=field.getValue().getAsString();
                if(v.startsWith("#")) resolveTexture(model,v.substring(1),textures,new HashSet<>());
                else {String id=textureId(v);if(id!=null && find(id).isEmpty())finding("TEXTURE_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,
                        ConflictFinding.Confidence.OBSERVED,id,List.of(),"referenced_by="+model,"model_usage_unknown");}
            }else inspectFaces(model,field.getValue(),textures);
        }else if(e.isJsonArray())for(JsonElement v:e.getAsJsonArray())inspectFaces(model,v,textures);
    }
    static String modelId(String value){return resourceId(value,"models/",".json");}
    static String textureId(String value){return resourceId(value,"textures/",".png");}
    private static String resourceId(String value,String prefix,String suffix) {
        String[] p=value.split(":",-1);if(p.length>2)return null;
        String ns=p.length==2?p[0]:"minecraft",path=p.length==2?p[1]:p[0];
        if(!ns.matches("[a-z0-9_.-]+")||!path.matches("[a-z0-9/._-]+")||path.contains("..")||path.startsWith("/"))return null;
        return ns+":"+prefix+path+suffix;
    }
    private void finding(String kind,ConflictFinding.Risk risk,ConflictFinding.Confidence confidence,String target,
                         List<String> packs,String evidence,String limitation) {
        // Do not silently drop repeat observations here: the report counts exact full records.
        {
            List<String> contextPacks=new ArrayList<>(packs);
            if(ConflictPresentation.actionable(kind)) {
                String reference="unknown";
                java.util.regex.Matcher refs=REFERENCE_FIELD.matcher(evidence);
                if(refs.find())reference=refs.group(1);
                else {
                    refs=RESOURCE_REFERENCE.matcher(evidence);
                    if(refs.find())reference=refs.group();
                }
                if(!reference.equals("unknown")) {
                    Optional<Blob> source=find(reference);if(source.isPresent()) {
                        contextPacks.add(source.get().pack());
                        String sourceKey=sourceKeys.get(source.get());
                        Cached known=sourceKey==null?null:cache.get(sourceKey);
                        evidence+=known==null?",referencing_content_archive_candidates=unknown":ConflictDiagnostics.matchingResourceFields(reference,known.hash()).replace(" content_"," referencing_content_");
                    }
                }
                Optional<Blob> actual=target.contains(":") && !target.contains("#")?find(target):Optional.empty();
                evidence+=",resource_id="+target+",effective_pack="+(actual.isPresent()?actual.get().pack():"absent_or_unknown")
                        +",referencing_resource="+reference+",referencing_pack="+(contextPacks.isEmpty()?"unknown":String.join("+",contextPacks))
                        +",pack_identity_not_mod_guilt=true";
            }
            sink.accept(new ConflictFinding(kind,risk,confidence,target,contextPacks,evidence,limitation));
        }
    }
}
