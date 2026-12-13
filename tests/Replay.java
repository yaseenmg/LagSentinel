package com.yaseen.lagsentinel;
import java.nio.file.*; import java.time.Instant; import java.util.*;
public class Replay {
    public static void main(String[] a) throws Exception {
        LogPolicy.configure(true, 500, 60);
        List<String> in = Files.readAllLines(Paths.get(a[0]));
        List<String> out = new ArrayList<>(); long last = 0; long chars = 0, inChars = 0;
        for (String line : in) {
            inChars += line.length() + 1;
            int bar = line.indexOf(" | "); if (bar < 0) { continue; }
            long ms = Instant.parse(line.substring(0, bar)).toEpochMilli(); last = ms;
            for (String o : LogPolicy.process(line.substring(bar + 3), ms)) { out.add(line.substring(0, bar) + " | " + o); }
        }
        for (String o : LogPolicy.flush(last)) out.add(Instant.ofEpochMilli(last) + " | " + o);
        out.add(0, Instant.ofEpochMilli(last) + " | " + LogPolicy.summaryLine());
        out.add("--- DETAIL_APPENDIX ---"); out.addAll(LogPolicy.details());
        for (String o : out) chars += o.length() + 1;
        Files.write(Paths.get(a[1]), out);
        System.out.println("in_lines=" + in.size() + " in_chars=" + inChars + " out_lines=" + out.size() + " out_chars=" + chars);
    }
}
