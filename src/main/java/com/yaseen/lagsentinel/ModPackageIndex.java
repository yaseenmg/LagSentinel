package com.yaseen.lagsentinel;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Maps a class name to the mod whose jar contains that class's package. Forge loads every mod through the same class
 * loaders (TRANSFORMER, MC-BOOTSTRAP ...), so a JFR allocation sample cannot name its mod by loader; the package of the
 * sampled class can. The index is built once from the files of the mods Forge lists.
 *
 * <p>Precision rules (a wrong name is worse than no name): a package found in the jars of two different mods is
 * ambiguous and maps to nothing; Minecraft, Forge, Mojang and JDK packages are never indexed; only an exact package match
 * counts, never a parent package; a jar that declares more than one mod maps to nothing; classes inside nested jars are
 * not indexed (they stay unattributed).
 *
 * <p>Relocated/shaded packages (1.19.0): a package under a system prefix (cpw.mods., org.spongepowered., org.objectweb.asm.,
 * sun.) is normally left unindexed because those prefixes belong to launcher, Mixin and ASM infrastructure. The exception
 * is evidence-based: when the mod's OWN jar physically contains the package AND the mod id is one of the package's
 * segments, the package is indexed to that mod (mutil shades its classes into cpw.mods.mutil - the 2026-12-09 session
 * attributed mutil only through its main package and had no visibility into its relocated part). A system package root
 * (modlauncher, securejarhandler, the Mixin/ASM engines) is never indexed even then, and every skipped package is counted
 * in the summary as never_prefix_skipped so the blind spot stays measurable.
 */
final class ModPackageIndex {
    private static final String AMBIGUOUS = "\u0000";
    private static final int MAX_CLASSES_PER_JAR = 60_000;
    private static final String[] NEVER = {"net.minecraft.", "net.minecraftforge.", "net.fabricmc.", "com.mojang.", "java.", "javax.", "jdk.",
        "sun.", "org.spongepowered.", "cpw.mods.", "org.objectweb.asm."};
    /** System package roots that stay unindexed even when a mod jar physically contains them. */
    private static final String[] SYSTEM_ROOTS = {"cpw.mods.modlauncher", "cpw.mods.bootstraplauncher", "cpw.mods.securejarhandler",
        "org.spongepowered.asm", "org.objectweb.asm", "net.minecraftforge", "net.fabricmc", "net.minecraft", "com.mojang"};

    private static volatile Map<String, String> packages = Map.of();
    private static volatile String summary = "not_built";

    private ModPackageIndex() {}

    /** One mod file and the ids of the mods it declares. */
    record ModFile(Path path, List<String> modIds) {}

    /** Builds the index; safe to call more than once (the last call wins). Never throws. */
    static void build(Collection<ModFile> files) {
        long start = System.nanoTime();
        Map<String, String> map = new HashMap<>();
        int jarsRead = 0, jarsFailed = 0, ambiguous = 0, multiMod = 0, relocationIndexed = 0, neverSkipped = 0, classCapHit = 0;
        Set<String> mods = new HashSet<>();
        for (ModFile file : files) {
            if (file == null || file.path() == null || file.modIds() == null || file.modIds().isEmpty()) continue;
            if (file.modIds().size() > 1) { multiMod++; continue; }
            String mod = file.modIds().get(0);
            Set<String> found = new HashSet<>();
            boolean truncated;
            try {
                truncated = listPackages(file.path(), found);
                jarsRead++;
            } catch (IOException | RuntimeException e) {
                jarsFailed++;
                continue;
            }
            if (truncated) classCapHit++;
            for (String pkg : found) {
                if (truncated) {
                    // audit L2: this jar was only partially listed, so its packages are not
                    // authoritative - mark them ambiguous instead of guessing the owner.
                    map.put(pkg, AMBIGUOUS);
                    ambiguous++;
                    continue;
                }
                if (isNever(pkg)) {
                    // the one evidence-based exception: the mod's own jar contains the package and the
                    // mod id names it (relocated/shaded code, e.g. cpw.mods.mutil inside mutil.jar)
                    if (isRelocationEvidence(pkg, mod)) {
                        String previous = map.putIfAbsent(pkg, mod);
                        if (previous != null && !previous.equals(mod) && !AMBIGUOUS.equals(previous)) {
                            map.put(pkg, AMBIGUOUS);
                            ambiguous++;
                        } else relocationIndexed++;
                    } else neverSkipped++;
                    continue;
                }
                String previous = map.putIfAbsent(pkg, mod);
                if (previous != null && !previous.equals(mod) && !AMBIGUOUS.equals(previous)) {
                    map.put(pkg, AMBIGUOUS);
                    ambiguous++;
                }
            }
            mods.add(mod);
        }
        packages = map;
        summary = "mods=" + mods.size() + ",packages=" + map.size() + ",ambiguous=" + ambiguous + ",multi_mod_jars=" + multiMod
                + ",unreadable=" + jarsFailed + ",relocation_indexed=" + relocationIndexed + ",never_prefix_skipped=" + neverSkipped
                + ",class_cap_hit=" + classCapHit
                + ",build_ms=" + (System.nanoTime() - start) / 1_000_000L;
    }

    /** A never-prefix package that THIS jar may claim: the mod id is one of the package's own segments. */
    private static boolean isRelocationEvidence(String pkg, String mod) {
        for (String root : SYSTEM_ROOTS) if (pkg.equals(root) || pkg.startsWith(root + ".")) return false;
        for (String segment : pkg.split("\\.")) if (segment.equals(mod)) return true;
        return false;
    }

    /** The mod that owns the exact package of this class, or null when unknown, ambiguous or not a mod class. */
    static String modOfClassName(String className) {
        if (className == null) return null;
        int dot = className.lastIndexOf('.');
        if (dot <= 0) return null;
        String mod = packages.get(className.substring(0, dot));
        if (mod == null || AMBIGUOUS.equals(mod)) return null;
        return ModAttribution.modOf(mod); // library-like and base modules stay unnamed
    }

    static boolean ready() { return !packages.isEmpty(); }

    /** For the allocation log lines: how much the index knows (so "no mod found" can be judged). */
    static String summary() { return summary; }

    static void clearForTest() { packages = Map.of(); summary = "not_built"; }

    private static boolean isNever(String pkg) {
        for (String prefix : NEVER) if (pkg.startsWith(prefix) || (pkg + ".").equals(prefix)) return true;
        return false;
    }

    /** Lists packages; the boolean says the jar walk hit the class cap and is therefore incomplete. */
    private static boolean listPackages(Path path, Set<String> out) throws IOException {
        if (Files.isDirectory(path)) { // development environment: build/classes
            return walk(path, out);
        }
        URI uri = URI.create("jar:" + path.toUri());
        try (FileSystem fs = FileSystems.newFileSystem(uri, Map.of())) {
            return walk(fs.getPath("/"), out);
        } catch (java.nio.file.FileSystemAlreadyExistsException exists) {
            return walk(FileSystems.getFileSystem(uri).getPath("/"), out);
        }
    }

    private static boolean walk(Path root, Set<String> out) throws IOException {
        int[] classes = {0};
        boolean[] truncated = {false};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String name = root.relativize(dir).toString().replace('\\', '/');
                return name.startsWith("META-INF") ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String name = file.getFileName().toString();
                if (name.endsWith(".class") && !name.equals("module-info.class")) {
                    Path parent = root.relativize(file).getParent();
                    if (parent != null) out.add(parent.toString().replace('\\', '/').replace('/', '.'));
                    if (++classes[0] >= MAX_CLASSES_PER_JAR) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return truncated[0];
    }
}
