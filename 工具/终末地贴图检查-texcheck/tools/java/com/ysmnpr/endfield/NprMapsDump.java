package com.ysmnpr.endfield;

import com.elfmcys.ysm.buffer.BorrowedNativeBuffer;
import com.elfmcys.ysm.natives.image.Bc7;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import org.lwjgl.system.MemoryUtil;

/**
 * Texture check (handoff/texcheck): endfield_npr's per-material map compositor (NprMaps.build) on a package, then its
 * BC7 copy (NprMaps.compress, what a first load swaps in) decoded level by level. Writes into the out dir:
 * {@code layer<k>.rgba} (RGBA8 physical layer k, header int32 LE width, height), {@code layer<k>_bc7_L<n>.rgba}
 * (decoded BC7 level n), {@code sheet.png} (tiled maps) and {@code maps.json} (layer of each aligned kind, materials
 * with rect and maps, table entries).
 */
public final class NprMapsDump {
    private NprMapsDump() {}

    public static void run(byte[] packageZip, Path out, int resolution, float budgetMB) throws Exception {
        Files.createDirectories(out);
        var p = ModelPackageData.parse(packageZip);
        var t0 = System.nanoTime();
        var c = NprMaps.build(p, resolution, (long)(budgetMB * (1 << 20)));
        System.out.printf(Locale.ROOT, "maps: build %.0f ms, %d layers of %dx%d, sheet %s%n",
            (System.nanoTime() - t0) / 1e6, c.layers, c.width, c.height,
            c.sheet != null ? c.sheet.getWidth() + "x" + c.sheet.getHeight() : "none");
        var json = new StringBuilder("{");
        json.append(String.format(Locale.ROOT, "\"atlas\":[%.0f,%.0f],\"width\":%d,\"height\":%d,\"layers\":%d,",
            p.atlas()[0], p.atlas()[1], c.width, c.height, c.layers));
        json.append("\"layerOf\":{");
        for (var k = 0; k < NprMaps.ALIGNED.length; k++) {
            json.append(k == 0 ? "" : ",").append('"').append(NprMaps.ALIGNED[k]).append("\":").append(c.layerOf[k]);
        }
        json.append("},\"faceRect\":").append(Arrays.toString(p.faceRect())).append(",\"irisRect\":")
            .append(Arrays.toString(p.irisRect())).append(",\"materials\":[");
        var first = true;
        for (var e : p.materials().entrySet()) {
            var m = e.getValue();
            json.append(first ? "" : ",").append(String.format(Locale.ROOT, "%n{\"name\":\"%s\",\"rect\":%s,\"maps\":{",
                e.getKey(), Arrays.toString(m.rect())));
            first = false;
            var firstMap = true;
            for (var ref : m.maps().entrySet()) {
                json.append(firstMap ? "" : ",").append(String.format(Locale.ROOT,
                    "\"%s\":{\"file\":\"%s\",\"scale\":%s,\"offset\":%s}", ref.getKey(), ref.getValue().file(),
                    Arrays.toString(ref.getValue().scale()), Arrays.toString(ref.getValue().offset())));
                firstMap = false;
            }
            json.append("}}");
        }
        json.append("],\"table\":[");
        for (var i = 0; i < c.count; i++) {
            json.append(i == 0 ? "" : ",").append(Arrays.toString(Arrays.copyOfRange(c.table, i * 32, i * 32 + 32)));
        }
        json.append("]}\n");
        Files.writeString(out.resolve("maps.json"), json);
        if (c.sheet != null) {
            c.sheet.writeToFile(out.resolve("sheet.png"));
        }
        if (c.layers == 0) {
            c.close();
            return;
        }
        var layerBytes = c.width * c.height * 4;
        for (var l = 0; l < c.layers; l++) {
            var raw = new byte[layerBytes];
            c.pixels.get(l * layerBytes, raw);
            write(out.resolve("layer" + l + ".rgba"), c.width, c.height, raw);
        }
        var copy = c.copy();
        var t1 = System.nanoTime();
        var compressed = NprMaps.compress(copy);
        System.out.printf(Locale.ROOT, "maps: BC7 %s in %.0f ms%n", compressed ? "yes" : "NO", (System.nanoTime() - t1) / 1e6);
        if (compressed) {
            for (var level = 0; level <= NprMaps.MIP_LEVELS; level++) {
                var w = c.width >> level;
                var h = c.height >> level;
                var levelLayer = Bc7.chainBytes(w, h, 0);
                for (var l = 0; l < c.layers; l++) {
                    var at = NprMaps.bc7Offset(c.width, c.height, c.layers, level) + l * levelLayer;
                    var dst = MemoryUtil.memAlloc(w * h * 4);
                    try {
                        Bc7.decode(BorrowedNativeBuffer.at(copy.bc7, copy.bc7, (int)at, (int)levelLayer), w, h,
                            BorrowedNativeBuffer.at(dst, dst, 0, w * h * 4));
                        var raw = new byte[w * h * 4];
                        dst.get(0, raw);
                        write(out.resolve("layer" + l + "_bc7_L" + level + ".rgba"), w, h, raw);
                    } finally {
                        MemoryUtil.memFree(dst);
                    }
                }
            }
        }
        copy.close();
        c.close();
    }

    private static void write(Path file, int w, int h, byte[] rgba) throws java.io.IOException {
        var header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(w).putInt(h).array();
        try (var os = Files.newOutputStream(file)) {
            os.write(header);
            os.write(rgba);
        }
    }
}
