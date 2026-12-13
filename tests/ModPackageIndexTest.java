package com.yaseen.lagsentinel;
import java.io.*; import java.nio.file.*; import java.util.*; import java.util.zip.*;
public class IdxTest {
  static int fails = 0;
  static void eq(String what, Object got, Object want){ boolean ok = Objects.equals(got,want); if(!ok) fails++; System.out.println((ok?"PASS ":"FAIL ")+what+" -> "+got+(ok?"":" (wanted "+want+")")); }
  static Path jar(Path dir,String name,String... entries) throws IOException { Path p=dir.resolve(name); try(ZipOutputStream z=new ZipOutputStream(Files.newOutputStream(p))){ for(String e:entries){ z.putNextEntry(new ZipEntry(e)); z.write(1); z.closeEntry(); } } return p; }
  public static void main(String[] a) throws Exception {
    Path d=Paths.get(a[0]);
    ModAttribution.setKnownMods(List.of("alpha","beta","gamma","delta","architectury"));
    Path A=jar(d,"alpha.jar","com/alpha/core/Main.class","com/alpha/core/Main$1.class","com/alpha/util/Tool.class","com/shared/Both.class","META-INF/x/Fake.class","module-info.class","net/minecraft/world/Patched.class");
    Path B=jar(d,"beta.jar","org/beta/Thing.class","com/shared/Both.class");
    Path G=jar(d,"multi.jar","com/multi/M.class");
    Path L=jar(d,"arch.jar","dev/architectury/Lib.class");
    Path bad=d.resolve("broken.jar"); Files.write(bad,new byte[]{1,2,3});
    Path dirMod=d.resolve("classes"); Files.createDirectories(dirMod.resolve("com/delta/x")); Files.write(dirMod.resolve("com/delta/x/D.class"),new byte[]{1});
    ModPackageIndex.build(List.of(new ModPackageIndex.ModFile(A,List.of("alpha")),new ModPackageIndex.ModFile(B,List.of("beta")),
      new ModPackageIndex.ModFile(G,List.of("gamma","gamma2")),new ModPackageIndex.ModFile(L,List.of("architectury")),
      new ModPackageIndex.ModFile(bad,List.of("beta")),new ModPackageIndex.ModFile(dirMod,List.of("delta"))));
    System.out.println(ModPackageIndex.summary());
    eq("class in own package", ModPackageIndex.modOfClassName("com.alpha.core.Main"), "alpha");
    eq("inner class", ModPackageIndex.modOfClassName("com.alpha.core.Main$1"), "alpha");
    eq("second package of same mod", ModPackageIndex.modOfClassName("com.alpha.util.Tool"), "alpha");
    eq("other mod", ModPackageIndex.modOfClassName("org.beta.Thing"), "beta");
    eq("package in two mods is ambiguous", ModPackageIndex.modOfClassName("com.shared.Both"), null);
    eq("unknown package", ModPackageIndex.modOfClassName("com.nobody.Thing"), null);
    eq("parent package is never matched", ModPackageIndex.modOfClassName("com.alpha.Missing"), null);
    eq("subpackage not in jar is not matched", ModPackageIndex.modOfClassName("com.alpha.core.deeper.X"), null);
    eq("META-INF not indexed", ModPackageIndex.modOfClassName("META-INF.x.Fake"), null);
    eq("minecraft package never indexed", ModPackageIndex.modOfClassName("net.minecraft.world.Patched"), null);
    eq("jdk class", ModPackageIndex.modOfClassName("java.util.ArrayList"), null);
    eq("multi-mod jar not guessed", ModPackageIndex.modOfClassName("com.multi.M"), null);
    eq("library-like id from base list stays unnamed or named by ModAttribution", ModPackageIndex.modOfClassName("dev.architectury.Lib"), ModAttribution.modOf("architectury"));
    eq("directory (dev env) mod", ModPackageIndex.modOfClassName("com.delta.x.D"), "delta");
    eq("default package / null", ModPackageIndex.modOfClassName("Plain"), null);
    eq("null name", ModPackageIndex.modOfClassName(null), null);
    ModPackageIndex.clearForTest();
    eq("cleared index knows nothing", ModPackageIndex.modOfClassName("com.alpha.core.Main"), null);
    eq("ready false when empty", ModPackageIndex.ready(), false);
    System.out.println(fails==0?"ALL PASS":"FAILS="+fails);
  }
}
