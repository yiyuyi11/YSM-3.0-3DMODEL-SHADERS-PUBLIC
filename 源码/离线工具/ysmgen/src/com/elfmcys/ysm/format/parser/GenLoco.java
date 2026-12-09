package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.format.schema.file.FileChunkDataSource;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.model.catalog.RawModelImporter;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.util.ProtoUtil;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Converts model folders the way the client does (RawModelImporter capture + convert, as GenMxc) and reports, per
 * model, the conversion time, the .mxc size and the main animation set clip by clip (serialized size and SHA-256), so
 * two builds compare per clip. Each .mxc is deleted once read.
 * Usage: GenLoco <out.tsv> <modelDir>... ; writes out.tsv (model, seconds, mxc bytes, main set bytes, clips, loco clips,
 * loco bytes) and out.tsv.clips (model, clip, bytes, sha256).
 */
public final class GenLoco {
    public static void main(String[] args) throws Exception {
        com.elfmcys.ysm.natives.NativeRuntime.load(System.getenv("YSM_NATIVE_PATH"));
        com.elfmcys.ysm.natives.NativeRuntime.initialize(
            com.elfmcys.ysm.natives.NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.WARN));
        var rows = new StringBuilder("model\tseconds\tmxc_bytes\tmain_bytes\tclips\tloco_clips\tloco_bytes\n");
        var clips = new StringBuilder();
        var stage = Files.createTempDirectory("genloco");
        var importer = new RawModelImporter(DefaultAnimationFilter.keepAll());
        var hex = HexFormat.of();
        for (var i = 1; i < args.length; i++) {
            var dir = Path.of(args[i]);
            var model = dir.getFileName().toString();
            var start = System.nanoTime();
            Path mxc;
            try (var captured = importer.capture(dir)) {
                mxc = importer.convert(captured, stage).stagedContainer();
            }
            var seconds = (System.nanoTime() - start) / 1e9;
            var size = Files.size(mxc);
            byte[] bytes;
            try (var channel = FileChannel.open(mxc, StandardOpenOption.READ)) {
                var view = new ModelFileView(channel);
                var payload = view.getFileView().readBlobPayload(() -> false, new FileChunkDataSource(mxc),
                    view.getPlayer().descriptor().blobId(), BufferType.ARRAY).nio();
                bytes = new byte[payload.remaining()];
                payload.get(bytes);
            }
            Files.delete(mxc);
            var main = ModelDataProto.parseFrom(bytes).animationFiles().get("main");
            var count = 0;
            var loco = 0;
            var locoBytes = 0L;
            for (var animation : main.animations()) {
                var serialized = ProtoUtil.serializeToArray(animation);
                count++;
                if (animation.name().startsWith("loco:")) {
                    loco++;
                    locoBytes += serialized.length;
                }
                clips.append(model).append('\t').append(animation.name()).append('\t').append(serialized.length)
                    .append('\t').append(hex.formatHex(MessageDigest.getInstance("SHA-256").digest(serialized)))
                    .append('\n');
            }
            rows.append(String.format(Locale.ROOT, "%s\t%.2f\t%d\t%d\t%d\t%d\t%d%n", model, seconds, size,
                ProtoUtil.serializeToArray(main).length, count, loco, locoBytes));
            System.out.printf(Locale.ROOT, "%s: %.2f s, mxc %d bytes, %d clips (%d loco)%n", model, seconds, size,
                count, loco);
        }
        Files.delete(stage);
        Files.writeString(Path.of(args[0]), rows);
        Files.writeString(Path.of(args[0] + ".clips"), clips);
    }
}
