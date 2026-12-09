package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.natives.NativeRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

/** Counts Molang compiles of one conversion: calls, distinct (source, mode), duplicate share. args: out dir, model dir. */
public final class MolangStats {
    public static void main(String[] args) throws Exception {
        NativeRuntime.load(System.getenv("YSM_NATIVE_PATH"));
        NativeRuntime.initialize(NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.WARN));
        var counts = new HashMap<String, Integer>();
        var calls = new int[1];
        var bytes = new long[2];
        MolangFrontend.CompilationObserver observer = (source, mode, location, result) -> {
            calls[0]++;
            bytes[0] += source.length();
            if (counts.merge(mode + "\0" + source, 1, Integer::sum) == 1) {
                bytes[1] += source.length();
            }
        };
        var out = Path.of(args[0]);
        Files.createDirectories(out);
        try (var vfs = new Directory(Path.of(args[1]))) {
            var t0 = System.nanoTime();
            var file = ModelParser.parse(vfs, out, DefaultAnimationFilter.keepAll(), observer);
            System.out.printf("parse %.2f s%n", (System.nanoTime() - t0) / 1e9);
            Files.deleteIfExists(file);
        }
        System.out.printf("molang calls %d distinct %d chars %d distinct chars %d%n", calls[0], counts.size(), bytes[0],
            bytes[1]);
        counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(8).forEach(e -> System.out
            .printf("  %6d x %s%n", e.getValue(), e.getKey().replace('\0', ' ').substring(0,
                Math.min(100, e.getKey().length()))));
        System.exit(0);
    }
}
