package com.yaseen.lagsentinel;

import java.util.List;

/** Evidence confidence describes the observation, NOT the probability a mod is guilty. */
record ConflictFinding(String kind, Risk risk, Confidence confidence, String target,
                       List<String> sources, String evidence, String limitation) {
    private static final java.util.regex.Pattern UNSAFE=java.util.regex.Pattern.compile("[\\s\\p{Cntrl}=|]");
    enum Risk { LOW, MEDIUM, HIGH }
    enum Confidence { OBSERVED, DECLARED, POTENTIAL, UNKNOWN }
    ConflictFinding { sources = List.copyOf(sources); }
    String line() {
        return "CONFLICT_FINDING warning=" + ConflictPresentation.warning(risk) + " kind=" + safe(kind) + " risk=" + risk + " evidence_confidence=" + confidence
                + " target=" + safe(target) + " sources=" + safe(String.join(",", sources))
                + " evidence=" + safe(evidence) + " observation_confirmed="+(confidence==Confidence.OBSERVED)
                + " assessment="+assessment()+" two_mod_conflict_confirmed=false root_cause_confirmed=false limitation=" + safe(limitation);
    }
    String assessment() {
        if(kind.equals("RUNTIME_OPTIONAL_CLASS_PROBE"))return "OPTIONAL_PROBE_OBSERVED";
        if(kind.startsWith("RUNTIME_") && !kind.equals("RUNTIME_MIXIN_APPLICATION_OBSERVED"))return "LOADER_ERROR_OBSERVED";
        if(kind.equals("SCAN_LIMIT")||kind.equals("RESOURCE_AUDIT_LIMIT")||confidence==Confidence.UNKNOWN)return "UNRESOLVED";
        if(kind.equals("MIXIN_OVERLAP")||kind.equals("REGISTRY_LITERAL_OVERLAP"))return "POTENTIAL_INTERACTION";
        if(kind.startsWith("SHADOW_")||kind.equals("COREMOD_DECLARATION"))return "DECLARATION_ONLY";
        if(kind.equals("MERGEABLE_RESOURCE_OVERLAP")||kind.contains("TAG_")||kind.equals("IDENTICAL_RESOURCE"))return "OVERLAP_NOT_FAILURE";
        return confidence==Confidence.OBSERVED?"STATIC_OBSERVATION_NOT_RUNTIME_FAILURE":"DECLARATION_REQUIRES_RUNTIME_VERIFICATION";
    }
    static String safe(String text) {
        if (text == null || text.isEmpty()) return "none";
        // Prevent multiline/control-character injection and preserve key=value boundaries.
        return UNSAFE.matcher(text).replaceAll("_");
    }
}
