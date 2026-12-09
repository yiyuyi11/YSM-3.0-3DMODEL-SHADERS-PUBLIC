package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.schema.model.ModelOriginVersion;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.natives.NativeRuntime;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * LoadTime harness: the catalog's cold conversion (ModelParser.compile straight over the model folder's Directory, as
 * RawModelImporter.convert(VirtualFileSystem, Staging)) of each folder, timed (wall, process CPU), the container's
 * SHA-256 printed so runs before and after a change compare byte for byte.
 * args: out dir, [-repeat N], model folders...
 */
public final class LoadTimeProfile {
    public static void main(String[] args) throws Exception {
        NativeRuntime.load(System.getenv("YSM_NATIVE_PATH"));
        NativeRuntime.initialize(
            NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.WARN));
        var out = Path.of(args[0]);
        Files.createDirectories(out);
        var os = (com.sun.management.OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean();
        var repeat = 1;
        var first = 1;
        if (args.length > 2 && args[1].equals("-repeat")) {
            repeat = Integer.parseInt(args[2]);
            first = 3;
        }
        for (var round = 0; round < repeat; round++) {
            for (var i = first; i < args.length; i++) {
                var dir = Path.of(args[i]);
                var file = out.resolve(dir.getFileName() + ".mxc");
                var gc0 = gcMillis();
                long w0 = System.nanoTime();
                long c0 = os.getProcessCpuTime();
                RawCompileResult result;
                try (var vfs = new Directory(dir); var channel = FileChannel.open(file, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    result = ModelParser.compile(vfs, channel, file, DefaultAnimationFilter.keepAll(),
                        ModelOriginVersion.CURRENT_RELEASE);
                }
                long w1 = System.nanoTime();
                long c1 = os.getProcessCpuTime();
                var bytes = Files.readAllBytes(file);
                var sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                System.out.printf("LTP round %d %s wall %.2f s cpu %.2f s gc %d ms size %d sha256 %s id %s%n", round,
                    dir.getFileName(), (w1 - w0) / 1e9, (c1 - c0) / 1e9, gcMillis() - gc0, bytes.length,
                    sha.substring(0, 16), result.modelHash());
                if (System.getenv("LTP_KEEP") == null) {
                    Files.delete(file);
                }
            }
        }
        System.exit(0);
    }

    private static long gcMillis() {
        var total = 0L;
        for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            total += Math.max(0, gc.getCollectionTime());
        }
        return total;
    }
}
