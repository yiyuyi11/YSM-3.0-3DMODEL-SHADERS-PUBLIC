package com.elfmcys.ysm.client.compat.tacz.fp;

import com.elfmcys.ysm.client.compat.tacz.TACZCompat;
import com.elfmcys.ysm.client.compat.tacz.TaczGrips;
import com.google.gson.JsonParser;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.joml.Vector3f;

/**
 * Offline checks of the first-person TACZ profiles (TaczFpProfile, TaczFpPose, TaczFpRuntime, TaczGrips), no game and
 * no TACZ on the classpath: loading and validation, grip fallback (model, {@code *}, built-in table), the bone
 * rotations the arm receives for a synthetic TACZ state (idle, clip blend in/out, transition fade, clip-length
 * mismatch, model fallback to {@code *}) and the TACZ-absent guards.
 *
 * <p>Usage: {@code TaczFpCheck} (all checks), {@code TaczFpCheck inert} (only the TACZ-absent runtime entry points, for
 * a run with {@code -Xlog:class+load} that shows no TACZ or reader class loads), {@code TaczFpCheck off} (with
 * {@code -Dysm.taczFp=false}); {@code TaczFpCheck dump <profile.json> <model> <clip> <t>} prints the rotations
 * written for the arm bones named in the profile (radians, from rest 0) for comparison with fpbench. Exits 1 on any
 * failure.
 */
public final class TaczFpCheck {
    private static int failures;
    private static int checks;

    private static final String M4A1 = """
        {"format": 1, "gun": "tacz:m4a1", "clipLengths": {"reload_tactical": 2.367, "idle": 7.267},
         "models": {
          "aglina": {"grip": {"left": [1, 2, 3, 10, 20, 30]},
                     "idle": {"bones": {"LeftIndex1": [10, 20, 30]}},
                     "clips": {"reload_tactical": {"bones": {"LeftIndex1": {"rotation": {
                         "0": [0, 0, 0], "1.0": [40, 0, -20], "2.0": [40, 0, -20]}}}}}},
          "*": {"grip": {"left": [5, 18.282, 1.155, 80.64, -63.68, -49.49], "right": [-7.092, 13.806, -1.283, 38.73, 0, 9]},
                "idle": {"bones": {"LeftIndex1": [5, 0, 0], "RightThumb1": [0, 15, 0]}},
                "clips": {"reload_tactical": {"bones": {"RightThumb1": {"rotation": {"0.5": [0, 30, 0], "1.5": [0, 60, 0]}}}}}}
         }}""";
    /** No gun field (taken from the path), no grip, a bad idle bone and a clip authored against another length. */
    private static final String AK47 = """
        {"format": 1, "clipLengths": {"reload_tactical": 9.9},
         "models": {"*": {"idle": {"bones": {"LeftHand": [1, 2], "LeftIndex2": [0, 0, 7]}},
                          "clips": {"reload_tactical": {"bones": {"LeftIndex2": {"rotation": [0, 0, 50]}}}}}}}""";

    private static final String[] BONES = {"LeftArm", "LeftHand", "LeftIndex1", "LeftIndex2", "RightArm",
        "RightThumb1"};
    private static final int STRIDE = TaczFpPose.STRIDE;
    /** The animated offset YSM's own layer put on every bone before the profile (radians). */
    private static final float ANIMATED = 0.5f;

    public static void main(String[] args) throws Exception {
        var mode = args.length == 0 ? "all" : args[0];
        switch (mode) {
            case "inert" -> inert();
            case "off" -> off();
            case "tacz" -> check("TACZ reader resolves against the TACZ jar on the classpath",
                TaczFpTacz.create(TaczFpCheck.class.getClassLoader(), System.out::println) != null);
            case "dump" -> dump(Path.of(args[1]), args[2], args[3], Float.parseFloat(args[4]));
            default -> {
                inert();
                all();
            }
        }
        System.out.printf("TaczFpCheck %s: %d checks, %d failures%n", mode, checks, failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    /** TACZ absent: the runtime entry points return at once without loading profiles, TACZ or the reader. */
    private static void inert() {
        check("TACZ is not on the classpath", !onClasspath("com.tacz.guns.api.TimelessAPI"));
        check("TACZCompat reports TACZ absent", !TACZCompat.isInstalled());
        check("no arm pose without TACZ", TaczFpRuntime.armPose(null) == null);
        check("no profiles loaded without TACZ", TaczFpRuntime.profiles().isEmpty());
    }

    private static void off() {
        check("-Dysm.taczFp=false switches the profiles off", !TaczFpRuntime.ENABLED);
        check("no arm pose when off", TaczFpRuntime.armPose(null) == null);
    }

    private static void all() throws Exception {
        var dir = Files.createTempDirectory("ysm_tacz_fp");
        try {
            Files.createDirectories(dir.resolve("tacz"));
            Files.writeString(dir.resolve("tacz/m4a1.json"), M4A1);
            Files.writeString(dir.resolve("tacz/ak47.json"), AK47);
            Files.writeString(dir.resolve("tacz/bad_format.json"), "{\"format\": 2, \"gun\": \"tacz:x\"}");
            Files.writeString(dir.resolve("tacz/broken.json"), "{\"format\": 1,");
            Files.writeString(dir.resolve("tacz/m4a1_copy.json"), M4A1);
            var log = new ArrayList<String>();
            var profiles = TaczFpProfile.loadAll(dir, log);
            log.forEach(line -> System.out.println("  log: " + line));
            check("two guns loaded", profiles.keySet().equals(java.util.Set.of("tacz:m4a1", "tacz:ak47")));
            check("one line per gun with its model count", has(log, "tacz:m4a1: 1 model + *, clips [reload_tactical]")
                && has(log, "tacz:ak47: 0 models + *, clips [reload_tactical]"));
            check("format 2 rejected", has(log, "bad_format.json: format must be 1") && has(log, "bad_format.json: "
                + "skipped"));
            check("broken JSON rejected", has(log, "broken.json: unreadable") && has(log, "broken.json: skipped"));
            check("duplicate gun rejected", has(log, "m4a1_copy.json: skipped, tacz:m4a1 is already defined"));
            check("malformed bone reported and dropped", has(log, "models.*.idle.bones.LeftHand: expected [rx, ry, rz]")
                && profiles.get("tacz:ak47").resolve(null).idle().length == 1);
            check("signature changes with the files", signatureChanges(dir));
            grips(profiles);
            poses(profiles);
            convention();
        } finally {
            try (var walk = Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static boolean signatureChanges(Path dir) throws Exception {
        var before = TaczFpRuntime.signature(dir);
        Files.writeString(dir.resolve("tacz/new.json"), "{}");
        var after = TaczFpRuntime.signature(dir);
        Files.delete(dir.resolve("tacz/new.json"));
        return before != after && TaczFpRuntime.signature(dir) == before;
    }

    private static void grips(Map<String, TaczFpProfile> profiles) {
        var m4a1 = profiles.get("tacz:m4a1");
        var builtin = TaczGrips.builtin("tacz:m4a1");
        var own = TaczFpRuntime.grip(m4a1, "aglina", builtin);
        check("model grip first", own != null && own.left().equals(new TaczGrips.Hand(1, 2, 3, 10, 20, 30))
            && own.right() == null);
        check("model matched by folder/file path", TaczFpRuntime.grip(m4a1, "aglina/aglina.vrm", builtin) == own
            && TaczFpRuntime.grip(m4a1, "aglina.vrm", builtin) == own);
        var any = TaczFpRuntime.grip(m4a1, "vivian", builtin);
        check("other models take the * grip (= the old built-in m4a1 entry)", any != null && any != builtin
            && any.equals(builtin));
        check("gun without a profile keeps the built-in table", TaczFpRuntime.grip(null, "aglina", builtin) == builtin
            && TaczFpRuntime.grip(null, "aglina", null) == null);
        check("profile without a grip keeps the built-in table",
            TaczFpRuntime.grip(profiles.get("tacz:ak47"), "aglina", TaczGrips.builtin("tacz:ak47")) == null);
        check("missing hand: wrist 0, still fitted", TaczGrips.value(own, "right_x") == 0f
            && TaczGrips.value(own, "left_y") == 20f && TaczGrips.value(own, "fitted") == 1f);
        var stack = new com.mojang.blaze3d.vertex.PoseStack();
        TaczGrips.place(stack, own.right(), false, new Vector3f(-5, 20, 0), new Vector3f(-5, 18, 1));
        check("missing hand: no placement", stack.m_85850_().m_252922_().equals(new org.joml.Matrix4f()));
        TaczGrips.place(stack, own.left(), true, new Vector3f(5, 20, 0), new Vector3f(5, 18, 1));
        check("present hand: placed", !stack.m_85850_().m_252922_().equals(new org.joml.Matrix4f()));
    }

    private static void poses(Map<String, TaczFpProfile> profiles) {
        var m4a1 = profiles.get("tacz:m4a1");
        var lengthLog = new ArrayList<String>();
        var lengths = new TaczFpPose.LengthCheck(lengthLog::add);
        var length = 2.3666667f; // TACZ's getMaxEndTimeS for the 2.367 s clip

        // aglina, no clip: its own idle replaces LeftIndex1; RightThumb1 (only in * idle) keeps YSM's value.
        var a = pose(m4a1, "aglina", lengths);
        expect("aglina idle LeftIndex1", a, "LeftIndex1", key(10, 20, 30));
        expect("aglina idle leaves other bones animated", a, "RightThumb1", null);
        expect("aglina idle leaves the hand animated", a, "LeftHand", null);

        // reload_tactical blends in over 0.1 s: half way at 0.05 s, from idle toward the clip key (2, 0, -1).
        a = pose(m4a1, "aglina", lengths, "reload_tactical", 0.05f, length, 1f);
        expect("blend in at 0.05 s", a, "LeftIndex1", mix(key(10, 20, 30), key(2, 0, -1), 0.5f));
        a = pose(m4a1, "aglina", lengths, "reload_tactical", 1.0f, length, 1f);
        expect("full clip at 1.0 s", a, "LeftIndex1", key(40, 0, -20));
        a = pose(m4a1, "aglina", lengths, "reload_tactical", 0.5f, length, 1f);
        expect("linear keys at 0.5 s", a, "LeftIndex1", key(20, 0, -10));
        a = pose(m4a1, "aglina", lengths, "reload_tactical", length - 0.025f, length, 1f);
        expect("blend out 0.025 s before the end", a, "LeftIndex1", mix(key(10, 20, 30), key(40, 0, -20), 0.25f));
        a = pose(m4a1, "aglina", lengths, "reload_tactical", length + 0.01f, length, 1f);
        expect("back to idle after the clip", a, "LeftIndex1", key(10, 20, 30));
        a = pose(m4a1, "aglina", lengths, "reload_tactical", 1.0f, length, 0.25f);
        expect("TACZ transition fade scales the clip", a, "LeftIndex1", mix(key(10, 20, 30), key(40, 0, -20), 0.25f));
        a = pose(m4a1, "aglina", lengths, "inspect", 1.0f, 3f, 1f);
        expect("a clip the profile lacks: idle", a, "LeftIndex1", key(10, 20, 30));

        // Other models: the * entry (idle for both bones, its own clip on RightThumb1).
        a = pose(m4a1, "vivian", lengths);
        expect("* idle LeftIndex1", a, "LeftIndex1", key(5, 0, 0));
        expect("* idle RightThumb1", a, "RightThumb1", key(0, 15, 0));
        a = pose(m4a1, "vivian", lengths, "reload_tactical", 1.0f, length, 1f);
        expect("* clip RightThumb1 at 1.0 s", a, "RightThumb1", key(0, 45, 0));
        expect("* clip leaves unlisted bones at idle", a, "LeftIndex1", key(5, 0, 0));

        // A clip whose TACZ length differs from clipLengths is disabled, logged once.
        a = pose(m4a1, "aglina", lengths, "reload_tactical", 1.0f, 3.1f, 1f);
        pose(m4a1, "aglina", lengths, "reload_tactical", 1.2f, 3.1f, 1f);
        expect("length mismatch disables the clip", a, "LeftIndex1", key(10, 20, 30));
        lengthLog.forEach(line -> System.out.println("  log: " + line));
        check("length mismatch logged once", lengthLog.size() == 1 && lengthLog.get(0).contains("reload_tactical"));
        var ak47 = profiles.get("tacz:ak47");
        a = pose(ak47, "aglina", lengths, "reload_tactical", 1.0f, 3.1f, 1f);
        expect("ak47 authored 9.9 s, TACZ 3.1 s: idle only", a, "LeftIndex2", key(0, 0, 7));

        // Several playing clips: the profile's clip wins over clips it lacks.
        var active = new TaczFpPose.ActiveClips();
        active.add("static_idle", 3f, 7f, 1f);
        active.add("reload_tactical", 1f, length, 1f);
        a = attributes(m4a1, "aglina", lengths, active);
        expect("profile clip picked among playing clips", a, "LeftIndex1", key(40, 0, -20));
    }

    /** rest + (-rx, -ry, rz) in radians is the native bone rotation the importer's keyframes give (fpbench world()). */
    private static void convention() {
        var rest = new float[] {0.3f, -0.2f, 0.1f};
        var expected = new float[] {rest[0] - (float)Math.toRadians(12), rest[1] + (float)Math.toRadians(7),
            rest[2] + (float)Math.toRadians(33)};
        var json = "{\"format\": 1, \"gun\": \"tacz:t\", \"models\": {\"*\": {\"idle\": {\"bones\": "
            + "{\"B\": [12, -7, 33]}}}}}";
        var profile = TaczFpProfile.parse(JsonParser.parseString(json), "t.json", Path.of("t.json"), new ArrayList<>());
        var index = new Object2IntOpenHashMap<String>();
        index.defaultReturnValue(-1);
        index.put("B", 0);
        var restAttributes = new float[STRIDE];
        System.arraycopy(rest, 0, restAttributes, 0, 3);
        var out = new float[STRIDE];
        var frame = new TaczFpPose.Frame();
        TaczFpRuntime.select(profile, null, new TaczFpPose.ActiveClips(), new TaczFpPose.LengthCheck(s -> { }), frame);
        frame.apply(index, restAttributes, out);
        check("rotation convention rest + (-x, -y, z) degrees->radians", near(out, 0, expected, 1e-6f));
    }

    // ---------------------------------------------------------------------------------------------- helpers

    private static float[] pose(TaczFpProfile profile, String model, TaczFpPose.LengthCheck lengths) {
        return attributes(profile, model, lengths, new TaczFpPose.ActiveClips());
    }

    private static float[] pose(TaczFpProfile profile, String model, TaczFpPose.LengthCheck lengths, String clip,
        float t, float length, float fade) {
        var active = new TaczFpPose.ActiveClips();
        active.add(clip, t, length, fade);
        return attributes(profile, model, lengths, active);
    }

    /** The attributes the arm receives: rest i*0.1 per axis, YSM's layer +ANIMATED, then the profile. */
    private static float[] attributes(TaczFpProfile profile, String model, TaczFpPose.LengthCheck lengths,
        TaczFpPose.ActiveClips active) {
        var index = new Object2IntOpenHashMap<String>();
        index.defaultReturnValue(-1);
        var rest = new float[BONES.length * STRIDE];
        var animated = new float[BONES.length * STRIDE];
        for (var i = 0; i < BONES.length; i++) {
            index.put(BONES[i], i);
            for (var c = 0; c < 3; c++) {
                rest[i * STRIDE + c] = 0.1f * i + 0.01f * c;
                animated[i * STRIDE + c] = rest[i * STRIDE + c] + ANIMATED;
            }
            rest[i * STRIDE + 6] = rest[i * STRIDE + 7] = rest[i * STRIDE + 8] = 1f;
            animated[i * STRIDE + 6] = animated[i * STRIDE + 7] = animated[i * STRIDE + 8] = 1f;
        }
        var frame = new TaczFpPose.Frame();
        if (TaczFpRuntime.select(profile, model, active, lengths, frame)) {
            frame.apply(index, rest, animated);
        }
        return animated;
    }

    private static float[] key(float x, float y, float z) {
        return new float[] {x, y, z};
    }

    /** Expected rotation of a blend between two keys, as offsets from rest in radians. */
    private static float[] mix(float[] from, float[] to, float w) {
        var a = offset(from);
        var b = offset(to);
        return new float[] {-(a[0] + (b[0] - a[0]) * w), -(a[1] + (b[1] - a[1]) * w), a[2] + (b[2] - a[2]) * w,
            Float.NaN};
    }

    private static float[] offset(float[] key) {
        return new float[] {(float)Math.toRadians(-key[0]), (float)Math.toRadians(-key[1]),
            (float)Math.toRadians(key[2])};
    }

    /**
     * Checks a bone's rotation: {@code key} degrees (importer convention) over rest, a {@link #mix} result (marked by
     * a 4th NaN, already radians), or null for YSM's animated value untouched.
     */
    private static void expect(String what, float[] attributes, String bone, float[] key) {
        var i = java.util.Arrays.asList(BONES).indexOf(bone);
        var expected = new float[3];
        for (var c = 0; c < 3; c++) {
            var rest = 0.1f * i + 0.01f * c;
            if (key == null) {
                expected[c] = rest + ANIMATED;
            } else if (key.length == 4) {
                expected[c] = rest + (c < 2 ? -key[c] : key[c]);
            } else {
                expected[c] = rest + (float)Math.toRadians(c < 2 ? -key[c] : key[c]);
            }
        }
        var ok = near(attributes, i * STRIDE, expected, 1e-5f);
        if (!ok) {
            System.out.printf("  %s: got %.5f %.5f %.5f, expected %.5f %.5f %.5f%n", what, attributes[i * STRIDE],
                attributes[i * STRIDE + 1], attributes[i * STRIDE + 2], expected[0], expected[1], expected[2]);
        }
        check(what, ok);
    }

    private static boolean near(float[] values, int offset, float[] expected, float tolerance) {
        for (var c = 0; c < 3; c++) {
            if (!(Math.abs(values[offset + c] - expected[c]) <= tolerance)) {
                return false;
            }
        }
        return true;
    }

    /** The rotations a profile writes for its bones (rest 0, YSM's own layer 0), one line per bone, for fpbench. */
    private static void dump(Path file, String model, String clip, float t) throws Exception {
        var problems = new ArrayList<String>();
        var profile = TaczFpProfile.parse(JsonParser.parseString(Files.readString(file)), file.toString(), file,
            problems);
        problems.forEach(p -> System.out.println("problem: " + p));
        var data = profile.resolve(model);
        var names = new java.util.TreeSet<String>();
        for (var track : data.idle()) {
            names.add(track.bone());
        }
        data.clips().values().forEach(tracks -> {
            for (var track : tracks) {
                names.add(track.bone());
            }
        });
        var index = new Object2IntOpenHashMap<String>();
        index.defaultReturnValue(-1);
        var bones = names.toArray(String[]::new);
        for (var i = 0; i < bones.length; i++) {
            index.put(bones[i], i);
        }
        var active = new TaczFpPose.ActiveClips();
        if (!clip.equals("-")) {
            var length = profile.clipLengths.getOrDefault(clip, Float.MAX_VALUE);
            active.add(clip, t, length, 1f);
        }
        var out = new float[bones.length * STRIDE];
        var frame = new TaczFpPose.Frame();
        if (TaczFpRuntime.select(profile, model, active, new TaczFpPose.LengthCheck(s -> { }), frame)) {
            frame.apply(index, new float[out.length], out);
        }
        for (var i = 0; i < bones.length; i++) {
            System.out.printf(java.util.Locale.ROOT, "%s %.7f %.7f %.7f%n", bones[i], out[i * STRIDE],
                out[i * STRIDE + 1], out[i * STRIDE + 2]);
        }
    }

    private static boolean has(List<String> log, String part) {
        return log.stream().anyMatch(line -> line.contains(part));
    }

    private static boolean onClasspath(String name) {
        try {
            Class.forName(name, false, TaczFpCheck.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    private TaczFpCheck() {
    }
}
