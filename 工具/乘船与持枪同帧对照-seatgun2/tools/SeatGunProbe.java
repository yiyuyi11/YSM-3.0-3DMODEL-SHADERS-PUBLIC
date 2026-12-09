package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.source.CatalogLocation;
import com.elfmcys.ysm.model.storage.ManagedContainer;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SkinnedMeshProto;
import com.elfmcys.ysm.util.ProtoUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * SeatGun2 harness (private): channel-level dumps of what the real importer makes.
 * <pre>
 * import &lt;folder&gt; &lt;out&gt;   real import: final.tsv (clip, bone, channel, hash, keys, first key) of the main set,
 *                             final.json (every channel's keys of the clips in $PROBE_CLIPS), model.json + mesh.bin
 * json &lt;file&gt; &lt;out&gt; &lt;tag&gt;  one animation / overlay file compiled alone: tag.tsv, tag.json
 * rules &lt;model&gt; &lt;out&gt;     ImportMotionDefaults.rules: rules.json, repaired.json, generated.json, rules.tsv, generated.tsv
 * </pre>
 */
public final class SeatGunProbe {
    private static final List<String> CLIPS = List.of(System.getenv().getOrDefault("PROBE_CLIPS",
        "boat,ride,ride_pig,sit,stage:seat_low_loop,stage:seat_medium_loop,stage:seat_high_loop,tac:hold:rifle,"
            + "tac:aim:rifle,tac:hold:pistol,tac:aim:pistol,tac:hold:rpg,tac:aim:rpg").split(","));

    public static void main(String[] args) throws Exception {
        com.elfmcys.ysm.natives.NativeRuntime.load(System.getenv("YSM_NATIVE_PATH"));
        com.elfmcys.ysm.natives.NativeRuntime.initialize(
            com.elfmcys.ysm.natives.NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.WARN));
        var out = Path.of(args[2]);
        Files.createDirectories(out);
        switch (args[0]) {
            case "import" -> imported(Path.of(args[1]), out);
            case "json" -> {
                var text = Files.readString(Path.of(args[1]));
                var parsed = AnimationOverlay.parse(args[1], text, new MolangFrontend(), false);
                dump(out, args[3], AnimationBuilder.build(parsed.file(), new MolangFrontend(), "probe"));
            }
            case "rules" -> rules(Path.of(args[1]), out);
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    private static void imported(Path folder, Path out) throws Exception {
        try (var directory = new Directory(folder)) {
            var memory = ModelParser.parseBuiltinDefaultMemory(directory);
            System.out.println("[probe] model hash " + memory.modelHash());
            var handle = ManagedContainer.openResidentDefault(memory.bytes(), CatalogLocation.BUILTIN_DEFAULT);
            try {
                var target = handle.view().getRenderTargets().stream().filter(t -> t.id().equals("player"))
                    .findFirst().orElseThrow();
                var definition = target.readDefinition(() -> false, handle.chunks());
                var main = definition.animationFiles().get("main");
                dump(out, "final", main);
            } finally {
                handle.representation().close();
            }
        }
        var ysm = folder.resolve("ysm.json");
        var model = folder.resolve(JsonParser.parseString(Files.readString(ysm)).getAsJsonObject()
            .getAsJsonObject("files").getAsJsonObject("player").getAsJsonObject("model").get("main").getAsString());
        var data = Files.readAllBytes(model);
        var buffer = ByteBuffer.allocateDirect(data.length).put(data).flip();
        try (var humanoid = HumanoidImport.load(model.getFileName().toString(), buffer, name -> {
            var file = model.resolveSibling(name);
            try {
                return Files.exists(file) ? ByteBuffer.wrap(Files.readAllBytes(file)) : null;
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        })) {
            mesh(humanoid, out);
        }
    }

    private static void rules(Path model, Path out) throws Exception {
        var data = Files.readAllBytes(model);
        var buffer = ByteBuffer.allocateDirect(data.length).put(data).flip();
        try (var humanoid = HumanoidImport.load(model.getFileName().toString(), buffer, name -> {
            var file = model.resolveSibling(name);
            try {
                return Files.exists(file) ? ByteBuffer.wrap(Files.readAllBytes(file)) : null;
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        })) {
            var made = ImportMotionDefaults.rules(humanoid, model.toString());
            var file = new JsonObject();
            file.addProperty("format_version", "1.8.0");
            file.add("animations", made.clips());
            Files.writeString(out.resolve("rules-src.json"), file.toString());
            Files.writeString(out.resolve("generated-src.json"), humanoid.animation());
            var repaired = new JsonObject();
            made.repaired().forEach((name, forms) -> {
                var array = new JsonArray();
                forms.forEach(array::add);
                repaired.add(name, array);
            });
            Files.writeString(out.resolve("repaired.json"), repaired.toString());
            var frontend = new MolangFrontend();
            var copy = made.clips().deepCopy();
            copy.entrySet().forEach(e -> e.getValue().getAsJsonObject().remove(AnimationOverlay.MODE_KEY));
            var wrapper = new JsonObject();
            wrapper.add("animations", copy);
            dump(out, "rules", AnimationBuilder.build(AnimationOverlay.parse("rules", wrapper.toString(), frontend,
                false).file(), frontend, "rules"));
            dump(out, "generated", AnimationBuilder.build(AnimationOverlay.parse("generated", humanoid.animation(),
                frontend, false).file(), frontend, "generated"));
            mesh(humanoid, out);
        }
    }

    private static void dump(Path out, String tag, AnimationFileProto file) throws Exception {
        var tsv = new StringBuilder();
        var json = new JsonObject();
        for (var clip : file.animations()) {
            var bones = new JsonObject();
            for (var bone : clip.boneAnimations()) {
                var channels = new JsonObject();
                for (var channel : new String[] {"rotation", "position", "scale"}) {
                    var keys = switch (channel) {
                        case "rotation" -> bone.rotation();
                        case "position" -> bone.position();
                        default -> bone.scale();
                    };
                    if (keys.isEmpty()) {
                        continue;
                    }
                    var digest = MessageDigest.getInstance("SHA-256");
                    var list = new JsonArray();
                    for (var key : keys) {
                        digest.update(ProtoUtil.serializeToArray(key));
                        list.add(key(key));
                    }
                    var hash = HexFormat.of().formatHex(digest.digest()).substring(0, 16);
                    tsv.append(clip.name()).append('\t').append(bone.boneName()).append('\t').append(channel)
                        .append('\t').append(hash).append('\t').append(keys.size()).append('\t')
                        .append(list.get(0)).append('\n');
                    var entry = new JsonObject();
                    entry.addProperty("hash", hash);
                    entry.add("keys", list);
                    channels.add(channel, entry);
                }
                bones.add(bone.boneName(), channels);
            }
            if (CLIPS.contains(clip.name())) {
                var entry = new JsonObject();
                entry.addProperty("length", clip.length());
                entry.addProperty("loop", clip.loop().toString());
                entry.add("bones", bones);
                json.add(clip.name(), entry);
            }
        }
        Files.writeString(out.resolve(tag + ".tsv"), tsv);
        Files.writeString(out.resolve(tag + ".json"), json.toString());
    }

    private static JsonObject key(BoneKeyFrameProto key) throws Exception {
        var result = new JsonObject();
        result.addProperty("t", key.startTick());
        result.addProperty("e", key.easingTypeValue());
        result.add("pre", values(key.pre()));
        if (!key.post().isEmpty()) {
            result.add("post", values(key.post()));
        }
        return result;
    }

    private static JsonArray values(List<ExpressionValueProto> values) throws Exception {
        var result = new JsonArray();
        for (var value : values) {
            if (value.hasProgram()) {
                result.add("P" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(ProtoUtil.serializeToArray(value.program()))).substring(0, 8));
            } else {
                result.add(value.num());
            }
        }
        return result;
    }

    private static void mesh(HumanoidImport humanoid, Path out) throws Exception {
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
    }

    private static byte[] bytes(ByteBuffer buffer) {
        var copy = buffer.duplicate();
        var result = new byte[copy.remaining()];
        copy.get(result);
        return result;
    }
}
