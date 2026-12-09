package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.natives.image.Bc7;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SkinnedMeshProto;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Texture check (handoff/texcheck): runs YSM's humanoid import on a model and dumps what its texture pipeline made:
 * <ul>
 * <li>{@code atlas.rgba}: the colour atlas, full resolution (header: int32 LE width, height; then R, G, B, A bytes);</li>
 * <li>{@code atlas_bc7_L<n>.rgba}: the converter's BC7 copy of it decoded, every level (absent when it keeps none);</li>
 * <li>{@code spec.rgba}, {@code spec_bc7_L0.rgba}: the class (specular) map and its BC7 copy, level 0;</li>
 * <li>{@code regions.json}: per source material: name, glTF image, alpha mode, cutoff, factor, atlas region, tiling;</li>
 * <li>{@code npr.zip}: the endfield_npr package; then {@code com.ysmnpr.endfield.NprMapsDump} (same JVM) composites its
 * per-material map layers as endfield_npr does, RGBA8 and BC7 (decoded), into {@code maps/};</li>
 * <li>{@code thumb/}: LocoDump's files for thumb.py (main.json, model.json, mesh.bin, uv.bin, atlas.rgba &lt;= 1024).</li>
 * </ul>
 * Usage: TexDump &lt;model file&gt; &lt;out dir&gt; [mapResolution] [mapBudgetMB]
 */
public final class TexDump {
    public static void main(String[] args) throws Exception {
        com.elfmcys.ysm.natives.NativeRuntime.load(System.getenv("YSM_NATIVE_PATH"));
        com.elfmcys.ysm.natives.NativeRuntime.initialize(
            com.elfmcys.ysm.natives.NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.WARN));
        var model = Path.of(args[0]);
        var out = Path.of(args[1]);
        Files.createDirectories(out.resolve("thumb"));
        var data = Files.readAllBytes(model);
        var buffer = ByteBuffer.allocateDirect(data.length).put(data).flip();
        var t0 = System.nanoTime();
        try (var humanoid = HumanoidImport.load(model.getFileName().toString(), buffer, name -> {
            var file = model.resolveSibling(name);
            return Files.isRegularFile(file) ? ByteBuffer.wrap(Files.readAllBytes(file)) : null;
        })) {
            System.out.printf(Locale.ROOT, "import %.1f s%n", (System.nanoTime() - t0) / 1e9);
            var atlas = humanoid.atlas();
            // "face": only regions.json, the atlas size (header-only atlas.rgba) and thumb/ (face layer checks)
            var faceOnly = args.length > 2 && args[2].equals("face");
            if (faceOnly) {
                writeRgba(out.resolve("atlas.rgba"), atlas.width, atlas.height, null);
            } else {
                writeRgba(out.resolve("atlas.rgba"), atlas.width, atlas.height, (x, y) -> atlas.texel(x, y));
            }
            System.out.println("atlas " + atlas.width + " " + atlas.height);

            // regions
            var regionsField = TextureAtlas.class.getDeclaredField("materialRegions");
            regionsField.setAccessible(true);
            var tilingsField = TextureAtlas.class.getDeclaredField("tilings");
            tilingsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            var regions = (Map<Integer, TextureAtlas.Region>)regionsField.get(atlas);
            @SuppressWarnings("unchecked")
            var tilings = (Map<Integer, TextureAtlas.Tiling>)tilingsField.get(atlas);
            var materialsField = HumanoidImport.class.getDeclaredField("materials");
            materialsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            var materials = (List<HumanoidSource.Material>)materialsField.get(humanoid);
            var imageField = HumanoidImport.class.getDeclaredField("materialImage");
            imageField.setAccessible(true);
            var materialImage = (int[])imageField.get(humanoid);
            var json = new StringBuilder("[");
            for (var i = 0; i < materials.size(); i++) {
                var m = materials.get(i);
                var r = regions.get(i);
                var t = tilings.get(i);
                json.append(i == 0 ? "" : ",").append(String.format(Locale.ROOT,
                    "%n{\"index\":%d,\"name\":\"%s\",\"image\":%d,\"alpha\":%d,\"cutoff\":%.4f,\"factor\":[%.4f,%.4f,"
                        + "%.4f,%.4f],\"texture\":%s,\"region\":%s,\"tiling\":%s}",
                    i, m.name().replace("\"", "'"), i < materialImage.length ? materialImage[i] : -1, m.alphaMode(),
                    m.cutoff(), m.r(), m.g(), m.b(), m.a(),
                    m.texture() == null ? "null" : "[" + m.texture().width() + "," + m.texture().height() + "]",
                    r == null ? "null" : "[" + r.x() + "," + r.y() + "," + r.width() + "," + r.height() + "]",
                    t == null ? "null" : "[" + t.u0() + "," + t.v0() + "," + t.across() + "," + t.down() + "]"));
            }
            Files.writeString(out.resolve("regions.json"), json.append("\n]\n"));
            if (faceOnly) {
                writeThumb(humanoid, out.resolve("thumb"));
                return;
            }

            // the converter's BC7 copy of the atlas (RawModelAssembler.addBc7Copy), every level decoded
            var t1 = System.nanoTime();
            var bc7 = atlas.encodeBc7();
            System.out.printf(Locale.ROOT, "atlas bc7 %s in %.1f s%n", bc7 == null ? "NONE (stays uncompressed)"
                : "levels " + (bc7.nio().get(5) & 0xFF), (System.nanoTime() - t1) / 1e9);
            if (bc7 != null) {
                dumpBc7(bc7, out, "atlas_bc7");
            }

            // class map and its BC7 copy
            var spec = humanoid.specularTexels();
            writeRgba(out.resolve("spec.rgba"), spec.width(), spec.height(), (x, y) -> spec.rgba()[y * spec.width() + x]);
            var specBc7 = SpecularAtlas.encodeBc7(spec);
            System.out.println("spec " + spec.width() + " " + spec.height() + " bc7 "
                + (specBc7 == null ? "NONE" : "yes"));
            if (specBc7 != null) {
                dumpBc7(specBc7, out, "spec_bc7");
            }

            // thumb.py inputs (LocoDump)
            writeThumb(humanoid, out.resolve("thumb"));

            var npr = humanoid.nprPackage();
            if (npr == null) {
                System.out.println("nprPackage: null");
            } else {
                Files.write(out.resolve("npr.zip"), npr);
                System.out.println("npr.zip " + npr.length);
                var resolution = args.length > 2 ? Integer.parseInt(args[2]) : 2048;
                var budget = args.length > 3 ? Float.parseFloat(args[3]) : 48f;
                com.ysmnpr.endfield.NprMapsDump.run(npr, out.resolve("maps"), resolution, budget);
            }
        }
    }

    @FunctionalInterface
    interface Texel {
        int at(int x, int y);
    }

    /** The image as int32 LE width, height, then RGBA bytes; texel null writes the header only. */
    static void writeRgba(Path file, int w, int h, Texel texel) throws java.io.IOException {
        var bytes = ByteBuffer.allocate(8 + (texel == null ? 0 : 4 * w * h)).order(ByteOrder.LITTLE_ENDIAN).putInt(w)
            .putInt(h);
        for (var y = 0; texel != null && y < h; y++) {
            for (var x = 0; x < w; x++) {
                bytes.putInt(texel.at(x, y));
            }
        }
        Files.write(file, bytes.array());
    }

    /** Decodes every level of a Bc7TextureChunk payload (16-byte header, then the chain) into prefix_L<n>.rgba. */
    static void dumpBc7(com.elfmcys.ysm.buffer.SharedNativeBuffer payload, Path out, String prefix)
        throws java.io.IOException {
        var header = payload.nio().order(ByteOrder.LITTLE_ENDIAN);
        var levels = header.get(5) & 0xFF;
        var width = header.getInt(8);
        var height = header.getInt(12);
        var at = 16L;
        for (var level = 0; level <= levels; level++) {
            var w = Math.max(1, width >> level);
            var h = Math.max(1, height >> level);
            var bytes = Bc7.chainBytes(w, h, 0);
            try (var decoded = NativeBuffer.allocate(w * h * 4)) {
                Bc7.decode(payload.slice((int)at, (int)bytes), w, h, decoded);
                var nio = decoded.nio().order(ByteOrder.LITTLE_ENDIAN);
                writeRgba(out.resolve(prefix + "_L" + level + ".rgba"), w, h, (x, y) -> nio.getInt((y * w + x) * 4));
            }
            at += bytes;
        }
    }

    private static void writeThumb(HumanoidImport humanoid, Path out) throws Exception {
        Files.writeString(out.resolve("main.json"), humanoid.animation());
        var geo = humanoid.main().model;
        var mesh = SkinnedMeshProto.parseFrom(bytes(geo.mesh()));
        var json = new StringBuilder("{\"bones\":[");
        for (var i = 0; i < geo.bones().size(); i++) {
            var bone = geo.bones().get(i);
            var p = bone.pivot();
            var r = bone.rotate();
            json.append(i == 0 ? "" : ",").append(String.format(Locale.ROOT,
                "{\"name\":\"%s\",\"parent\":%s,\"pivot\":[%.7g,%.7g,%.7g],\"rotate\":[%.7g,%.7g,%.7g]}",
                bone.name(), bone.parentNullOrEmpty() ? "null" : "\"" + bone.parentUnsafe() + "\"",
                p.getFloat(0), p.getFloat(1), p.getFloat(2), r.getFloat(0), r.getFloat(1), r.getFloat(2)));
        }
        json.append(String.format(Locale.ROOT, "],\"blocks_per_pixel\":%.7g,\"counts\":{\"positions\":%d,"
                + "\"normals\":%d,\"weights\":%d,\"joints\":%d,\"triangles\":%d}}", humanoid.legs().blocksPerPixel(),
            mesh.positions().size(), mesh.normals().size(), mesh.weights().size(), mesh.joints().size(),
            mesh.triangles().size()));
        Files.writeString(out.resolve("model.json"), json);
        var bin = ByteBuffer.allocate(4 * (mesh.positions().size() + mesh.normals().size() + mesh.weights().size()
            + mesh.joints().size() + mesh.triangles().size())).order(ByteOrder.LITTLE_ENDIAN);
        for (var list : new it.unimi.dsi.fastutil.floats.FloatList[] {mesh.positions(), mesh.normals(),
            mesh.weights()}) {
            for (var i = 0; i < list.size(); i++) {
                bin.putFloat(list.getFloat(i));
            }
        }
        for (var list : new it.unimi.dsi.fastutil.ints.IntList[] {mesh.joints(), mesh.triangles()}) {
            for (var i = 0; i < list.size(); i++) {
                bin.putInt(list.getInt(i));
            }
        }
        Files.write(out.resolve("mesh.bin"), bin.array());
        var uvs = ByteBuffer.allocate(4 * mesh.uvs().size()).order(ByteOrder.LITTLE_ENDIAN);
        for (var i = 0; i < mesh.uvs().size(); i++) {
            uvs.putFloat(mesh.uvs().getFloat(i));
        }
        Files.write(out.resolve("uv.bin"), uvs.array());
        var atlas = humanoid.atlas();
        var step = Math.max(1, Math.max(atlas.width, atlas.height) / 1024);
        writeRgba(out.resolve("atlas.rgba"), atlas.width / step, atlas.height / step,
            (x, y) -> atlas.texel(x * step, y * step));
    }

    private static byte[] bytes(ByteBuffer buffer) {
        var copy = buffer.duplicate();
        var result = new byte[copy.remaining()];
        copy.get(result);
        return result;
    }
}
