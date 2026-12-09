package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * GunPose harness (private, outside the repo): {@code GunRuleProbe <model file> <out dir>} writes what
 * ImportMotionDefaults.rules makes of one humanoid model file: rules.json (the rule clips after the repairs),
 * rules_v20.json (MotionRules.clips alone), repaired.json (clip name to the canonical hashes of the forms the shipped
 * overlays carry of it), current.json (the generated set) and skeleton.json.
 */
public final class GunRuleProbe {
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
            try {
                return Files.exists(file) ? ByteBuffer.wrap(Files.readAllBytes(file)) : null;
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        })) {
            Files.writeString(out.resolve("current.json"), humanoid.animation());
            var skeleton = new JsonObject();
            for (var bone : humanoid.skeleton().values()) {
                var row = new JsonArray();
                row.add(bone.parent());
                for (var v : new org.joml.Vector3f[] {bone.pivot(), bone.rest()}) {
                    row.add((double)v.x);
                    row.add((double)v.y);
                    row.add((double)v.z);
                }
                skeleton.add(bone.name(), row);
            }
            Files.writeString(out.resolve("skeleton.json"), skeleton.toString());
            var made = ImportMotionDefaults.rules(humanoid, model.toString());
            var current = JsonParser.parseString(humanoid.animation()).getAsJsonObject().getAsJsonObject("animations");
            var classic = humanoid.classicAnimation() == null ? null
                : JsonParser.parseString(humanoid.classicAnimation()).getAsJsonObject().getAsJsonObject("animations");
            var v20 = MotionRules.clips(current, classic, humanoid.skeleton(),
                model.getFileName().toString().replaceFirst("\\.[^.]*$", ""));
            write(out.resolve("rules.json"), made.clips());
            write(out.resolve("rules_v20.json"), v20);
            var repaired = new JsonObject();
            made.repaired().forEach((name, forms) -> {
                var array = new JsonArray();
                forms.forEach(array::add);
                repaired.add(name, array);
            });
            Files.writeString(out.resolve("repaired.json"), repaired.toString());
            System.out.println("[gunpose] repaired " + made.repaired().keySet());
        }
    }

    private static void write(Path path, JsonObject clips) throws Exception {
        var file = new JsonObject();
        file.addProperty("format_version", "1.8.0");
        file.addProperty(AnimationOverlay.MODE_KEY, AnimationOverlay.MERGE);
        file.add("animations", clips);
        Files.writeString(path, file.toString());
    }
}
