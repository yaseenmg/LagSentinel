package com.yaseen.lagsentinel;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Static, read-only comparison of Forge Access Transformer directives from separate mod archives. */
final class AccessTransformerConflictDetector {
    record Config(String source, String path, byte[] bytes) {
        Config {
            source = Objects.requireNonNullElse(source, "unknown");
            path = Objects.requireNonNullElse(path, "unknown");
            bytes = bytes == null ? new byte[0] : bytes.clone();
        }
        @Override public byte[] bytes() { return bytes.clone(); }
    }
    record Result(int configs, int directives, long conflicts, long omittedConflictFindings,
                  boolean complete, String limitReasons, List<ConflictFinding> findings) {
        Result { findings = List.copyOf(findings); }
    }
    private record Directive(String source, String path, String target, String raw,
                             int visibility, int finalAction) {}

    private static final Pattern MODIFIER = Pattern.compile(
            "^(public|protected|default|private)([+-]f)?$", Pattern.CASE_INSENSITIVE);
    private static final int MAX_DIRECTIVES = 100_000;
    private static final long MAX_COMPARISONS = 2_000_000L;

    private AccessTransformerConflictDetector() {}

    static Result analyze(Collection<Config> configs) {
        List<Directive> parsed = new ArrayList<>();
        Set<String> limitReasons = new TreeSet<>();
        int configCount = 0;
        boolean stopParsing = false;
        for (Config config : configs) {
            configCount++;
            String content = new String(config.bytes(), StandardCharsets.UTF_8);
            for (String original : content.split("\\R")) {
                if(parsed.size()>=MAX_DIRECTIVES) {limitReasons.add("directive_budget");stopParsing=true;break;}
                String line = original.replaceFirst("\\s+#.*$", "").trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\s+");
                if (parts.length < 2) continue;
                Matcher modifier = MODIFIER.matcher(parts[0]);
                if (!modifier.matches()) continue;
                int visibility = switch (modifier.group(1).toLowerCase(Locale.ROOT)) {
                    case "private" -> 0;
                    case "default" -> 1;
                    case "protected" -> 2;
                    default -> 3;
                };
                int finalAction = "-f".equalsIgnoreCase(modifier.group(2)) ? -1
                        : "+f".equalsIgnoreCase(modifier.group(2)) ? 1 : 0;
                String owner = parts[1].replace('.', '/');
                String member = parts.length > 2 ? "#" + parts[2] : "";
                String descriptor = parts.length > 3 ? parts[3] : "";
                parsed.add(new Directive(config.source(), config.path(), owner + member + descriptor,
                        original.trim(), visibility, finalAction));
            }
            if(stopParsing)break;
        }

        Map<String, List<Directive>> byTarget = new TreeMap<>();
        for (Directive directive : parsed) byTarget.computeIfAbsent(directive.target(), key -> new ArrayList<>()).add(directive);
        List<ConflictFinding> findings = new ArrayList<>();
        long conflicts = 0, omittedConflictFindings = 0, comparisons = 0;
        long totalPairs = 0L;
        for (List<Directive> group : byTarget.values()) {
            long n = group.size();
            totalPairs += n * (n - 1) / 2;
        }
        comparisonLoop:
        for (var entry : byTarget.entrySet()) {
            List<Directive> group = entry.getValue();
            for (int i = 0; i < group.size(); i++) for (int j = i + 1; j < group.size(); j++) {
                if(++comparisons>MAX_COMPARISONS) {
                    limitReasons.add("comparison_budget");
                    // audit L8: report what the budget cut (remaining pairs are an upper bound of findings)
                    omittedConflictFindings = Math.max(0L, totalPairs - (comparisons - 1));
                    limitReasons.add("omitted_findings_is_remaining_pair_upper_bound");
                    break comparisonLoop;
                }
                Directive a = group.get(i), b = group.get(j);
                if (a.source().equals(b.source())) continue;
                boolean visibilityConflict = a.visibility() != b.visibility();
                boolean finalConflict = a.finalAction() != 0 && b.finalAction() != 0
                        && a.finalAction() != b.finalAction();
                if (!visibilityConflict && !finalConflict) continue;
                conflicts++;
                // Preserve every discovered directive conflict; comparison/read budgets remain explicit.
                List<String> sources = new TreeSet<>(List.of(a.source(), b.source())).stream().toList();
                String evidence = "config_a=" + a.path() + ",directive_a=" + a.raw()
                        + ",config_b=" + b.path() + ",directive_b=" + b.raw()
                        + ",visibility_conflict=" + visibilityConflict + ",final_conflict=" + finalConflict;
                findings.add(new ConflictFinding("ACCESS_TRANSFORMER_CONFLICT", ConflictFinding.Risk.MEDIUM,
                        ConflictFinding.Confidence.POTENTIAL, entry.getKey(), sources, evidence,
                        "static_transform_declarations_only_application_order_and_final_runtime_access_not_observed"));
            }
        }
        return new Result(configCount, parsed.size(), conflicts, omittedConflictFindings,
                limitReasons.isEmpty(), String.join(",",limitReasons), findings);
    }
}
