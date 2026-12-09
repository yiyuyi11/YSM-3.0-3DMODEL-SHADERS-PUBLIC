package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.parser.pojo.animation.AnimationFile;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Default motion clips for every imported humanoid (v20's motion defaults, all made by rule since round 5): the clips
 * {@link MotionRules} makes from the model's own generated and classic clips and its skeleton (stance and transition
 * arms, the prone branch of the upper-body and item clips, builtin item clips, the backward-walk leg blend, the prone,
 * crawl and slide clips, the tool swings and item accents, the stage clips), the seated clips put on the vehicle's
 * seat ({@link MotionRulesSeat}) and the downed and revive clips ({@link MotionRulesConquest}), merged into the main
 * set. A clip the model's own main animation file changed (against the stock file the chosen profile was made from)
 * is the author's and stays; an overlay beside the model still applies after this.
 *
 * <p>
 * The resource {@value #ROOT} (added to the jar at build time) holds {@code index.json}: the
 * SHA-256 of every stock main.animation.json the 93 shipped models came with; per shipped model (profile) its rig
 * (pivot, rest rotation and parent of 16 key bones), bone count and stock file; under "superseded" per repaired clip the
 * canonical hashes of the broken forms the shipped overlays still carry ({@link #withoutSuperseded}). Beside it the
 * stock files. A model gets the profile whose rig is nearest its own.
 */
final class ImportMotionDefaults {
    private static final String ROOT = "/ysm_motion_defaults/";
    /** TACZ gun clips: their rule channels go onto the generated clip they were made from ({@link #apply}). */
    private static final String GUN_PREFIX = "tac:";

    private ImportMotionDefaults() {}

    private static JsonObject read(String name) throws IOException {
        try (var in = ImportMotionDefaults.class.getResourceAsStream(ROOT + name)) {
            if (in == null) {
                throw new IOException("Missing motion resource " + name);
            }
            return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static final class Library {
        static final JsonObject INDEX = load();

        static JsonObject load() {
            try {
                return read("index.json");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /**
     * A main-set overlay's text without its clips whose canonical hash is one the defaults supersede: v20's
     * stage:slow_back / stage:slow_back_legs with the thighs spinning a turn (the library index), and the rule clips'
     * forms from before a repair of this model's ({@link Rules#repaired}: the lying and crawling gun clips' hands), so
     * the repaired default clips show through; the text itself when it has none or is no JSON object (the overlay
     * parser reports that).
     */
    static String withoutSuperseded(String text, Map<String, ? extends java.util.Collection<String>> repaired) {
        var superseded = Library.INDEX.getAsJsonObject("superseded");
        if (superseded == null && repaired.isEmpty()) {
            return text;
        }
        JsonObject clips;
        JsonObject root;
        try {
            root = JsonParser.parseString(text).getAsJsonObject();
            clips = root.getAsJsonObject("animations");
        } catch (JsonParseException | IllegalStateException | ClassCastException e) {
            return text;
        }
        if (clips == null) {
            return text;
        }
        var dropped = new ArrayList<String>();
        if (superseded != null) {
            for (var entry : superseded.entrySet()) {
                var clip = clips.get(entry.getKey());
                if (clip != null
                    && entry.getValue().getAsJsonArray().contains(new JsonPrimitive(canonicalHash(clip)))) {
                    dropped.add(entry.getKey());
                }
            }
        }
        for (var entry : repaired.entrySet()) {
            var clip = clips.get(entry.getKey());
            if (clip != null && entry.getValue().contains(canonicalHash(clip))) {
                dropped.add(entry.getKey());
            }
        }
        if (dropped.isEmpty()) {
            return text;
        }
        dropped.forEach(clips::remove);
        System.out.println("[YSM] motion defaults: overlay clips superseded by repaired defaults " + dropped);
        return root.toString();
    }

    /** SHA-256 of the canonical JSON: keys sorted, numbers "%.6f", strings escaping only quote, backslash, controls. */
    static String canonicalHash(JsonElement value) {
        var out = new StringBuilder();
        canonical(value, out);
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(out.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void canonical(JsonElement value, StringBuilder out) {
        if (value.isJsonObject()) {
            var object = value.getAsJsonObject();
            var keys = new ArrayList<>(object.keySet());
            Collections.sort(keys);
            out.append('{');
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                string(keys.get(i), out);
                out.append(':');
                canonical(object.get(keys.get(i)), out);
            }
            out.append('}');
        } else if (value.isJsonArray()) {
            var array = value.getAsJsonArray();
            out.append('[');
            for (int i = 0; i < array.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                canonical(array.get(i), out);
            }
            out.append(']');
        } else if (value.isJsonNull()) {
            out.append("null");
        } else if (value.getAsJsonPrimitive().isBoolean()) {
            out.append(value.getAsBoolean());
        } else if (value.getAsJsonPrimitive().isNumber()) {
            out.append(String.format(Locale.ROOT, "%.6f", value.getAsDouble()));
        } else {
            string(value.getAsString(), out);
        }
    }

    private static void string(String value, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append(String.format(Locale.ROOT, "\\u%04x", (int)c));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }

    /** How far a profile's rig is from the model's skeleton (the profile with the least is the model's). */
    private static double distance(JsonObject profile, Map<String, TaczRetarget.Bone> skeleton) {
        double error = 0;
        for (var entry : profile.getAsJsonObject("rig").entrySet()) {
            var bone = skeleton.get(entry.getKey());
            var sample = entry.getValue().getAsJsonArray();
            if (bone == null) {
                error += 100;
                continue;
            }
            for (int i = 0; i < 3; i++) {
                double delta = bone.pivot().get(i) - sample.get(i).getAsDouble();
                double angle = bone.rest().get(i) - sample.get(3 + i).getAsDouble();
                error += delta * delta + 20 * (1 - Math.cos(angle));
            }
            if (!Objects.equals(bone.parent(), sample.get(6).getAsString())) {
                error += 2;
            }
        }
        return error / profile.getAsJsonObject("rig").size()
            + Math.min(0.001, Math.abs(profile.get("boneCount").getAsInt() - skeleton.size()) * 0.000001);
    }

    /**
     * The rule clips of a built humanoid import (MotionRules.clips of its own generated and classic clips and its
     * skeleton, then the gun clips' hands repaired, {@link MotionRulesGunGrip}, the relaxed gun's view pitch limited,
     * {@link MotionRulesGunPitch}, the jog's, backward jog's and sprint's hands on a loose wrist,
     * {@link MotionRulesLooseWrist}, the seats lowered onto the vehicle's with the boat and mount clips added,
     * {@link MotionRulesSeat}, and the downed and revive clips added, {@link MotionRulesConquest}) with the generated
     * clips they were made from; the slow backward walk's earlier form ({@link MotionRulesStage#earlierSlowBack})
     * counts as repaired. They need only the built import, so a conversion makes them beside its other work.
     * modelFile: the humanoid model file's path (its name picks the rules' per-model exceptions).
     */
    static Rules rules(HumanoidImport model, String modelFile) {
        var generated = JsonParser.parseString(model.animation()).getAsJsonObject().getAsJsonObject("animations");
        var classic = model.classicAnimation() == null ? null
            : JsonParser.parseString(model.classicAnimation()).getAsJsonObject().getAsJsonObject("animations");
        var name = modelFile.substring(modelFile.lastIndexOf('/') + 1);
        var clips = MotionRules.clips(generated, classic, model.skeleton(),
            name.lastIndexOf('.') > 0 ? name.substring(0, name.lastIndexOf('.')) : name);
        var repaired = new java.util.LinkedHashMap<>(MotionRulesGunGrip.repair(clips, generated, model.skeleton()));
        repaired.putAll(MotionRulesGunPitch.limit(clips, generated));
        repaired.putAll(MotionRulesLooseWrist.repair(clips, generated, model.skeleton()));
        if (clips.has("stage:slow_back")) {
            repaired.putAll(MotionRulesStage.earlierSlowBack(model.skeleton()));
        }
        var body = model.proneBody();
        repaired.putAll(MotionRulesSeat.seat(clips, body));
        MotionRulesConquest.clips(clips, model.skeleton(), body);
        return new Rules(generated, clips, repaired);
    }

    /**
     * {@link #rules}: the generated clips, the rule clips made from them, and per rule clip a repair changed the
     * canonical hashes of its earlier forms (those the shipped overlays carry; {@link #withoutSuperseded}).
     */
    record Rules(JsonObject generated, JsonObject clips, Map<String, java.util.Set<String>> repaired) {
    }

    /**
     * The main set base (path: its file) with the model's default clips merged in, as {@link AnimationOverlay}. made:
     * the model's rule clips ({@link #rules}); diagnostics receives a clip program that degraded on a syntax failure.
     */
    static AnimationFileProto apply(AnimationFileProto base, HumanoidImport model, Rules made, RawModelSource source,
        String path, MolangFrontend frontend, java.util.function.Consumer<MolangFrontend.SourceFailure> diagnostics)
        throws IOException {
        var rig = model.skeleton();
        var index = Library.INDEX;
        JsonObject chosen = null;
        double best = Double.POSITIVE_INFINITY;
        for (var item : index.getAsJsonArray("profiles")) {
            var profile = item.getAsJsonObject();
            double score = distance(profile, rig);
            if (score < best) {
                chosen = profile;
                best = score;
            }
        }
        var custom = new HashSet<String>();
        if (!HumanoidImport.isHumanoidFile(path)) {
            var text = source.readText(path, "animation", true).orElseThrow();
            try {
                var hash = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
                if (!index.getAsJsonObject("stock").has(hash)) {
                    var shipped = JsonParser.parseString(text).getAsJsonObject().getAsJsonObject("animations");
                    if (shipped == null) {
                        shipped = new JsonObject(); // an author file without clips: none of its own to keep
                    }
                    var baseline = chosen.has("stockFile")
                        ? read(chosen.get("stockFile").getAsString()).getAsJsonObject("animations") : new JsonObject();
                    for (var clip : shipped.entrySet()) {
                        if (!clip.getValue().equals(baseline.get(clip.getKey()))) {
                            custom.add(clip.getKey());
                        }
                    }
                }
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
        }
        // The rule clips from this model's own generated and classic clips.
        var generated = made.generated();
        var rules = made.clips();
        var clips = new JsonObject();
        for (var entry : rules.entrySet()) {
            // A jump clip's mirror image goes with its source: none beside the author's own form of it.
            var mirrorOf = MotionRulesStageJump.mirrored(entry.getKey());
            if (custom.contains(entry.getKey()) || mirrorOf != null && custom.contains(mirrorOf)) {
                continue;
            }
            var clip = entry.getValue().getAsJsonObject();
            var bones = clip.getAsJsonObject("bones");
            if (bones != null) {
                bones.keySet().removeIf(b -> !rig.containsKey(b));
            }
            clips.add(entry.getKey(), clip);
        }
        // Partial author manifests can suppress the old importer's locomotion synthesis: supply its model-fitted base
        // tracks before applying any channel-only default.
        var present = new java.util.HashMap<String, com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto>();
        for (var clip : base.animations()) {
            present.put(clip.name(), clip);
        }
        var missing = new JsonObject();
        var gunBases = new JsonObject();
        for (var entry : clips.entrySet()) {
            var original = generated.get(entry.getKey());
            if (original == null || entry.getValue().getAsJsonObject().has(AnimationOverlay.MODE_KEY)) {
                continue;
            }
            if (!present.containsKey(entry.getKey())) {
                missing.add(entry.getKey(), original);
            } else if (entry.getKey().startsWith(GUN_PREFIX)) {
                gunBases.add(entry.getKey(), original);
            }
        }
        // A gun clip's rule channels (arms, chest, head) were made on the generated clip, its hands and gun locator
        // (RightHandLocator) included. Where the set still has another clip in that place (the shipped static clip
        // the tac reference step left: its hands, arm offsets and a locator turned for its own arms), the generated
        // clip goes in first, so the arm chain and the gun come from one source.
        var stale = new ArrayList<String>();
        if (gunBases.size() > 0) {
            var wrapper = new JsonObject();
            wrapper.add("animations", gunBases);
            var gunClips = AnimationBuilder.build(AnimationFile.createGson(false).fromJson(wrapper,
                AnimationFile.class), frontend, "motion-defaults-gun-base", false, diagnostics);
            for (var clip : gunClips.animations()) {
                if (!clip.equals(present.get(clip.name()))) {
                    stale.add(clip.name());
                    missing.add(clip.name(), gunBases.get(clip.name()));
                }
            }
        }
        if (!stale.isEmpty()) {
            Collections.sort(stale);
            System.out.println("[YSM] motion defaults: " + stale.size() + " gun clips on their generated clip in place "
                + "of the set's own (arms, hands and gun locator from one source): " + stale);
        }
        if (missing.size() > 0) {
            var bases = new JsonObject();
            bases.add("animations", missing);
            var file = AnimationFile.createGson(false).fromJson(bases, AnimationFile.class);
            base = AnimationOverlay.merge(base,
                AnimationBuilder.build(file, frontend, "motion-defaults-base", false, diagnostics));
        }
        var wrapper = new JsonObject();
        wrapper.addProperty(AnimationOverlay.MODE_KEY, AnimationOverlay.MERGE);
        wrapper.add("animations", clips);
        var parsed = AnimationOverlay.parse("import-motion-defaults", wrapper.toString(), frontend, false);
        var compiled = AnimationBuilder.build(parsed.file(), frontend, "import-motion-defaults", false, diagnostics);
        System.out.println("[YSM] motion defaults: " + chosen.get("id") + " / " + clips.size() + " clips ("
            + rules.size() + " by rule)");
        return AnimationOverlay.merge(base, compiled, parsed.merged());
    }
}
