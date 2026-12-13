package com.yaseen.lagsentinel;

import java.util.*;

/** Complete finding presentation. Exact repetition counting belongs to ConflictReportLog, not sampling. */
final class ConflictPresentation {
    private ConflictPresentation() {}

    private static final Set<String> ACTIONABLE = Set.of("INVALID_JSON","TEXTURE_STRUCTURE_INVALID","MODEL_REFERENCE_MISSING","MODEL_PARENT_MISSING",
                "TEXTURE_REFERENCE_MISSING","TEXTURE_VARIABLE_UNRESOLVED","CUSTOM_GEOMETRY_REFERENCE_MISSING",
                "ACTIVE_JSON_INVALID_OR_UNREADABLE","ACTIVE_TEXTURE_INVALID","RESOURCE_READ_FAILED",
                "ADVANCEMENT_PARENT_MISSING","ADVANCEMENT_RECIPE_MISSING","TAG_REFERENCE_MISSING",
                "RECIPE_SCHEMA_INVALID","LOOT_TABLE_REFERENCE_MISSING","ACCESS_TRANSFORMER_CONFIG_MISSING","MODEL_REFERENCE_INVALID","MODEL_PARENT_INVALID",
                "TEXTURE_REFERENCE_INVALID","CUSTOM_GEOMETRY_REFERENCE_INVALID","TEXTURE_VARIABLE_CYCLE");
    static boolean actionable(String kind) { return ACTIONABLE.contains(kind); }

    /**
     * Exactly three risk classes (1.20.2), one warning tag each, so a class can never hide behind another:
     * LOW = observed/possible issue (YELLOW), MEDIUM = an actionable defect (ORANGE), HIGH = a blocking or
     * fatal one (RED). The old fourth class NORMAL is LOW and the old CRITICAL folded into HIGH, which is
     * what made "risk=NORMAL" and a never-used "RED" look like broken recording. Risk is still not guilt.
     */
    static String warning(ConflictFinding.Risk risk) {
        return switch (risk) {
            case LOW -> "YELLOW";
            case MEDIUM -> "ORANGE";
            case HIGH -> "RED";
        };
    }

    static List<String> lines(List<ConflictFinding> findings) {
        List<String> out=new ArrayList<>();
        for(ConflictFinding f:findings) {
            String resource=resourceType(f.kind());
            String type=resource!=null?"resource":isModPairConflict(f)?"mod_interaction"
                    :f.kind().contains("METHOD")||f.kind().contains("DEAD_CODE")?"code":"observation";
            // All evidence is retained, not merely examples. Exact repeats are counted by ConflictReportLog.
            String owner=resource!=null?owner(f):String.join(",",f.sources());
            if(owner.isBlank() || owner.equals("mod_resources")) owner="unknown";
            String combined=f.line().replace(" evidence="+ConflictFinding.safe(f.evidence()),
                    " evidence="+escape(f.evidence()));
            out.add(combined+" category="+type+" repetition_type=identical_finding"
                    +" declaring_sources="+escape(String.join(",",f.sources()))+" owner="+escape(owner)
                    +(resource==null?"":" resource_type="+resource+" resource_status="+(isMissingKind(f.kind())?"missing":"validation_observation"))
                    +" owner_basis="+(resource!=null?"referencing_resource_pack_or_declaring_mod":(f.kind().startsWith("RUNTIME_")?"runtime_participants_not_proven_ownership":"declaring_archive"))
                    +" target_origin="+targetOrigin(f.target())+" limitation_raw="+escape(f.limitation()));
            if(isModPairConflict(f)) {
                List<String> mods=f.sources().stream().filter(ConflictPresentation::usableModId).distinct().sorted().toList();
                for(int i=0;i<mods.size();i++)for(int j=i+1;j<mods.size();j++)
                    out.add("CONFLICT_BETWEEN_MODS warning="+warning(f.risk())+" risk="+f.risk()
                            +" evidence_confidence="+f.confidence()+" mod_a="+ConflictFinding.safe(mods.get(i))
                            +" mod_b="+ConflictFinding.safe(mods.get(j))+" kind="+ConflictFinding.safe(f.kind())
                            +" target="+ConflictFinding.safe(f.target())+" target_origin="+targetOrigin(f.target())
                            +" evidence="+escape(f.evidence())+" limitation="+escape(f.limitation())
                            +" two_mod_conflict_confirmed=false repetition_type=identical_pair_target_and_evidence");
            }

        }
        return List.copyOf(out);
    }
    static String targetOrigin(String target) {
        if(target.startsWith("net/minecraft/")||target.startsWith("net.minecraft."))return "minecraft";
        if(target.startsWith("net/minecraftforge/")||target.startsWith("net.minecraftforge."))return "forge";
        if(target.startsWith("net/fabricmc/")||target.startsWith("net.fabricmc."))return "fabric";
        if(target.contains("#")||target.endsWith(".class"))return "mod_or_library_archive_ownership_required";
        return "resource_or_registry_see_declaring_sources";
    }
    static String escape(String value) {
        if(value==null)return "unknown";
        return value.replace("\\","\\\\").replace("\r","\\r").replace("\n","\\n").replace("\t","\\t");
    }

    private static boolean usableModId(String value) {
        return value!=null&&!value.isBlank()&&!value.startsWith("archive[")&&!value.equals("unknown")
                &&!value.equals("runtime_loader")&&!value.equals("vanilla")&&!value.equals("minecraft");
    }
    private static boolean isModPairConflict(ConflictFinding f) {
        if(f.sources().stream().filter(ConflictPresentation::usableModId).distinct().count()<2)return false;
        return switch(f.kind()) {
            case "MIXIN_OVERLAP","COREMOD_TARGET_CANDIDATE_OVERLAP","REGISTRY_LITERAL_OVERLAP",
                    "DUPLICATE_CLASS_DEFINITION","RESOURCE_OVERRIDE","ACCESS_TRANSFORMER_CONFLICT","DEPENDENCY_VERSION_MISMATCH",
                    "RUNTIME_REGISTRY_REJECTION" -> true;
            case "RUNTIME_LINKAGE_FAILURE","RUNTIME_MIXIN_FAILURE","RUNTIME_RESOURCE_FAILURE" -> false;
            // Tags normally merge; only a replace:true overlap is a potential collision.
            case "TAG_OVERLAP" -> f.risk().ordinal()>=ConflictFinding.Risk.MEDIUM.ordinal()
                    || f.evidence().contains("tag_replace_true_present");
            // A resource-manager stack is a real cross-pack overlap; emit it only if the bytes differ.
            case "ACTIVE_RESOURCE_STACK" -> f.evidence().contains("different_bytes=true");
            default -> false;
        };
    }
    private static String resourceType(String kind) {
        return switch(kind) {
            case "TEXTURE_REFERENCE_MISSING" -> "texture_png";
            case "MODEL_REFERENCE_MISSING","MODEL_PARENT_MISSING" -> "model_json";
            case "CUSTOM_GEOMETRY_REFERENCE_MISSING" -> "geometry_or_obj_file";
            case "MIXIN_CONFIG_MISSING" -> "mixin_config_json";
            case "MIXIN_CLASS_MISSING" -> "mixin_class_file";
            case "MIXIN_REFMAP_UNAVAILABLE" -> "refmap_json";
            case "ADVANCEMENT_PARENT_MISSING" -> "advancement_json";
            case "ADVANCEMENT_RECIPE_MISSING" -> "recipe_json";
            case "TAG_REFERENCE_MISSING" -> "tag_json";
            case "LOOT_TABLE_REFERENCE_MISSING" -> "loot_table_json";
            case "ACCESS_TRANSFORMER_CONFIG_MISSING" -> "access_transformer_cfg";
            case "INVALID_JSON","ACTIVE_JSON_INVALID_OR_UNREADABLE" -> "invalid_json";
            case "MODEL_FIELD_INVALID" -> "invalid_model_json_field";
            case "MODEL_PARENT_CYCLE" -> "model_parent_cycle";
            case "ACTIVE_TEXTURE_INVALID","TEXTURE_STRUCTURE_INVALID" -> "invalid_texture_png";
            case "RESOURCE_READ_FAILED" -> "unreadable_resource";
            case "RECIPE_SCHEMA_INVALID" -> "invalid_recipe_json";
            case "MODEL_REFERENCE_INVALID","MODEL_PARENT_INVALID","TEXTURE_REFERENCE_INVALID","CUSTOM_GEOMETRY_REFERENCE_INVALID" -> "invalid_resource_identifier";
            case "TEXTURE_VARIABLE_UNRESOLVED" -> "unresolved_texture_variable";
            case "TEXTURE_VARIABLE_CYCLE" -> "texture_variable_cycle";
            default -> null;
        };
    }
    private static final Set<String> MISSING_KINDS = Set.of("TEXTURE_REFERENCE_MISSING","MODEL_REFERENCE_MISSING","MODEL_PARENT_MISSING",
                "CUSTOM_GEOMETRY_REFERENCE_MISSING","MIXIN_CONFIG_MISSING","MIXIN_CLASS_MISSING",
                "MIXIN_REFMAP_UNAVAILABLE","ADVANCEMENT_PARENT_MISSING","ADVANCEMENT_RECIPE_MISSING","TAG_REFERENCE_MISSING",
                "LOOT_TABLE_REFERENCE_MISSING","ACCESS_TRANSFORMER_CONFIG_MISSING");
    private static boolean isMissingKind(String kind) { return MISSING_KINDS.contains(kind); }
    private static String owner(ConflictFinding f) {
        for(String source:f.sources()) if(usableModId(source)) return source;
        // A jar containing multiple mod ids is still a useful owner clue; do not erase it as "unknown".
        for(String source:f.sources()) if(source!=null&&source.startsWith("archive[")&&source.endsWith("]")) return source;
        java.util.regex.Matcher m=java.util.regex.Pattern.compile("(?:referencing_pack|effective_pack)=([^, ]+)").matcher(f.evidence());
        if(m.find())return m.group(1);
        int colon=f.target().indexOf(':');
        return colon>0?"unknown(namespace_candidate="+f.target().substring(0,colon)+")":"unknown";
    }
    private static String examples(Collection<String> values,int limit) {
        return String.join(";",values.stream().sorted().limit(limit).map(ConflictFinding::safe).toList());
    }
}
