package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SkinnedMeshProto;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * tools/loco: runs YSM's own humanoid import on a model file and writes what the loco harness needs: the generated main
 * animation set (main.json), the main skeleton (model.json: name, parent, pivot in pixels, rest rotation in radians,
 * blocks per pixel) and the skinned mesh (mesh.bin: float32 positions, normals, weights, int32 joints, triangles).
 *
 * <p>Usage: LocoDump &lt;model file&gt; &lt;out dir&gt; (YSM_NATIVE_PATH = the Linux libysm.so).
 */
public final class LocoDump {
    public static void main(String[] args) throws Exception {
        com.elfmcys.ysm.natives.NativeRuntime.load(System.getenv("YSM_NATIVE_PATH"));
        com.elfmcys.ysm.natives.NativeRuntime.initialize(
            com.elfmcys.ysm.natives.NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.WARN));
        var model = Path.of(args[0]);
        var out = Path.of(args[1]);
        Files.createDirectories(out);
        var data = Files.readAllBytes(model);
        var buffer = ByteBuffer.allocateDirect(data.length).put(data).flip();
        try (var humanoid = HumanoidImport.load(model.getFileName().toString(), buffer, name -> {
            var file = model.resolveSibling(name);
            return Files.exists(file) ? ByteBuffer.wrap(Files.readAllBytes(file)) : null;
        })) {
            Files.writeString(out.resolve("main.json"), humanoid.animation());
            var main = humanoid.main();
            var geo = main.model;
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
            System.out.println("wrote " + out + ": " + geo.bones().size() + " bones, " + mesh.triangles().size() / 3
                + " triangles, " + humanoid.legs().blocksPerPixel() + " blocks per pixel");
        }
    }

    private static byte[] bytes(ByteBuffer buffer) {
        var copy = buffer.duplicate();
        var result = new byte[copy.remaining()];
        copy.get(result);
        return result;
    }
}
