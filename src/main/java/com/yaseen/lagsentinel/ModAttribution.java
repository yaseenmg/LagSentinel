package com.yaseen.lagsentinel;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Decides which mod a stack frame belongs to. Forge names the module of a mod after its mod id.
 * Frames of the JDK, Minecraft, Forge and libraries are not mods.
 *
 * A mod whose module name differs from its mod id is still reported under its module name.
 */
final class ModAttribution {
    private static final Set<String> BASE = Set.of("minecraft", "forge", "fabric", "fabricloader", "fabric-api", "fabric_api");
    private static final String SELF = "lagsentinel";

    /**
     * Render-only mods (session-11 report 2.1): they draw the chunks that already exist, they never request or
     * keep chunks loaded, so they can never be named as the owner of chunk work. Blaming a renderer for chunk
     * tracking is like blaming the painter for building the house.
     */
    private static final Set<String> RENDER_MODS = Set.of("embeddium", "oculus", "sodium");

    /**
     * Library / platform mods (session-11 report 2.3): a hitch inside their code is not their fault — the real
     * caller is deeper in the stack. minecraft and forge are already excluded by BASE; fastutil by LIBRARY_MODULES.
     */
    private static final Set<String> LIBRARY_LIKE = Set.of("architectury");

    /** True for render-only mods: they are never named as a cause, not even as a candidate. */
    static boolean isRenderMod(String mod) { return mod != null && RENDER_MODS.contains(mod); }

    /** True when the id is in Forge's mod list (the chunk ticket probe validates ticket owners with it). */
    static boolean isKnownMod(String mod) {
        Set<String> known = knownMods;
        return mod != null && known != null && known.contains(mod);
    }

    /** True for libraries/platform code: never the top_mod; the stack walk continues to the first real mod. */
    static boolean isLibraryLike(String mod) {
        return mod != null && (LIBRARY_LIKE.contains(mod) || BASE.contains(mod) || LIBRARY_MODULES.contains(mod)
                || mod.startsWith("fabric-"));
    }

    /** Library modules whose names contain no dot, so they cannot be told apart from mod ids by shape. */
    private static final Set<String> LIBRARY_MODULES = Set.of(
            "joptsimple", "mixin", "mixinextras", "authlib", "brigadier", "datafixerupper", "logging", "jna", "oshi", "patchy",
            "text2speech", "netty", "gson", "guava", "slf4j", "jimfs", "mergetool", "securejarhandler", "jarjar",
            "jline", "lwjgl", "joml", "eventbus", "coremods", "accesstransformers", "terminalconsole", "nashorn",
            "fmlcore", "javafmllanguage", "lowcodelanguage", "mclanguage", "modlauncher", "bootstraplauncher",
            "unsafe", "asm", "icu4j", "fastutil", "fml_loader", "fmlloader", "fml_earlydisplay", "fmlearlydisplay", "forgespi",
            "nightconfig", "fabricloader", "fabric-loader", "fabric_loader", "fabric-api", "fabric_api", "sponge-mixin",
            "mixin_extras", "mixinextras-common");

    private static volatile Set<String> knownMods;

    private ModAttribution() {}

    /** Mod ids from Forge's mod list; module names that match one of them are always treated as mods. */
    static void setKnownMods(Collection<String> modIds) {
        knownMods = modIds == null ? null : new HashSet<>(modIds);
    }

    /** The mod id (module name) of the frame, or null for the JDK, Minecraft, Forge and libraries. */
    static String modOf(StackTraceElement frame) {
        String mod = modOf(frame.getModuleName());
        if (mod != null) return mod;
        // Fabric loads mods on the classpath (unnamed module), so the module name is null;
        // the package index built from the mod jars still names the owning mod.
        return ModPackageIndex.modOfClassName(frame.getClassName());
    }

    /** Once Forge's mod list is known, a dotless module is only a mod when it is IN that list (audit L3:
     *  unknown library modules used to be blamed as mods). Before the list exists the old shape-based
     *  fallback is kept, so early startup and standalone tests still attribute something. */
    static String modOf(String module) {
        if (module == null || module.isEmpty()) return null;
        // Java 9 stack traces may expose a named module as modid@version.
        // Forge's ModList contains the id without the version suffix.
        String normalized = module;
        int at = normalized.indexOf('@');
        if (at > 0) normalized = normalized.substring(0, at);
        // The recorder's own formatting/sampling code must not be reported as
        // the workload that caused the hitch it is measuring.
        if (SELF.equals(normalized)) return null;
        if (isJdkModule(normalized) || BASE.contains(normalized) || LIBRARY_MODULES.contains(normalized)
                || normalized.startsWith("fabric-")) return null;
        Set<String> known = knownMods;
        if (known != null) return known.contains(normalized) ? normalized : null;
        if (normalized.indexOf('.') >= 0) return null;
        return normalized;
    }

    static boolean isJdk(StackTraceElement frame) {
        String module = frame.getModuleName();
        if (module != null) return isJdkModule(module);
        String cls = frame.getClassName();
        return cls.startsWith("java.") || cls.startsWith("jdk.") || cls.startsWith("sun.") || cls.startsWith("javax.");
    }

    static boolean isSelf(StackTraceElement frame) {
        String module = frame.getModuleName();
        if (module != null) {
            int at = module.indexOf('@');
            if (at > 0) module = module.substring(0, at);
            if (SELF.equals(module)) return true;
        }
        return frame.getClassName().startsWith("com.yaseen.lagsentinel.");
    }

    private static boolean isJdkModule(String module) {
        return module.startsWith("java.") || module.startsWith("jdk.") || module.equals("java.base");
    }

    /** "SimpleClass.method(File.java:12)". */
    static String shortFrame(StackTraceElement frame) {
        String cls = frame.getClassName();
        String simple = cls.substring(cls.lastIndexOf('.') + 1);
        String file = frame.getFileName();
        return simple + "." + frame.getMethodName() + "(" + (file == null ? "unknown" : file)
                + (frame.getLineNumber() >= 0 ? ":" + frame.getLineNumber() : "") + ")";
    }

    /** "module/SimpleClass.method(File.java:12)". */
    static String fullFrame(StackTraceElement frame) {
        String module = frame.getModuleName();
        return (module == null ? "unknown" : module) + "/" + shortFrame(frame);
    }
}
