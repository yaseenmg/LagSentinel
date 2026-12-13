package com.yaseen.lagsentinel;

/**
 * Where a call came from, discovered from the live stack (1.19.4).
 *
 * <p>This used to live inside {@code BlackBox}, the separate journal file that existed so security records
 * would survive a destroyed log. Since 1.19.4 there is no separate file: every protection record is written
 * into the main session log (held in a bounded in-memory buffer while that log is dead or fault-blocked, and
 * replayed into the rebuilt session). What survives from the old class is only this stack inspection, which
 * never touched a file in the first place.
 */
final class OriginTrace {
    private OriginTrace() {}

    /**
     * Java package names are not sealed by default: a hostile mod can declare its OWN class inside the
     * {@code com.yaseen.lagsentinel} package and call a package-private method directly, no reflection
     * needed, and the stack walk above would misread it as "SELF" just because the name matches. This checks
     * where the class's bytecode actually came from (its jar/file location), which a name collision cannot
     * forge.
     */
    private static volatile java.security.CodeSource ownCodeSource;
    private static java.security.CodeSource ownCodeSource() {
        java.security.CodeSource cached = ownCodeSource;
        if (cached != null) return cached;
        try {
            java.security.ProtectionDomain domain = LagSentinel.class.getProtectionDomain();
            cached = domain == null ? null : domain.getCodeSource();
        } catch (Throwable ignored) {
            cached = null;
        }
        ownCodeSource = cached;
        return cached;
    }

    /** True only when {@code cls} was actually loaded from LagSentinel's own jar/classes location. */
    static boolean isGenuinelyOurs(Class<?> cls) {
        java.security.CodeSource expected = ownCodeSource();
        if (expected == null || expected.getLocation() == null) return true; // dev run with no jar: cannot check, do not false-flag
        try {
            java.security.CodeSource actual = cls.getProtectionDomain().getCodeSource();
            if (actual == null || actual.getLocation() == null) return false;
            return actual.getLocation().equals(expected.getLocation());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Gate for package-private test/recovery hooks (audit M10). A same-package class from a foreign jar can
     * call them directly, so the call is allowed only when the live stack is genuinely internal or comes
     * from a development/test classes directory (never a mod jar). Every call is recorded: allowed calls as
     * {@code CORE_TEST_HOOK}, refused ones as {@code CORE_TAMPER} through the hold-and-replay path.
     */
    static boolean allowInternalHook(String component, String action) {
        String origin = originFields();
        boolean allowed = origin.contains("origin_verdict=SELF") || callerFromClassesDirectory();
        if (allowed) {
            DiagnosticsLog.log("CORE_TEST_HOOK component=" + DiagnosticsLog.clean(component)
                    + " action=" + DiagnosticsLog.clean(action) + " outcome=allowed " + origin);
        } else {
            DiagnosticsLog.logOrHold("CORE_TAMPER component=" + DiagnosticsLog.clean(component)
                    + " action=" + DiagnosticsLog.clean(action) + " outcome=refused " + origin);
        }
        return allowed;
    }

    /** True when the first non-infrastructure caller was loaded from a directory (Gradle test output, dev run). */
    private static boolean callerFromClassesDirectory() {
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            String cls = frame.getClassName();
            if (cls == null || cls.equals(OriginTrace.class.getName())) continue;
            if (cls.startsWith("java.") || cls.startsWith("javax.") || cls.startsWith("jdk.") || cls.startsWith("sun.")) continue;
            try {
                Class<?> caller = Class.forName(cls, false, Thread.currentThread().getContextClassLoader());
                java.security.CodeSource source = caller.getProtectionDomain().getCodeSource();
                if (source == null || source.getLocation() == null) return true; // nothing to judge: do not false-flag
                return java.nio.file.Files.isDirectory(java.nio.file.Path.of(source.getLocation().toURI()));
            } catch (Throwable unreadable) {
                return false;
            }
        }
        return false;
    }

    /**
     * Where the current call came from, discovered from the live stack (never from what the caller claims).
     * The first frame outside this mod and outside the JDK/library layer is the origin: a frame of this mod
     * means the request was born inside the mod, anything else - indexed mod, unindexed class or a package
     * squatter - is foreign (audit M3: an unindexed foreign class used to leave the verdict at SELF because
     * the search kept going past it).
     */
    static String originFields() {
        StackTraceElement[] stack = Thread.currentThread().getStackTrace();
        String foreignMod = null, originClass = "unknown", originMethod = "unknown";
        boolean selfSeen = false;
        for (StackTraceElement frame : stack) {
            String cls = frame.getClassName();
            if (cls == null) continue;
            if (cls.equals(OriginTrace.class.getName()) || cls.equals(OperatingMode.class.getName())) continue;
            if (cls.startsWith("java.") || cls.startsWith("javax.") || cls.startsWith("jdk.") || cls.startsWith("sun.")
                    || cls.startsWith("net.minecraft.") || cls.startsWith("com.mojang.")
                    || cls.startsWith("net.minecraftforge.") || cls.startsWith("net.fabricmc.")
                    || cls.startsWith("cpw.mods.")
                    || cls.startsWith("io.netty.") || cls.startsWith("org.spongepowered.")
                    || cls.startsWith("org.objectweb.asm.")) continue;
            if (cls.startsWith("com.yaseen.lagsentinel.")) {
                boolean genuine;
                try {
                    genuine = isGenuinelyOurs(Class.forName(cls, false, Thread.currentThread().getContextClassLoader()));
                } catch (Throwable t) {
                    genuine = false; // could not confirm the jar it came from: do not trust the name match
                }
                if (!genuine) {
                    // same package name, different jar: this is forged, not self - treat it as the foreign origin
                    foreignMod = "unknown_package_squatter";
                    originClass = cls;
                    originMethod = frame.getMethodName();
                    break;
                }
                selfSeen = true;
                originClass = cls;
                originMethod = frame.getMethodName();
                continue;
            }
            String mod = ModPackageIndex.modOfClassName(cls);
            if ("lagsentinel".equals(mod)) { // indexed to our own jar through a relocated package
                selfSeen = true;
                originClass = cls;
                originMethod = frame.getMethodName();
                continue;
            }
            // the first non-self frame decides: a known mod is named, an unindexed class stays unknown,
            // but either way the verdict is no longer SELF (audit M3)
            foreignMod = mod == null ? "unknown" : mod;
            originClass = cls;
            originMethod = frame.getMethodName();
            break;
        }
        String verdict = "unknown_package_squatter".equals(foreignMod) ? "FORGED_PACKAGE"
                : foreignMod != null ? "SUSPECTED" : (selfSeen ? "SELF" : "UNKNOWN");
        return "origin_verdict=" + verdict
                + " origin_mod=" + (foreignMod == null ? "none" : foreignMod)
                + " origin_class=" + DiagnosticsLog.clean(originClass)
                + " origin_method=" + DiagnosticsLog.clean(originMethod)
                + " actor_thread=" + DiagnosticsLog.clean(Thread.currentThread().getName());
    }
}
