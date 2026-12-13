package com.yaseen.lagsentinel;
import java.nio.file.*;
public class T { public static void main(String[] a) throws Exception {
  Path dir = Files.createTempDirectory("cb");
  DiagnosticsLog.start(dir, "client");
  for (int i=0;i<3;i++) DiagnosticsLog.log("HITCH_ATTRIBUTION side=client duration_ms=800 phase=steady samples=40 top_mod=foo top_mod_share=90% top_mod_frame=A.b(A.java:1) all_stack_frame_examples=foo[x]");
  DiagnosticsLog.log("WORLD_SNAPSHOT side=server dimension=d entities=5");
  DiagnosticsLog.shutdown("test", 3000);
  Path f = Files.list(dir.resolve(DiagnosticsLog.LOG_FOLDER)).filter(p->p.toString().endsWith(".txt")).findFirst().get();
  System.out.println(f.getFileName()); Files.readAllLines(f).forEach(l -> System.out.println(l.length() > 200 ? l.substring(0,200) : l));
}}
