package com.yaseen.lagsentinel;

import com.google.gson.*;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.apache.maven.artifact.versioning.VersionRange;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Consumer;
import java.util.jar.Manifest;
import java.util.regex.*;
import java.util.zip.*;

/** Read-only, bounded archive analysis. No class loading, JS evaluation, or registry mutation. */
final class ConflictScanner {
    record ModArchive(Path path, List<String> modIds) {
        ModArchive { modIds = List.copyOf(modIds); }
        String source() { return modIds.size() == 1 ? modIds.get(0) : "archive[" + String.join("+", modIds) + "]"; }
    }
    record Result(List<ConflictFinding> findings, int archives, long entries, boolean complete) {}
    private record Resource(String source, String hash, JsonElement json) {}
    private record Patch(String source, String targetClass, String method, String type,
                         String anchor, boolean cancellable, boolean conditional, int priority, Set<String> aliases, boolean refmapped, String handler, String sourceFile, int sourceLine) {}
    private record Registration(String source, String owner, String name) {}
    private record DependencyDecl(String source, String dependsOn, String versionRange, boolean mandatory,
                                  String side, boolean fabricGrammar) {}
    private record MethodDef(String source, String owner, String name, String desc, int access,
                             boolean linkageThrow, boolean annotatedEntryPoint, String sourceFile, int sourceLine) {}

    private static final int MAX_ENTRY_BYTES = 4 * 1024 * 1024;
    // Separate budgets stop routine declarations from consuming the capacity reserved for severe evidence.
    private static final long MAX_TOTAL_ENTRIES = 250_000;
    private static final Pattern CORE_TARGET = Pattern.compile("['\"](?:class|name)['\"]\\s*:\\s*['\"]([A-Za-z_$][A-Za-z0-9_.$/]+)['\"]");
    private final List<ConflictFinding> findings = new ArrayList<>();
    private final List<ConflictFinding> priorityFindings = new ArrayList<>();
    private final Map<String, List<Resource>> resources = new TreeMap<>();
    private final Map<String,String> archiveFiles=new HashMap<>();
    private final Map<String,List<ConflictRuntimeIndex.CallSite>> callSites=new HashMap<>();
    private final List<MethodDef> methodDefinitions=new ArrayList<>();
    private final Set<String> calledMethodKeys=new HashSet<>();
    private int callSitesCount;
    private boolean callSitesComplete=true;
    private final List<Patch> patches = new ArrayList<>();
    private final List<Registration> registrations = new ArrayList<>();
    private final Map<String, Set<String>> coreTargets = new TreeMap<>();
    private final List<DependencyDecl> dependencies = new ArrayList<>();
    private final List<AccessTransformerConflictDetector.Config> accessTransformerFiles = new ArrayList<>();
    private final Map<String, String> loadedVersions;
    private final Map<String, List<Resource>> classes = new TreeMap<>();
    private final String runtimeSide;
    private final Map<String,Map<String,Set<String>>> refmaps = new HashMap<>();
    private int refmapFiles, refmapEntries, excludedSideMixins, accessWidenerFiles;
    /** One budget finding per scan, not one per mapping object (audit L7). */
    private boolean refmapBudgetHit;
    /** Per-structure budgets (audit M12): both lists used to grow with the whole modpack. */
    private static final int MAX_METHOD_DEFINITIONS = 200_000;
    private static final int MAX_PATCHES = 200_000;
    private boolean methodDefinitionsCapped;
    private boolean patchesCapped;
    private int dependencyArchivesRead, dependencyArchivesFailed;
    private long omittedFindings;
    private long omittedPriorityFindings;
    private long entries;
    private long bytesRead;
    private final long deadline = System.nanoTime() + 60_000_000_000L;
    private boolean complete = true;
    private final Consumer<String> progress;
    ConflictScanner(Consumer<String> progress) { this(progress, Map.of()); }
    /** {@code loadedVersions}: modId -> the version the loader actually resolved and loaded, so a declared
     *  dependency range can be checked against reality rather than against another declaration. Empty map:
     *  the check is simply skipped, never guessed. */
    ConflictScanner(Consumer<String> progress, Map<String, String> loadedVersions) {
        this(progress, loadedVersions, "BOTH");
    }
    ConflictScanner(Consumer<String> progress, Map<String, String> loadedVersions, String runtimeSide) {
        this.progress = progress;
        this.loadedVersions = loadedVersions == null ? Map.of() : Map.copyOf(loadedVersions);
        this.runtimeSide = runtimeSide;
    }

    Result scan(Collection<ModArchive> inputs) {
        LinkedHashMap<Path, ModArchive> unique = new LinkedHashMap<>();
        for (ModArchive a : inputs) unique.putIfAbsent(a.path().toAbsolutePath().normalize(), a);
        int visitedArchives = 0;
        for (ModArchive a : unique.values()) {
            if (entries >= MAX_TOTAL_ENTRIES || bytesRead > 512L * 1024 * 1024 || System.nanoTime() > deadline) { incomplete(a.source(), "total_entry_byte_or_time_budget"); break; }
            visitedArchives++;
            try { scanArchive(a); }
            catch (Exception | LinkageError e) { incomplete(a.source(), "archive_unreadable:" + e.getClass().getSimpleName()); }
        }
        compareResources(); comparePatches(); compareCoremods(); compareRegistrations(); compareDependencyVersions();
        compareClasses();
        analyzeMethodUsage();
        AccessTransformerConflictDetector.Result atResult=compareAccessTransformers();
        if(refmapFiles>0 || excludedSideMixins>0)progress.accept("CONFLICT_MIXIN_COVERAGE refmap_files="+refmapFiles+" mapping_entries="+refmapEntries+" side_excluded="+excludedSideMixins+" runtime_applied=unknown note=static_mapping_candidates_not_proof_of_plugin_decisions_or_transforms");
        if(accessWidenerFiles>0)progress.accept("CONFLICT_ACCESS_WIDENER_COVERAGE files="+accessWidenerFiles+" note=access_wideners_only_raise_access_so_no_conflict_direction_is_claimed");
        if(atResult.configs()>0 || !atResult.complete())progress.accept("CONFLICT_ACCESS_TRANSFORMER_COVERAGE configs="+atResult.configs()+" directives="+atResult.directives()+" conflicts="+atResult.conflicts()+" omitted_findings="+atResult.omittedConflictFindings()+" complete="+atResult.complete()+" limit_reasons="+ConflictFinding.safe(atResult.limitReasons())+" scope=declared_class_and_member_access_changes");
        if (dependencyArchivesRead + dependencyArchivesFailed > 0) progress.accept("CONFLICT_DEPENDENCY_SUMMARY archives_parsed="+dependencyArchivesRead+" archives_failed="+dependencyArchivesFailed+" declarations="+dependencies.size()+" loaded_versions="+loadedVersions.size()+" runtime_side="+runtimeSide+" complete="+(dependencyArchivesFailed==0));
        List<ConflictFinding> allFindings = new ArrayList<>(findings.size()+priorityFindings.size());
        allFindings.addAll(findings);
        allFindings.addAll(priorityFindings);
        Map<String,Long> limitations = new TreeMap<>();
        for(ConflictFinding f:allFindings) if(f.kind().equals("SCAN_LIMIT")) limitations.merge(f.evidence().split(":",2)[0],1L,Long::sum);
        if(!limitations.isEmpty())progress.accept("CONFLICT_SCAN_COVERAGE complete=false reason_counts="+ConflictFinding.safe(limitations.toString())+" visited_archives="+visitedArchives+" supplied_archives="+unique.size());
        if (omittedFindings > 0) progress.accept("CONFLICT_FINDING_LIMIT details_omitted="+omittedFindings
                +" severe_details_omitted="+omittedPriorityFindings+" complete=false note=finding_budget_exceeded_not_a_clean_scan");
        return new Result(List.copyOf(allFindings), visitedArchives, entries, complete);
    }
    private void add(String kind, ConflictFinding.Risk risk, ConflictFinding.Confidence confidence,
                     String target, Collection<String> sources, String evidence, String limitation) {
        boolean priority = risk.ordinal() >= ConflictFinding.Risk.HIGH.ordinal();
        List<ConflictFinding> destination = priority ? priorityFindings : findings;
        // No presentation/result-count cap: every finding discovered within read/time budgets is retained.
        destination.add(new ConflictFinding(kind, risk, confidence, target,
                new ArrayList<>(new TreeSet<>(sources)), evidence, limitation));
    }
    private void incomplete(String source, String reason) {
        complete = false;
        add("SCAN_LIMIT", ConflictFinding.Risk.LOW, ConflictFinding.Confidence.UNKNOWN,
                source, List.of(source), reason, "not_a_clean_bill_of_health");
    }
    private void scanArchive(ModArchive archive) throws Exception {
        archiveFiles.put(archive.source(),Objects.toString(archive.path().getFileName(),"unknown"));
        if (!Files.exists(archive.path())) { incomplete(archive.source(), "development_directory_or_virtual_archive_not_scanned"); return; }
        // No per-archive roster: only findings and the aggregate CONFLICT_SCAN_END are emitted.
        try (ConflictArchiveAccess zip = new ConflictArchiveAccess(archive.path(),archive.source())) {
            Set<String> configs = new TreeSet<>();
            Set<String> accessConfigs = new TreeSet<>();
            byte[] manifestBytes = read(zip, "META-INF/MANIFEST.MF");
            if (manifestBytes != null) {
                var attributes = new Manifest(new ByteArrayInputStream(manifestBytes)).getMainAttributes();
                String declared = attributes.getValue("MixinConfigs");
                if (declared != null) for (String c : declared.split(",")) if (!c.isBlank()) configs.add(c.trim());
                String atDeclared = attributes.getValue("FMLAT");
                if (atDeclared != null) for (String c : atDeclared.split(",")) if (!c.isBlank()) {
                    String path=c.trim(); if(!path.contains("/"))path="META-INF/"+path;
                    accessConfigs.add(path);
                }
            }
            // Fabric declares its mixin configs and access widener in fabric.mod.json.
            byte[] fabricBytes = read(zip, "fabric.mod.json");
            if (fabricBytes != null) {
                try {
                    JsonObject fabric = JsonParser.parseString(new String(fabricBytes, StandardCharsets.UTF_8)).getAsJsonObject();
                    if (fabric.has("mixins") && fabric.get("mixins").isJsonArray()) {
                        for (JsonElement element : fabric.getAsJsonArray("mixins")) {
                            if (element.isJsonPrimitive()) configs.add(element.getAsString());
                            else if (element.isJsonObject() && element.getAsJsonObject().has("config"))
                                configs.add(element.getAsJsonObject().get("config").getAsString());
                        }
                    }
                    if (fabric.has("accessWidener") && fabric.get("accessWidener").isJsonPrimitive()) {
                        String widener = fabric.get("accessWidener").getAsString();
                        if (read(zip, widener) != null) accessWidenerFiles++;
                        else add("ACCESS_WIDENER_MISSING", ConflictFinding.Risk.MEDIUM, ConflictFinding.Confidence.DECLARED,
                                widener, List.of(archive.source()), "fabric_mod_json_declares_missing_access_widener",
                                "loader_failure_not_observed");
                    }
                } catch (RuntimeException e) {
                    incomplete(archive.source(), "fabric_mod_json_unreadable:" + e.getClass().getSimpleName());
                }
            }
            // Forge's conventional path is still checked when a manifest omits the attribute.
            if(zip.getEntry("META-INF/accesstransformer.cfg")!=null)accessConfigs.add("META-INF/accesstransformer.cfg");
            for(String path:accessConfigs)inspectAccessTransformer(archive,zip,path);
            Set<String> mixinClasses = new HashSet<>();
            Map<String, Boolean> conditionalClasses = new HashMap<>();
            Map<String, Integer> configPriorities = new HashMap<>();
            for (String config : configs) {
                try {
                    byte[] bytes = read(zip, config);
                    if (bytes == null) { add("MIXIN_CONFIG_MISSING", ConflictFinding.Risk.MEDIUM, ConflictFinding.Confidence.DECLARED,
                            config, List.of(archive.source()), "manifest_declares_missing_config", "loader_failure_not_observed"); continue; }
                    JsonObject json = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
                    String pkg = str(json, "package", "");
                    boolean plugin = json.has("plugin");
                    if(json.has("refmap")) {
                        String refmap=json.get("refmap").getAsString();byte[] refbytes=read(zip,refmap);
                        if(refbytes==null)add("MIXIN_REFMAP_UNAVAILABLE",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                                refmap,List.of(archive.source()),"declared_refmap_not_found","dev_or_unmapped_context_possible_no_apply_failure_proven");
                        else try {collectRefmaps(archive.source(),JsonParser.parseString(new String(refbytes,StandardCharsets.UTF_8)));refmapFiles++;}
                        catch(RuntimeException e){invalid(archive.source(),refmap,e);}
                    }
                    for (String section : List.of("mixins", "client", "server")) {
                        if (!json.has(section)) continue;
                        if(!runtimeSide.equals("BOTH") && !section.equals("mixins") && !section.equalsIgnoreCase(runtimeSide)) {
                            excludedSideMixins+=json.getAsJsonArray(section).size();continue;
                        }
                        for (JsonElement e : json.getAsJsonArray(section)) {
                            String cls = (pkg.isEmpty() ? "" : pkg + ".") + e.getAsString();
                            mixinClasses.add(cls.replace('.', '/') + ".class");
                            conditionalClasses.put(cls, plugin || !section.equals("mixins"));
                            configPriorities.put(cls, integer(json, "mixinPriority", 1000));
                        }
                    }
                } catch (Exception e) { invalid(archive.source(), config, e); }
            }
            inspectDependencies(archive, zip);
            Enumeration<? extends ZipEntry> enumeration = zip.entries();
            while (enumeration.hasMoreElements()) {
                ZipEntry entry = enumeration.nextElement();
                if (entry.isDirectory()) continue;
                if (++entries > MAX_TOTAL_ENTRIES || bytesRead > 512L * 1024 * 1024 || System.nanoTime() > deadline) { incomplete(archive.source(), "entry_byte_or_time_budget"); break; }
                String name = entry.getName();
                if (name.startsWith("assets/") || name.startsWith("data/")) {
                    if (!name.endsWith(".json") && !name.endsWith(".mcmeta") && !name.endsWith(".png")) {
                        String digest=streamHash(zip,entry);
                        if(digest!=null)resources.computeIfAbsent(name,k->new ArrayList<>()).add(new Resource(archive.source(),digest,null));
                        continue;
                    }
                    byte[] bytes = read(zip, name);
                    if (bytes == null) continue;
                    JsonElement json = null;
                    if (name.endsWith(".json") || name.endsWith(".mcmeta")) {
                        try { json = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)); }
                        catch (RuntimeException e) { invalid(archive.source(), name, e); }
                    }
                    resources.computeIfAbsent(name, k -> new ArrayList<>()).add(new Resource(archive.source(), hash(bytes),
                            name.contains("/tags/") ? json : null));
                    if (name.endsWith(".png") && !validPngStructure(bytes))
                        add("TEXTURE_STRUCTURE_INVALID", ConflictFinding.Risk.MEDIUM, ConflictFinding.Confidence.OBSERVED,
                                name, List.of(archive.source()), "invalid_png_structure_or_chunk_crc", "resource_may_not_be_active_no_render_failure_proven");
                }
                if (name.endsWith(".class") && !name.startsWith("META-INF/versions/")) {
                    byte[] bytes = read(zip, name); if (bytes == null) continue;
                    if (classes.size() < 100_000 || classes.containsKey(name))
                        classes.computeIfAbsent(name, k -> new ArrayList<>()).add(new Resource(archive.source(), hash(bytes), null));
                    else incomplete(archive.source(), "class_index_budget");
                    try {
                        ClassNode cls = new ClassNode();
                        new ClassReader(bytes).accept(cls, ClassReader.SKIP_FRAMES);
                        indexCalls(archive.source(),cls);
                        inspectRegistrations(archive.source(), cls);
                        if (mixinClasses.contains(name)) inspectMixin(archive.source(), cls,
                                conditionalClasses.getOrDefault(cls.name.replace('/', '.'), false),
                                configPriorities.getOrDefault(cls.name.replace('/', '.'), 1000));
                    } catch (RuntimeException e) { incomplete(archive.source(), "class_metadata_unreadable:" + name); }
                }
            }
            for (String cls : mixinClasses) if (zip.getEntry(cls) == null)
                add("MIXIN_CLASS_MISSING", ConflictFinding.Risk.MEDIUM, ConflictFinding.Confidence.DECLARED,
                        cls, List.of(archive.source()), "registered_mixin_class_missing_from_declaring_archive",
                        "could_be_in_dependency_or_conditional_section_no_loader_failure_proven");
            inspectCoremods(archive, zip);
        }
    }
    /** Reads this archive's own loader metadata (mods.toml or fabric.mod.json) and records every declared
     *  dependency. Parse failures are reported, never guessed past. */
    private void inspectDependencies(ModArchive archive, ConflictArchiveAccess zip) {
        byte[] bytes;
        try {
            bytes = read(zip, "META-INF/mods.toml");
        } catch (IOException e) {
            dependencyArchivesFailed++;
            incomplete(archive.source(), "dependency_descriptor_read_failed:"+e.getClass().getSimpleName());
            return;
        }
        if (bytes != null) {
            inspectForgeDependencies(archive, bytes);
            return;
        }
        byte[] fabric;
        try {
            fabric = read(zip, "fabric.mod.json");
        } catch (IOException e) {
            dependencyArchivesFailed++;
            incomplete(archive.source(), "fabric_descriptor_read_failed:"+e.getClass().getSimpleName());
            return;
        }
        if (fabric == null) return;
        try {
            JsonObject root = JsonParser.parseString(new String(fabric, StandardCharsets.UTF_8)).getAsJsonObject();
            dependencyArchivesRead++;
            readFabricDependencies(archive, root, "depends", true);
            readFabricDependencies(archive, root, "recommends", false);
        } catch (Exception e) {
            dependencyArchivesFailed++;
            complete = false;
            add("DEPENDENCY_DECLARATION_UNREADABLE", ConflictFinding.Risk.LOW, ConflictFinding.Confidence.UNKNOWN,
                    "fabric.mod.json", List.of(archive.source()), "json_parse_failed:" + e.getClass().getSimpleName(),
                    "no_dependency_version_check_possible_for_this_archive");
        }
    }

    private void inspectForgeDependencies(ModArchive archive, byte[] bytes) {
        try {
            UnmodifiableConfig root = new TomlParser().parse(new InputStreamReader(
                    new ByteArrayInputStream(bytes), StandardCharsets.UTF_8));
            dependencyArchivesRead++;
            Object depsSection = root.get(List.of("dependencies"));
            if (!(depsSection instanceof UnmodifiableConfig depsByMod)) return;
            for (String ownerModId : depsByMod.valueMap().keySet()) {
                Object list = depsByMod.get(List.of(ownerModId));
                if (!(list instanceof List<?> entries)) continue;
                for (Object o : entries) {
                    if (!(o instanceof UnmodifiableConfig dep)) continue;
                    Object idValue = dep.get("modId");
                    String dependsOn = idValue instanceof String value ? value : "";
                    Object rangeValue = dep.get("versionRange");
                    String range = rangeValue instanceof String value ? value : "";
                    boolean mandatory = Boolean.TRUE.equals(dep.getOrElse("mandatory", true));
                    if (dependsOn == null || dependsOn.isBlank() || dependsOn.equals("null")) continue;
                    Object sideValue = dep.get("side");
                    String side = sideValue instanceof String value ? value.toUpperCase(Locale.ROOT) : "BOTH";
                    dependencies.add(new DependencyDecl(archive.source(), dependsOn, range, mandatory, side, false));
                }
            }
        } catch (Exception e) {
            dependencyArchivesFailed++;
            complete = false;
            add("DEPENDENCY_DECLARATION_UNREADABLE", ConflictFinding.Risk.LOW, ConflictFinding.Confidence.UNKNOWN,
                    "META-INF/mods.toml", List.of(archive.source()), "toml_parse_failed:" + e.getClass().getSimpleName(),
                    "no_dependency_version_check_possible_for_this_archive");
        }
    }

    /** Fabric declares dependencies as id -> version predicate in depends/recommends/breaks. */
    private void readFabricDependencies(ModArchive archive, JsonObject root, String section, boolean mandatory) {
        if (!root.has(section) || !root.get(section).isJsonObject()) return;
        for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject(section).entrySet()) {
            String dependsOn = entry.getKey();
            if (dependsOn == null || dependsOn.isBlank() || dependsOn.equals("java")) continue;
            String range = entry.getValue().isJsonPrimitive() ? entry.getValue().getAsString() : "";
            dependencies.add(new DependencyDecl(archive.source(), dependsOn, range, mandatory, "BOTH", true));
        }
    }

    private void compareDependencyVersions() {
        for (DependencyDecl dep : dependencies) {
            if (!dep.side().equals("BOTH") && !runtimeSide.equals("BOTH") && !dep.side().equals(runtimeSide)) continue;
            String loaded = loadedVersions.get(dep.dependsOn());
            if (loaded == null) {
                if (dep.mandatory() && !loadedVersions.isEmpty()
                        && !Set.of("forge","minecraft","fabricloader","fabric-api").contains(dep.dependsOn()))
                    add("DEPENDENCY_MISSING", ConflictFinding.Risk.HIGH, ConflictFinding.Confidence.DECLARED,
                            dep.dependsOn(), List.of(dep.source()), "mandatory_dependency_absent_from_resolved_mod_list,side="+dep.side(),
                            "declaration_vs_resolved_list_not_runtime_failure_optional_dependencies_are_not_accused");
                continue;
            }
            if (dep.versionRange() == null || dep.versionRange().isBlank() || dep.versionRange().equals("null")) continue;
            Boolean satisfies = dep.fabricGrammar()
                    ? FabricRange.satisfies(dep.versionRange(), loaded)
                    : MavenRange.satisfies(dep.versionRange(), loaded);
            if (satisfies == null) {
                add("DEPENDENCY_RANGE_UNPARSED", ConflictFinding.Risk.LOW, ConflictFinding.Confidence.UNKNOWN,
                        dep.dependsOn(), List.of(dep.source()), "declared_range=" + dep.versionRange() + ",loaded_version=" + loaded,
                        "range_syntax_not_recognised_no_mismatch_claim_made");
                continue;
            }
            if (!satisfies) {
                add("DEPENDENCY_VERSION_MISMATCH", dep.mandatory() ? ConflictFinding.Risk.HIGH : ConflictFinding.Risk.MEDIUM,
                        ConflictFinding.Confidence.OBSERVED, dep.dependsOn(), List.of(dep.source(), dep.dependsOn()),
                        "declared_range=" + dep.versionRange() + ",loaded_version=" + loaded + ",mandatory=" + dep.mandatory(),
                        "loader_already_allowed_this_to_load_so_the_dependency_may_tolerate_it_or_the_range_was_only_a_soft_hint");
            }
        }
    }

    /** Maven range grammar/version ordering (Forge-style metadata), including qualifiers and union ranges. */
    static final class MavenRange {
        static Boolean satisfies(String range, String version) {
            try {
                if (range == null || version == null || version.isBlank() || version.contains("${")) return null;
                VersionRange parsed = VersionRange.createFromVersionSpec(range.trim());
                // A bare recommended version is not a hard constraint.
                if (parsed.getRecommendedVersion() != null || parsed.getRestrictions().isEmpty()) return null;
                return parsed.containsVersion(new DefaultArtifactVersion(version.trim()));
            } catch (Exception e) { return null; }
        }
    }
    /**
     * Fabric Loader's version-predicate grammar (the common subset: exact, comparators, wildcards,
     * tilde and caret, space-separated as AND). Returns null for a syntax this does not understand,
     * so an unparsed range is reported instead of being guessed.
     */
    static final class FabricRange {
        static Boolean satisfies(String range, String version) {
            if (range == null || version == null || version.isBlank()) return null;
            String text = range.trim();
            if (text.isEmpty()) return null;
            if (text.equals("*")) return null; // no constraint to check
            try {
                ComparableVersion loaded = new ComparableVersion(version.trim());
                for (String part : text.split("\\s+")) {
                    if (part.isEmpty()) continue;
                    Boolean one = predicate(part, loaded);
                    if (one == null) return null;
                    if (!one) return false;
                }
                return true;
            } catch (RuntimeException e) {
                return null;
            }
        }

        private static Boolean predicate(String raw, ComparableVersion version) {
            String text = raw.trim();
            if (text.isEmpty() || text.contains("||") || text.startsWith("(") || text.startsWith("!")) return null;
            String op = "=";
            if (text.startsWith(">=") || text.startsWith("<=") || text.startsWith(">") || text.startsWith("<")
                    || text.startsWith("=") || text.startsWith("~") || text.startsWith("^")) {
                op = text.startsWith(">=") || text.startsWith("<=") ? text.substring(0, 2) : text.substring(0, 1);
                text = text.substring(op.length()).trim();
            }
            if (text.isEmpty()) return null;
            if (text.equals("*") || text.equalsIgnoreCase("x")) return true;
            boolean wildcard = text.endsWith(".x") || text.endsWith(".X") || text.endsWith(".*");
            String base = wildcard ? text.substring(0, text.lastIndexOf('.')) : text;
            ComparableVersion target = new ComparableVersion(base);
            int cmp = version.compareTo(target);
            switch (op) {
                case ">=": return cmp >= 0;
                case ">": return cmp > 0;
                case "<=": return cmp <= 0;
                case "<": return cmp < 0;
                case "=": return wildcard ? startsWithPrefix(version.toString(), base) : cmp == 0;
                case "~": return cmp >= 0 && startsWithPrefix(version.toString(), prefix(base, Math.min(2, components(base))));
                case "^": return cmp >= 0 && startsWithPrefix(version.toString(), prefix(base, 1));
                default: return null;
            }
        }

        private static int components(String version) {
            return version.split("\\.").length;
        }

        private static String prefix(String version, int keep) {
            String[] parts = version.split("\\.");
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < Math.min(keep, parts.length); i++) {
                if (i > 0) out.append('.');
                out.append(parts[i]);
            }
            return out.toString();
        }

        private static boolean startsWithPrefix(String version, String prefix) {
            if (prefix.isEmpty()) return true;
            return version.equals(prefix) || version.startsWith(prefix + ".") || version.startsWith(prefix + "-");
        }
    }

    /** Adds a declared access-transformer file for the pure-Java conflict detector. */
    private void inspectAccessTransformer(ModArchive archive,ConflictArchiveAccess zip,String path) throws IOException {
        byte[] bytes=read(zip,path);
        if(bytes==null) {
            add("ACCESS_TRANSFORMER_CONFIG_MISSING",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.DECLARED,
                    path,List.of(archive.source()),"manifest_or_conventional_path_declares_missing_access_transformer",
                    "loader_may_use_a_different_location_or_generate_the_config_dynamically");
            return;
        }
        accessTransformerFiles.add(new AccessTransformerConflictDetector.Config(archive.source(),path,bytes));
    }
    private AccessTransformerConflictDetector.Result compareAccessTransformers() {
        AccessTransformerConflictDetector.Result result=AccessTransformerConflictDetector.analyze(accessTransformerFiles);
        for(ConflictFinding finding:result.findings())add(finding.kind(),finding.risk(),finding.confidence(),finding.target(),
                finding.sources(),finding.evidence(),finding.limitation());
        if(!result.complete()) {
            complete=false;
            add("ACCESS_TRANSFORMER_SCAN_LIMIT",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                    "access_transformer",List.of(),"reasons="+result.limitReasons()+",omitted_conflicts="+result.omittedConflictFindings(),
                    "access_transformer_analysis_partially_bounded_not_a_clean_bill_of_health");
        }
        return result;
    }

    private void compareClasses() {
        for (var entry : classes.entrySet()) {
            List<Resource> owners = entry.getValue();
            if (owners.stream().map(Resource::source).distinct().count() < 2) continue;
            boolean identical = owners.stream().map(Resource::hash).distinct().count() == 1;
            add(identical ? "IDENTICAL_CLASS_COPY" : "DUPLICATE_CLASS_DEFINITION",
                    identical ? ConflictFinding.Risk.LOW : ConflictFinding.Risk.HIGH,
                    ConflictFinding.Confidence.OBSERVED, entry.getKey(), owners.stream().map(Resource::source).toList(),
                    identical ? "same_class_path_same_sha256" : "same_class_path_different_sha256",
                    "classloader_winner_and_relocation_unknown_shaded_libraries_possible_no_linkage_failure_proven");
        }
    }

    private String streamHash(ConflictArchiveAccess zip,ZipEntry entry) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");long fileBytes=0;
        try(InputStream in=zip.getInputStream(entry)) {
            byte[] buffer=new byte[8192];int n;
            while((n=in.read(buffer))!=-1) {
                fileBytes+=n;bytesRead+=n;
                if(fileBytes>64L*1024*1024 || bytesRead>512L*1024*1024 || System.nanoTime()>deadline) {
                    incomplete(zip.getName(),"binary_stream_budget:"+entry.getName());return null;
                }
                digest.update(buffer,0,n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    private byte[] read(ConflictArchiveAccess zip, String name) throws IOException {
        ZipEntry e = zip.getEntry(name); if (e == null || e.isDirectory()) return null;
        if (e.getSize() > MAX_ENTRY_BYTES) { incomplete(zip.getName().substring(zip.getName().lastIndexOf(File.separator) + 1), "entry_size_budget:" + name); return null; }
        try (InputStream in = zip.getInputStream(e)) {
            byte[] bytes = in.readNBytes(MAX_ENTRY_BYTES + 1);
            bytesRead += bytes.length;
            if (bytes.length > MAX_ENTRY_BYTES) { incomplete("archive", "entry_size_budget:" + name); return null; }
            return bytes;
        }
    }
    private void invalid(String source, String path, Exception e) {
        add("INVALID_JSON", ConflictFinding.Risk.MEDIUM, ConflictFinding.Confidence.OBSERVED,
                path, List.of(source), "json_parse_failed:" + e.getClass().getSimpleName()+",parser_message="+Objects.toString(e.getMessage(),"unknown"), "file_may_be_overridden_or_unused_no_runtime_failure_proven");
    }
    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    static boolean validPngHeader(byte[] b) {
        byte[] sig = {(byte)137,80,78,71,13,10,26,10};
        if (b.length < 33) return false;
        for (int i = 0; i < 8; i++) if (b[i] != sig[i]) return false;
        if (b[12]!='I' || b[13]!='H' || b[14]!='D' || b[15]!='R') return false;
        int w = java.nio.ByteBuffer.wrap(b,16,4).getInt(), h = java.nio.ByteBuffer.wrap(b,20,4).getInt();
        return w > 0 && h > 0;
    }
    /** Chunk framing and CRC checks only: does not decompress IDAT or infer rendered pixels. */
    static boolean validPngStructure(byte[] b) {
        if (!validPngHeader(b)) return false;
        int offset=8; boolean header=false, data=false;
        while(offset<=b.length-12) {
            int length=java.nio.ByteBuffer.wrap(b,offset,4).getInt();
            if(length<0 || (long)offset+12+length>b.length)return false;
            String type=new String(b,offset+4,4,StandardCharsets.US_ASCII);
            if(!header && (!type.equals("IHDR")||length!=13))return false;
            if(type.equals("IHDR")) {if(header)return false;header=true;}
            java.util.zip.CRC32 crc=new java.util.zip.CRC32();crc.update(b,offset+4,length+4);
            long declared=Integer.toUnsignedLong(java.nio.ByteBuffer.wrap(b,offset+8+length,4).getInt());
            if(crc.getValue()!=declared)return false;
            if(type.equals("IDAT"))data=true;
            offset+=length+12;
            if(type.equals("IEND"))return length==0 && data && offset==b.length;
        }
        return false;
    }
    private void compareResources() {
        for (var entry : resources.entrySet()) {
            List<Resource> rs = entry.getValue();
            if (rs.stream().map(Resource::source).distinct().count() < 2) continue;
            boolean identical = rs.stream().map(Resource::hash).distinct().count() == 1;
            String path = entry.getKey();
            boolean tag = path.startsWith("data/") && path.contains("/tags/") && path.endsWith(".json");
            boolean replace = tag && rs.stream().anyMatch(r -> r.json() != null && r.json().isJsonObject()
                    && bool(r.json().getAsJsonObject(), "replace", false));
            boolean merging=path.startsWith("assets/") && (path.endsWith("/sounds.json")||path.contains("/atlases/"));
            add(identical ? "IDENTICAL_RESOURCE" : tag ? "TAG_OVERLAP" : merging?"MERGEABLE_RESOURCE_OVERLAP":"RESOURCE_OVERRIDE",
                    identical || merging || (tag && !replace) ? ConflictFinding.Risk.LOW : ConflictFinding.Risk.MEDIUM,
                    ConflictFinding.Confidence.OBSERVED, path, rs.stream().map(Resource::source).toList(),
                    identical ? "same_path_same_sha256" : tag ? (replace ? "tag_replace_true_present" : "tags_merge_by_default") : "same_path_different_sha256",
                    merging?"format_merges_by_loader_semantics_different_bytes_not_whole_file_override_failure":"archive_overlap_only_active_pack_order_unknown_filters_and_conditions_not_evaluated");
        }
    }
    /** Recursively handles mappings and named data contexts; ambiguous mappings remain candidates. */
    private void collectRefmaps(String source,JsonElement element) {
        if(refmapBudgetHit || !element.isJsonObject())return;
        for(var entry:element.getAsJsonObject().entrySet()) {
            JsonElement value=entry.getValue();
            if(!value.isJsonObject())continue;
            boolean mapping=value.getAsJsonObject().entrySet().stream().anyMatch(e->e.getValue().isJsonPrimitive());
            if(mapping && (entry.getKey().contains("/") || entry.getKey().contains("."))) {
                Map<String,Set<String>> map=refmaps.computeIfAbsent(source+"|"+entry.getKey().replace('.','/'),k->new HashMap<>());
                for(var e:value.getAsJsonObject().entrySet())if(e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isString()) {
                    if(refmapEntries>=100_000){
                        // audit L7: report once and stop the whole walk, instead of one finding per object
                        refmapBudgetHit=true;
                        incomplete(source,"refmap_index_budget");
                        return;
                    }
                    map.computeIfAbsent(e.getKey(),k->new TreeSet<>()).add(e.getValue().getAsString());refmapEntries++;
                }
            }else collectRefmaps(source,value);
        }
    }
    ConflictRuntimeIndex runtimeIndex() {
        Map<String,List<String>> owners=new HashMap<>();Set<String> differing=new HashSet<>();
        classes.forEach((path,rs)->{
            owners.put(path,rs.stream().map(Resource::source).distinct().toList());
            if(rs.stream().map(Resource::hash).distinct().count()>1)differing.add(path);
        });
        Map<String,List<String>> resourceOwners=new HashMap<>();
        resources.forEach((path,rs)->resourceOwners.put(path,rs.stream().map(Resource::source).distinct().toList()));
        Map<String,List<String>> fingerprints=new HashMap<>();
        resources.forEach((path,rs)->rs.forEach(r -> fingerprints.computeIfAbsent(path+"|"+r.hash(),k->new ArrayList<>()).add(r.source())));
        fingerprints.replaceAll((key,value)->value.stream().distinct().sorted().toList());
        return new ConflictRuntimeIndex(owners,differing,loadedVersions,complete,resourceOwners,callSites,callSitesComplete,archiveFiles)
                .withResourceFingerprints(fingerprints);
    }
    private void indexCalls(String source,ClassNode cls) {
        if(!callSitesComplete)return;
        for(MethodNode method:cls.methods) {
            String owner=cls.name.replace('/','.');
            boolean entryPoint=hasDynamicEntryAnnotation(method);
            boolean linkageThrow=false;
            boolean addedDefinition=false;
            if(methodDefinitions.size()<MAX_METHOD_DEFINITIONS) {
                methodDefinitions.add(new MethodDef(source,owner,method.name,method.desc,method.access,false,entryPoint,
                        Objects.toString(cls.sourceFile,"unknown"),
                        java.util.stream.StreamSupport.stream(method.instructions.spliterator(),false).filter(n->n instanceof LineNumberNode).map(n->((LineNumberNode)n).line).findFirst().orElse(-1)));
                addedDefinition=true;
            } else if(!methodDefinitionsCapped) {
                methodDefinitionsCapped=true;
                incomplete(source,"method_definition_budget");
            }
            int line=-1;
            for(AbstractInsnNode instruction:method.instructions) {
                if(instruction instanceof LineNumberNode l)line=l.line;
                if(instruction instanceof TypeInsnNode type && (type.desc.equals("java/lang/NoSuchMethodError")
                        || type.desc.equals("java/lang/NoSuchFieldError") || type.desc.equals("java/lang/LinkageError"))) linkageThrow=true;
                if(instruction instanceof MethodInsnNode call) {
                    calledMethodKeys.add(call.owner.replace('/','.')+"#"+call.name+call.desc);
                    if(line<0)continue;
                    if(callSitesCount>=200_000){callSitesComplete=false;return;}
                    String op=switch(call.getOpcode()){case Opcodes.INVOKESTATIC->"INVOKESTATIC";case Opcodes.INVOKEINTERFACE->"INVOKEINTERFACE";case Opcodes.INVOKESPECIAL->"INVOKESPECIAL";default->"INVOKEVIRTUAL";};
                    callSites.computeIfAbsent(owner+"#"+method.name,k->new ArrayList<>()).add(new ConflictRuntimeIndex.CallSite(
                            source,owner,method.name,method.desc,Objects.toString(cls.sourceFile,"unknown"),line,op,
                            call.owner.replace('/','.'),call.name,call.desc));callSitesCount++;
                }
                if(instruction instanceof LdcInsnNode ldc && ldc.cst instanceof org.objectweb.asm.Handle handle)
                    calledMethodKeys.add(handle.getOwner().replace('/','.')+"#"+handle.getName()+handle.getDesc());
                if(instruction instanceof InvokeDynamicInsnNode dynamic) {
                    calledMethodKeys.add(dynamic.bsm.getOwner().replace('/','.')+"#"+dynamic.bsm.getName()+dynamic.bsm.getDesc());
                    for(Object argument:dynamic.bsmArgs) if(argument instanceof org.objectweb.asm.Handle handle) {
                        calledMethodKeys.add(handle.getOwner().replace('/','.')+"#"+handle.getName()+handle.getDesc());
                    }
                }
            }
            if(linkageThrow) {
                int last=methodDefinitions.size()-1;
                if (addedDefinition && last >= 0) {
                    MethodDef prior=methodDefinitions.get(last);
                    methodDefinitions.set(last,new MethodDef(prior.source(),prior.owner(),prior.name(),prior.desc(),prior.access(),true,
                            prior.annotatedEntryPoint(),prior.sourceFile(),prior.sourceLine()));
                }
            }
        }
    }

    private static boolean hasDynamicEntryAnnotation(MethodNode method) {
        List<AnnotationNode> annotations=new ArrayList<>();
        if(method.visibleAnnotations!=null)annotations.addAll(method.visibleAnnotations);
        if(method.invisibleAnnotations!=null)annotations.addAll(method.invisibleAnnotations);
        for(AnnotationNode annotation:annotations) {
            String desc=annotation.desc==null?"":annotation.desc;
            if(desc.contains("EventHandler")||desc.contains("SubscribeEvent")||desc.contains("Subscribe")
                    ||desc.contains("Inject")||desc.contains("Overwrite")||desc.contains("Redirect")
                    ||desc.contains("Modify")||desc.contains("Wrap"))return true;
        }
        return false;
    }

    static boolean implicitJavaEntryPoint(String name,String desc) {
        return switch(name) {
            case "readResolve", "writeReplace" -> desc.equals("()Ljava/lang/Object;");
            case "readObject" -> desc.equals("(Ljava/io/ObjectInputStream;)V");
            case "writeObject" -> desc.equals("(Ljava/io/ObjectOutputStream;)V");
            case "readObjectNoData" -> desc.equals("()V");
            default -> false;
        };
    }

    private void analyzeMethodUsage() {
        int candidates=0;
        if (!callSitesComplete || !complete) {
            progress.accept("CONFLICT_METHOD_USAGE_UNRESOLVED method_usage_index_complete="+callSitesComplete
                    +" scan_complete="+complete+" candidate_analysis_skipped=true reason=incomplete_index_cannot_prove_absent_callers");
            return;
        }
        for(MethodDef method:methodDefinitions) {
            if(method.name().equals("<init>")||method.name().equals("<clinit>")
                    || implicitJavaEntryPoint(method.name(),method.desc()))continue;
            // Only private methods are candidates. Package/protected/public methods may be entry points,
            // virtual overrides, event handlers, reflection targets, or loader callbacks not visible here.
            if((method.access()&Opcodes.ACC_PRIVATE)==0
                    ||(method.access()&(Opcodes.ACC_ABSTRACT|Opcodes.ACC_NATIVE|Opcodes.ACC_SYNTHETIC|Opcodes.ACC_BRIDGE))!=0
                    ||method.annotatedEntryPoint())continue;
            String key=method.owner()+"#"+method.name()+method.desc();
            if(calledMethodKeys.contains(key))continue;
            candidates++;
            String target=method.owner()+"#"+method.name()+method.desc();
            if(method.linkageThrow())add("BROKEN_METHOD_CANDIDATE",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.POTENTIAL,
                    target,List.of(method.source()),"method_body_constructs_linkage_error_without_indexed_caller source_file="+method.sourceFile()+" source_line="+method.sourceLine()+" caller=none_in_scanned_bytecode invocation_type=unknown method_usage_index_complete="+callSitesComplete,
                    "static_candidate_only_reflection_events_and_loader_generated_calls_not_proven");
            else add("DEAD_CODE_CANDIDATE",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.POTENTIAL,
                    target,List.of(method.source()),"non_public_method_has_no_indexed_bytecode_caller source_file="+method.sourceFile()+" source_line="+method.sourceLine()+" caller=none_in_scanned_bytecode invocation_type=unknown method_usage_index_complete="+callSitesComplete,
                    "reflection_events_mixins_and_loader_entry_points_may_be_unseen_static_candidate_only");
        }
    }

    private void inspectMixin(String source, ClassNode cls, boolean conditional, int configPriority) {
        AnnotationNode mixin = annotation(cls.visibleAnnotations, cls.invisibleAnnotations, "/Mixin;");
        if (mixin == null) return;
        List<String> targets = new ArrayList<>();
        for (Object o : list(value(mixin, "value"))) if (o instanceof org.objectweb.asm.Type t) targets.add(t.getInternalName());
        for (Object o : list(value(mixin, "targets"))) targets.add(o.toString().replace('.', '/'));
        int priority = number(value(mixin, "priority"), configPriority);
        for (FieldNode field : cls.fields) {
            if (annotation(field.visibleAnnotations, field.invisibleAnnotations, "/Shadow;") != null)
                add("SHADOW_FIELD_DECLARATION", ConflictFinding.Risk.LOW, ConflictFinding.Confidence.DECLARED,
                        String.join("+", targets) + "#" + field.name + ":" + field.desc, List.of(source), "shadow_field_reference_declared",
                        "remapped_target_and_runtime_linkage_not_resolved_no_broken_field_claim");
        }
        for (MethodNode m : cls.methods) {
            List<AnnotationNode> annotations = new ArrayList<>();
            if (m.visibleAnnotations != null) annotations.addAll(m.visibleAnnotations);
            if (m.invisibleAnnotations != null) annotations.addAll(m.invisibleAnnotations);
            for (AnnotationNode a : annotations) {
                if (!(a.desc.startsWith("Lorg/spongepowered/asm/mixin/") || a.desc.startsWith("Lcom/llamalad7/mixinextras/"))) continue;
                String type = a.desc.substring(a.desc.lastIndexOf('/') + 1, a.desc.length() - 1);
                if (type.equals("Shadow")) {
                    // Shadows can be aliases/remapped/conditional. Do not label them broken from archive absence.
                    add("SHADOW_DECLARATION", ConflictFinding.Risk.LOW, ConflictFinding.Confidence.DECLARED,
                            String.join("+", targets) + "#" + m.name + m.desc, List.of(source), "shadow_reference_declared",
                            "target_linkage_requires_actual_transformed_class_not_static_proof"); continue;
                }
                if (!Set.of("Overwrite","Inject","Redirect","ModifyArg","ModifyArgs","ModifyVariable","ModifyConstant","ModifyExpressionValue","WrapOperation","WrapMethod","ModifyReturnValue").contains(type)) continue;
                List<String> selectors = new ArrayList<>();
                if (type.equals("Overwrite")) selectors.add(m.name + m.desc);
                else for (Object o : list(value(a,"method"))) selectors.add(o.toString());
                if (selectors.isEmpty()) {
                    add("MIXIN_DYNAMIC_SELECTOR", ConflictFinding.Risk.LOW, ConflictFinding.Confidence.UNKNOWN,
                            cls.name + "#" + m.name, List.of(source), "selector_not_literal_or_desc_selector", "not_compared"); continue;
                }
                String anchor = canonical(value(a,"at")) + ":slice=" + canonical(value(a,"slice"))
                        + ":index=" + canonical(value(a,"index")) + ":ordinal=" + canonical(value(a,"ordinal"));
                for (String target : targets) for (String selector : selectors) {
                    if (patches.size() >= MAX_PATCHES) {
                        if (!patchesCapped) { patchesCapped = true; incomplete(source, "patch_budget"); }
                        break;
                    }
                    Set<String> aliases=new TreeSet<>();aliases.add(selector);
                    Map<String,Set<String>> mappings=refmaps.getOrDefault(source+"|"+cls.name,Map.of());
                    aliases.addAll(mappings.getOrDefault(selector,Set.of()));
                    String mappedAnchor=anchor;
                    for(var mapping:mappings.entrySet())if(mapping.getValue().size()==1 && anchor.contains(mapping.getKey()))
                        mappedAnchor=mappedAnchor.replace(mapping.getKey(),mapping.getValue().iterator().next());
                    boolean remapped=aliases.size()>1 || !mappedAnchor.equals(anchor);
                    patches.add(new Patch(source, target, selector, type, mappedAnchor,
                            Boolean.TRUE.equals(value(a,"cancellable")), conditional || Boolean.FALSE.equals(value(mixin,"remap")), priority,
                            Set.copyOf(aliases),remapped,cls.name+"#"+m.name+m.desc,Objects.toString(cls.sourceFile,"unknown"),
                            java.util.stream.StreamSupport.stream(m.instructions.spliterator(),false).filter(n->n instanceof LineNumberNode).map(n->((LineNumberNode)n).line).findFirst().orElse(-1)));
                }
            }
        }
    }
    private void comparePatches() {
        Map<String,List<Patch>> byClass = new TreeMap<>();
        for (Patch p : patches) byClass.computeIfAbsent(p.targetClass(), k -> new ArrayList<>()).add(p);
        long comparisons = 0;
        for (var group : byClass.entrySet()) {
            List<Patch> ps = group.getValue();
            for (int i=0; i<ps.size(); i++) for (int j=i+1; j<ps.size(); j++) {
                if (++comparisons > 2_000_000) { incomplete("mixin", "comparison_budget"); return; }
                Patch a=ps.get(i), b=ps.get(j);
                if (a.source().equals(b.source()) || a.aliases().stream().noneMatch(x->b.aliases().stream().anyMatch(y->selectorOverlap(x,y)))) continue;
                boolean exact = a.method().equals(b.method()) && a.method().contains("(") && !a.method().contains("*");
                boolean sameAt = a.anchor().equals(b.anchor());
                boolean overwrite = a.type().equals("Overwrite") || b.type().equals("Overwrite");
                boolean bothOverwrite = a.type().equals("Overwrite") && b.type().equals("Overwrite");
                boolean redirects = a.type().equals("Redirect") && b.type().equals("Redirect");
                boolean harmless = a.type().equals("Inject") && b.type().equals("Inject") && !a.cancellable() && !b.cancellable();
                ConflictFinding.Risk risk = bothOverwrite ? ConflictFinding.Risk.HIGH : overwrite || (redirects && sameAt) ? ConflictFinding.Risk.HIGH
                        : harmless ? ConflictFinding.Risk.LOW : ConflictFinding.Risk.MEDIUM;
                if(!exact || a.conditional() || b.conditional() || a.refmapped() || b.refmapped())
                    if(risk.ordinal()>ConflictFinding.Risk.MEDIUM.ordinal())risk=ConflictFinding.Risk.MEDIUM;
                add("MIXIN_OVERLAP",risk, exact && !a.conditional() && !b.conditional() && !a.refmapped() && !b.refmapped() ? ConflictFinding.Confidence.DECLARED : ConflictFinding.Confidence.POTENTIAL,
                        group.getKey() + "#" + a.method() + "~" + b.method(), List.of(a.source(),b.source()),
                        a.type()+"+"+b.type()+",handler_a="+a.handler()+",mod_a="+a.source()+",file_a="+a.sourceFile()+",line_a="+a.sourceLine()
                        +",handler_b="+b.handler()+",mod_b="+b.source()+",file_b="+b.sourceFile()+",line_b="+b.sourceLine()
                        +",anchor_a="+a.anchor()+",anchor_b="+b.anchor()+",invocation_kind=mixin_injection_declared,same_anchor="+sameAt+",priorities="+a.priority()+"/"+b.priority()+",conditional="+(a.conditional()||b.conditional())+",refmap_candidates="+(a.refmapped()||b.refmapped())+",runtime_applied=unknown",
                        "risk_if_both_apply_not_proven_failure_mapping_candidates_checked_plugins_slices_and_transformation_order_unresolved_even_normal_injects_can_interact");
            }
        }
    }
    static boolean selectorOverlap(String a, String b) {
        if (a.equals(b)) return true;
        String na = a.contains("(") ? a.substring(0,a.indexOf('(')) : a;
        String nb = b.contains("(") ? b.substring(0,b.indexOf('(')) : b;
        if (na.contains("*") || nb.contains("*")) return na.equals("*") || nb.equals("*") || wildcard(na,nb) || wildcard(nb,na);
        return na.equals(nb) && (!a.contains("(") || !b.contains("("));
    }
    private static boolean wildcard(String pattern,String value) {
        return value.matches(Pattern.quote(pattern).replace("*", "\\E.*\\Q"));
    }
    private void inspectCoremods(ModArchive archive, ConflictArchiveAccess zip) throws Exception {
        byte[] index = read(zip,"META-INF/coremods.json"); if(index==null) return;
        JsonObject obj;
        try { obj=JsonParser.parseString(new String(index,StandardCharsets.UTF_8)).getAsJsonObject(); }
        catch(RuntimeException e) { invalid(archive.source(),"META-INF/coremods.json",e); return; }
        for(var e:obj.entrySet()) {
            byte[] script=read(zip,e.getValue().getAsString());
            if(script==null) { incomplete(archive.source(),"coremod_script_missing:"+e.getKey());continue; }
            // JS is never executed; comments/dynamic targets are not evidence of actual transforms.
            String text=new String(script,StandardCharsets.UTF_8);
            Matcher m=CORE_TARGET.matcher(text);boolean found=false;
            while(m.find()) {found=true;coreTargets.computeIfAbsent(m.group(1).replace('.','/'),k->new TreeSet<>()).add(archive.source());}
            add("COREMOD_DECLARATION",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                    e.getKey(),List.of(archive.source()),found?"literal_target_candidates_found":"dynamic_targets_not_resolved",
                    "javascript_not_executed_literals_may_be_comments_arbitrary_ASM_transformers_not_enumerable");
        }
    }
    private void compareCoremods() {
        coreTargets.forEach((target,sources)->{if(sources.size()>1)
            add("COREMOD_TARGET_CANDIDATE_OVERLAP",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.POTENTIAL,
                    target,sources,"same_literal_in_coremod_scripts","same_class_does_not_mean_same_instruction_or_actual_conflict");});
    }
    private void inspectRegistrations(String source,ClassNode cls) {
        for(MethodNode m:cls.methods) for(AbstractInsnNode ins:m.instructions) {
            if(!(ins instanceof MethodInsnNode call) || !call.owner.equals("net/minecraftforge/registries/DeferredRegister")
                    || !call.name.equals("register") || !call.desc.startsWith("(Ljava/lang/String;")) continue;
            // Narrow literal idiom: register("id", () -> ...). Never infer receiver namespace or registry type.
            AbstractInsnNode previous=ins.getPrevious();
            if(previous instanceof InvokeDynamicInsnNode) previous=previous.getPrevious();
            if(previous instanceof LdcInsnNode ldc && ldc.cst instanceof String name)
                registrations.add(new Registration(source,cls.name,name));
        }
    }
    private void compareRegistrations() {
        Map<String,List<Registration>> byName=new TreeMap<>();
        for(Registration r:registrations) byName.computeIfAbsent(r.name(),k->new ArrayList<>()).add(r);
        for(var e:byName.entrySet()) if(e.getValue().stream().map(Registration::source).distinct().count()>1)
            add("REGISTRY_LITERAL_OVERLAP",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                    e.getKey(),e.getValue().stream().map(Registration::source).toList(),"same_literal_in_DeferredRegister_calls",
                    "namespace_and_registry_type_unknown_not_a_duplicate_registry_id_runtime_error_required");
    }
    static AnnotationNode annotation(List<AnnotationNode> visible,List<AnnotationNode> invisible,String suffix) {
        if(visible!=null) for(AnnotationNode a:visible) if(a.desc.endsWith(suffix)) return a;
        if(invisible!=null) for(AnnotationNode a:invisible) if(a.desc.endsWith(suffix)) return a;
        return null;
    }
    static Object value(AnnotationNode a,String key) {
        if(a==null||a.values==null)return null;
        for(int i=0;i<a.values.size()-1;i+=2)if(key.equals(a.values.get(i)))return a.values.get(i+1);
        return null;
    }
    private static List<?> list(Object value) {return value==null?List.of():value instanceof List<?> l?l:List.of(value);}
    private static String canonical(Object value) { return canonical(value, 0); }
    private static String canonical(Object value, int depth) {
        if(value==null)return "default";
        if(depth>=64)return "depth_limit"; // audit M11: untrusted annotation trees are depth-bounded
        if(value instanceof AnnotationNode a) {
            TreeMap<String,String> fields=new TreeMap<>();
            if(a.values!=null) for(int i=0;i<a.values.size()-1;i+=2)fields.put(a.values.get(i).toString(),canonical(a.values.get(i+1), depth+1));
            return a.desc+fields;
        }
        if(value instanceof List<?> l)return l.stream().map(v -> canonical(v, depth+1)).toList().toString();
        if(value instanceof String[] a)return Arrays.toString(a);
        return value.toString();
    }
    private static int number(Object o,int fallback){return o instanceof Number n?n.intValue():fallback;}
    private static String str(JsonObject o,String k,String d){return o.has(k)?o.get(k).getAsString():d;}
    private static int integer(JsonObject o,String k,int d){return o.has(k)?o.get(k).getAsInt():d;}
    private static boolean bool(JsonObject o,String k,boolean d){try{return o.has(k)?o.get(k).getAsBoolean():d;}catch(RuntimeException e){return d;}}
}
