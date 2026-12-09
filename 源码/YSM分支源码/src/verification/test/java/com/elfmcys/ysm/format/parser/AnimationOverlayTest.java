package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.parser.pojo.animation.AnimationFile;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class AnimationOverlayTest {
    private static final String BASE = """
        {"format_version": "1.8.0", "animations": {
          "walk": {"loop": true, "animation_length": 1.0,
            "timeline": {"0.0": "v.step = 1;"},
            "bones": {
              "LeftLeg": {"rotation": {"0.0": [10, 0, 0], "0.5": [-10, 0, 0], "1.0": [10, 0, 0]}},
              "Skirt_0": {"rotation": [5, 0, 0], "position": [0, 1, 0]}}},
          "idle": {"loop": true, "animation_length": 2.0,
            "bones": {"Head": {"rotation": [0, 5, 0]}}}}}
        """;

    private static final String CLOTH = """
        {"format_version": "1.8.0", "ysm_overlay_mode": "merge", "animations": {
          "walk": {"loop": true, "animation_length": 1.0, "bones": {
            "Skirt_0": {"rotation": {"0.0": [1, 2, 3], "1.0": [1, 2, 3]}},
            "Skirt_1": {"rotation": {"0.0": [4, 5, 6], "1.0": [4, 5, 6]}, "position": {}}}},
          "swim": {"bones": {"Skirt_0": {"rotation": [7, 0, 0]}}},
          "wave": {"ysm_overlay_mode": "replace", "loop": true, "animation_length": 0.5,
            "bones": {"RightArm": {"rotation": [0, 0, 90]}}}}}
        """;

    @Test
    void mergeClipsReplaceOnlyTheirBonesChannels() throws IOException {
        var frontend = new MolangFrontend();
        var base = build(BASE, frontend);
        var clips = AnimationOverlay.parse("animations/main.animation.json", CLOTH, frontend, false);
        assertEquals(Set.of("walk", "swim"), clips.merged());
        var overlay = compile(clips.file(), frontend, "overlay");

        var set = AnimationOverlay.merge(base, overlay, clips.merged());

        // swim: the set has no swim, so the merge clip is left out; wave (replace) is added; idle stays.
        assertEquals(List.of("idle", "walk", "wave"), names(set));
        var walk = clip(set, "walk");
        var baseWalk = clip(base, "walk");
        assertEquals(baseWalk.length(), walk.length());
        assertEquals(LoopType.LOOP, walk.loopUnsafe());
        assertEquals(baseWalk.instructionKeyframes(), walk.instructionKeyframes());
        assertEquals(List.of("LeftLeg", "Skirt_0", "Skirt_1"),
            walk.boneAnimations().stream().map(BoneAnimationProto::boneName).toList());
        assertEquals(bone(baseWalk, "LeftLeg"), bone(walk, "LeftLeg"));
        // Skirt_0: the overlay's rotation in place of the base's, the base's position kept.
        var skirt = bone(walk, "Skirt_0");
        assertEquals(bone(clip(overlay, "walk"), "Skirt_0").rotation(), skirt.rotation());
        assertEquals(bone(baseWalk, "Skirt_0").position(), skirt.position());
        assertEquals(2, bone(walk, "Skirt_1").rotation().size());
        assertTrue(bone(walk, "Skirt_1").position().isEmpty());
        assertEquals(clip(base, "idle"), clip(set, "idle"));
        assertEquals(clip(overlay, "wave"), clip(set, "wave"));

        var note = AnimationOverlay.mergeNote(clips, AnimationOverlay.seconds(base));
        assertEquals("bone channels merged into 1 clip; left out, the set has no clip of the name: swim", note);
    }

    @Test
    void replaceModeIsUnchanged() throws IOException {
        var frontend = new MolangFrontend();
        var base = build(BASE, frontend);
        var overlay = build(CLOTH.replace("\"ysm_overlay_mode\": \"merge\", ", ""), frontend);

        var set = AnimationOverlay.merge(base, overlay);

        assertEquals(List.of("idle", "swim", "walk", "wave"), names(set));
        assertEquals(clip(overlay, "walk"), clip(set, "walk"));
        assertEquals(set, AnimationOverlay.merge(base, overlay, Set.of()));
    }

    @Test
    void jsonMergeMatchesTheGame() throws IOException {
        var frontend = new MolangFrontend();
        var clips = AnimationOverlay.parse("animations/main.animation.json", CLOTH, frontend, false);
        var merged = AnimationOverlay.merge(JsonParser.parseString(BASE).getAsJsonObject(), clips);
        var animations = merged.getAsJsonObject("animations");

        assertEquals(Set.of("walk", "idle", "wave"), animations.keySet());
        var walk = animations.getAsJsonObject("walk");
        assertTrue(walk.has("timeline"));
        var skirt = walk.getAsJsonObject("bones").getAsJsonObject("Skirt_0");
        assertEquals(JsonParser.parseString("{\"0.0\": [1, 2, 3], \"1.0\": [1, 2, 3]}"), skirt.get("rotation"));
        assertEquals(JsonParser.parseString("[0, 1, 0]"), skirt.get("position"));
        var skirt1 = walk.getAsJsonObject("bones").getAsJsonObject("Skirt_1");
        assertEquals(Set.of("rotation"), skirt1.keySet());
        // The game's set from the same files equals the set the merged JSON builds.
        var game = AnimationOverlay.merge(build(BASE, frontend),
            compile(clips.file(), frontend, "overlay"), clips.merged());
        assertEquals(clip(game, "walk"), clip(build(merged.toString(), frontend), "walk"));
    }

    @Test
    void mergeClipsCarryBoneChannelsOnly() {
        var frontend = new MolangFrontend();
        for (var key : List.of("\"timeline\": {\"0.0\": \"v.a = 1;\"}",
            "\"sound_effects\": {\"0.0\": {\"effect\": \"x\"}}", "\"blend_weight\": 0.5")) {
            var text = "{\"ysm_overlay_mode\": \"merge\", \"animations\": {\"walk\": {" + key
                + ", \"bones\": {\"Skirt_0\": {\"rotation\": [1, 0, 0]}}}}}";
            var error = assertThrows(IOException.class, () -> AnimationOverlay.parse("f.json", text, frontend, false));
            assertTrue(error.getMessage().contains("merges bone channels only"), error.getMessage());
        }
        var bad = "{\"ysm_overlay_mode\": \"blend\", \"animations\": {}}";
        var error = assertThrows(IOException.class, () -> AnimationOverlay.parse("f.json", bad, frontend, false));
        assertTrue(error.getMessage().contains("must be \"replace\" or \"merge\""), error.getMessage());
    }

    @Test
    void notesAnotherLength() throws IOException {
        var frontend = new MolangFrontend();
        var clips = AnimationOverlay.parse("f.json", CLOTH.replace("\"animation_length\": 1.0, \"bones\"",
            "\"animation_length\": 1.5, \"bones\""), frontend, false);
        var note = AnimationOverlay.mergeNote(clips, Map.of("walk", 1.0f, "swim", Float.NaN));
        assertEquals("bone channels merged into 2 clips; another length than the set's clip, which keeps its own: "
            + "walk 1.50 s (set 1.00 s)", note);
    }

    private static AnimationFileProto build(String text, MolangFrontend frontend) throws IOException {
        return compile(AnimationOverlay.parse("base", text, frontend, false).file(), frontend, "base");
    }

    private static AnimationFileProto compile(AnimationFile file, MolangFrontend frontend, String sourceName) {
        return AnimationBuilder.build(file, frontend, sourceName, false,
            failure -> fail("Molang diagnostic in " + sourceName + ": " + failure));
    }

    private static List<String> names(AnimationFileProto set) {
        return set.animations().stream().map(AnimationProto::name).toList();
    }

    private static AnimationProto clip(AnimationFileProto set, String name) {
        return set.animations().stream().filter(clip -> clip.name().equals(name)).findFirst().orElseThrow();
    }

    private static BoneAnimationProto bone(AnimationProto clip, String name) {
        return clip.boneAnimations().stream().filter(bone -> bone.boneName().equals(name)).findFirst().orElseThrow();
    }
}
