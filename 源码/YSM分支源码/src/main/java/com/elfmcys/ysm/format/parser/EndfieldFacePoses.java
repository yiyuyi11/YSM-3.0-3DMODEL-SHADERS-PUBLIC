package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

/**
 * Arknights: Endfield's own facial expressions for its 24 characters' models: the game's skeletal face morph controllers
 * (data_facemorph_avatar_&lt;character&gt;, per controller and face joint the local position, Euler and scale change
 * per unit of weight), converted offline per character to YSM channels on that character's shipped model: model-space
 * pixel offsets (position keys, x stored negated), rotation keys (degrees) and per-axis scale changes, with the
 * controllers merged per side under "&lt;group&gt;.&lt;expression&gt;" (eye.happy_s = eye_happy_s_L_ctrl +
 * eye_happy_s_R_ctrl). A joint a controller parks metres away (the closed mouth's line, moved off when the mouth opens)
 * is listed as hidden by it instead.
 *
 * <p>
 * Resource {@value #ROOT} (added to the jar at build time):
 * index.json (per character the pivots of a few face joints) and &lt;character&gt;.json. A skeleton takes the
 * character whose pivots it has within {@value #MATCH} px; without the resource or a match, none.
 */
final class EndfieldFacePoses {
    private static final String ROOT = "/ysm/endfield_face/";
    private static final double MATCH = 0.01;

    /**
     * A character's controllers: per key ("eye.favour_a") and YSM bone the 9 changes per unit weight (position key x y
     * z, rotation key x y z, scale x y z), the bones it hides, and per iris the centre of its eyeball (the game's
     * eye{Lf,Rt}Joint, which most shipped models dropped).
     */
    record Poses(String character, Map<String, Map<String, float[]>> controls, Map<String, List<String>> hidden,
        Map<String, Vector3f> eyes) {
    }

    /** The index, read once (null without the resource). */
    private static final class Index {
        @Nullable
        static final JsonObject INDEX = read("index.json");
    }

    /** The poses of the character whose face joints the skeleton has where the character's model has them. */
    @Nullable
    static Poses find(Map<String, TaczRetarget.Bone> skeleton) {
        var index = Index.INDEX;
        if (index == null) {
            return null;
        }
        for (var entry : index.entrySet()) {
            var pivots = entry.getValue().getAsJsonObject();
            var matches = pivots.size() > 0;
            for (var joint : pivots.entrySet()) {
                var bone = skeleton.get(joint.getKey());
                var at = joint.getValue().getAsJsonArray();
                matches &= bone != null && Math.abs(bone.pivot().x - at.get(0).getAsDouble()) <= MATCH
                    && Math.abs(bone.pivot().y - at.get(1).getAsDouble()) <= MATCH
                    && Math.abs(bone.pivot().z - at.get(2).getAsDouble()) <= MATCH;
            }
            if (matches) {
                var data = read(entry.getKey() + ".json");
                return data == null ? null : poses(entry.getKey(), data);
            }
        }
        return null;
    }

    private static Poses poses(String character, JsonObject data) {
        var controls = new LinkedHashMap<String, Map<String, float[]>>();
        for (var control : data.getAsJsonObject("controls").entrySet()) {
            var bones = new LinkedHashMap<String, float[]>();
            for (var bone : control.getValue().getAsJsonObject().entrySet()) {
                var values = bone.getValue().getAsJsonArray();
                var changes = new float[9];
                for (var i = 0; i < 9; i++) {
                    changes[i] = values.get(i).getAsFloat();
                }
                bones.put(bone.getKey(), changes);
            }
            controls.put(control.getKey(), bones);
        }
        var hidden = new LinkedHashMap<String, List<String>>();
        if (data.has("hide")) {
            for (var control : data.getAsJsonObject("hide").entrySet()) {
                var bones = new ArrayList<String>();
                control.getValue().getAsJsonArray().forEach(bone -> bones.add(bone.getAsString()));
                hidden.put(control.getKey(), bones);
            }
        }
        var eyes = new LinkedHashMap<String, Vector3f>();
        if (data.has("eyes")) {
            for (var iris : data.getAsJsonObject("eyes").entrySet()) {
                var at = iris.getValue().getAsJsonArray();
                eyes.put(iris.getKey(), new Vector3f(at.get(0).getAsFloat(), at.get(1).getAsFloat(),
                    at.get(2).getAsFloat()));
            }
        }
        return new Poses(character, controls, hidden, eyes);
    }

    @Nullable
    private static JsonObject read(String name) {
        try (InputStream stream = EndfieldFacePoses.class.getResourceAsStream(ROOT + name)) {
            return stream == null ? null
                : JsonParser.parseString(new String(stream.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
