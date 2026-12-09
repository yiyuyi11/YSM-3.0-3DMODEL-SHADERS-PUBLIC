package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonNull;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Third-person TACZ gun clips from reference motion: tac:aim, tac:hold, tac:aim:fire, tac:hold:fire and tac:reload for
 * rifle, pistol and rpg, plus tac:reload$&lt;gun&gt; for default-pack guns whose reload is far from their class's and
 * tac:aim:fire$&lt;gun&gt; / tac:hold:fire$&lt;gun&gt; for the default pack's rifle-class guns that only fire single
 * shots.
 *
 * <p>The motion is {@code tacz_soldier.json} (motion/soldierdata.py), motion data keyed by the author in Blender with
 * AI assistance and brought back into Unity, made for the author's own game in development (Female clips: AssaultRifle
 * and Bazooka Aim01 / Aim01_Shoot01 / Reload01, Gun Aim02 / Aim02_Shoot01 / Reload02, the two-handed pistol set).
 * Without it the importer keeps {@link TaczRetarget}'s clips.
 *
 * <p>The rifle's fire clips come from the CombatGirls 1.3.1 set (keyed the same way by the author, converted by the
 * same script with {@code --combatgirls}). Every shot restarts the fire clip, so
 * the class's clip (automatic guns and any gun outside the default pack) is one shot of R_AutoShoot, back on the aim
 * after 1/6 s, and single-shot guns get R_Shoot's full kick and recovery. Both are the shot's own motion laid onto the
 * aim frame and are keyed on every source key.
 *
 * <p>Per key (20 per second unless the clip gives its own key rate): the chest and head take the reference's turns
 * from its standing idle as UpBody's and
 * Head's world rotations; each palm goes where the reference palm is relative to its shoulder (carried by the chest),
 * scaled by the arm length ratio, through a two-bone solve with the elbow toward the reference elbow; hands take the
 * reference turns from idle. The RightHandLocator turns so the TACZ gun drawn there lies like the reference gun. The
 * left palm goes to the TACZ gun (an anchor on the class's default guns: the handguard's underside, or the grip for
 * pistols, at the model's item scale, plus the reference palm's offset from the same spot on its own gun) as far as
 * the reference left hand is on its gun, else to its body-relative place: on the handguard when aiming, off to the
 * pouch and back during reloads. Hold keeps the gun raised: it is the aim (only the look-follow differs), so the fire
 * channel's clips start and end on the hold channel's pose. Aim and hold carry today's look-follow: the default
 * clips' Molang turns (less their neutral values) of UpBody, Arm and Head go on UpperBody, Arm and MHead, so pitch moves
 * spine, both arms and the gun as before. Reloads are warped so the magazine goes in at TACZ's feed time and the clip
 * ends at the cooldown (class medians of the default pack; per-gun clips for the guns far off them).
 */
final class TacReference {
    static final String RESOURCE = "tacz_soldier.json";
    private static final String[] CLASSES = {"rifle", "pistol", "rpg"};
    /** Seconds between keys. */
    private static final float STEP = 0.05f;
    /** Pistol sprint: where the right elbow bends toward from the shoulder (down, in toward the body, a little back). */
    private static final Vector3f TUCK = new Vector3f(-0.4f, -1f, 0.15f);
    /** Pistol sprint: share of run's free right-wrist swing the gun hand pumps with, and the gun's tip (degrees). */
    private static final float PUMP = 0.3f;
    private static final float TIP = 6f;
    /** Share of the left arm's length its wrist may reach before the gun comes back toward that shoulder. */
    private static final float REACH = 0.97f;
    private static final Vector3f ZERO = new Vector3f();
    /**
     * The lower side outline of each class's default-pack guns (rifle: m4a1, ak47; pistol: glock_17, deagle; rpg: rpg7),
     * RightHandLocator pixels before the item scale (z down): magazine, grip, stock and muzzle ends, what a prone hold
     * keeps above the ground however the gun pitches.
     */
    private static final Map<String, float[][]> BOTTOM = Map.of(
        "rifle", new float[][] {{0, 6.3f, -2.5f}, {0, 2.1f, 0.9f}, {0, 0.8f, 1.3f}, {0, -5.7f, 3f}, {0, -16.7f, -2f}},
        "pistol", new float[][] {{0, 2f, 1f}, {0, 0.6f, 1.3f}, {0, -0.8f, 1.2f}, {0, -6f, -1.6f}},
        "rpg", new float[][] {{0, 25.1f, -1.2f}, {0, 4.7f, 1.5f}, {0, -1.4f, 2f}, {0, -21.6f, -3.1f}});
    /**
     * The bounding box of the same guns' drawn triangles (min x y z, max x y z; RightHandLocator pixels before the item
     * scale): a drawn gun ({@link #addDraw}) rolls and turns every way, so its eight corners keep it above the ground.
     */
    private static final Map<String, float[]> BOX = Map.of("rifle", new float[] {-1f, -16.7f, -5.3f, 1.2f, 6.3f, 3f},
        "pistol", new float[] {-0.6f, -6f, -3.3f, 0.5f, 2f, 1.3f},
        "rpg", new float[] {-1.9f, -21.6f, -7.9f, 1.9f, 25.1f, 2f});
    /** The ground under a prone body, model y (pixels). */
    private static final float GROUND = 0f;

    private TacReference() {}

    /** The eight corners of a {@link #BOX}. */
    private static float[][] corners(float[] box) {
        var corners = new float[8][];
        for (var i = 0; i < 8; i++) {
            corners[i] = new float[] {box[(i & 1) * 3], box[1 + ((i >> 1) & 1) * 3], box[2 + ((i >> 2) & 1) * 3]};
        }
        return corners;
    }

    /**
     * A reference clip: its frames and the seconds between its keys. firstShoulders: its palms stay against the
     * shoulders where its first frame has them, so the chest's turn does not carry the arms (CombatGirls' single shot).
     */
    private record Clip(boolean loop, float step, boolean firstShoulders, float[][] frames) {
        float seconds(float fps) {
            return (frames.length - 1) / fps;
        }
    }

    /** semi: guns that take the single-shot fire clip (semi_fire) as their own. */
    private record GunClass(Vector3f anchor, float insert, float feed, float cooldown, Map<String, float[]> guns,
        Map<String, Clip> clips, List<String> semi) {
    }

    private record Data(float fps, float arm, Map<String, GunClass> classes) {
    }

    @Nullable
    private static volatile Data data;
    private static volatile boolean missing;

    @Nullable
    private static Data data() throws IOException {
        var loaded = data;
        if (loaded == null && !missing) {
            synchronized (TacReference.class) {
                loaded = data;
                if (loaded == null && !missing) {
                    loaded = load();
                    if (loaded == null) {
                        missing = true;
                    }
                    data = loaded;
                }
            }
        }
        return loaded;
    }

    @Nullable
    private static Data load() throws IOException {
        var stream = TacReference.class.getResourceAsStream(RESOURCE);
        if (stream == null) {
            return null;
        }
        JsonObject root;
        try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            root = JsonParser.parseReader(reader).getAsJsonObject();
        }
        var classes = new LinkedHashMap<String, GunClass>();
        for (var name : CLASSES) {
            var object = root.getAsJsonObject("classes").getAsJsonObject(name);
            var reload = object.getAsJsonObject("reload");
            var guns = new LinkedHashMap<String, float[]>();
            for (var gun : reload.getAsJsonObject("guns").entrySet()) {
                var times = gun.getValue().getAsJsonArray();
                guns.put(gun.getKey(), new float[] {times.get(0).getAsFloat(), times.get(1).getAsFloat()});
            }
            var clips = new LinkedHashMap<String, Clip>();
            for (var clip : object.getAsJsonObject("clips").entrySet()) {
                var value = clip.getValue().getAsJsonObject();
                var frames = rows(value.getAsJsonArray("frames"));
                clips.put(clip.getKey(), new Clip(value.get("loop").getAsBoolean(),
                    value.has("key_fps") ? 1 / value.get("key_fps").getAsFloat() : STEP,
                    value.has("first_shoulders") && value.get("first_shoulders").getAsBoolean(), frames));
            }
            var semi = new ArrayList<String>();
            if (object.has("semi")) {
                object.getAsJsonArray("semi").forEach(gun -> semi.add(gun.getAsString()));
            }
            classes.put(name, new GunClass(vector(object.getAsJsonArray("anchor")), reload.get("insert").getAsFloat(),
                reload.get("feed").getAsFloat(), reload.get("cooldown").getAsFloat(), guns, clips, semi));
        }
        return new Data(root.get("fps").getAsFloat(), root.get("arm").getAsFloat(), classes);
    }

    private static Vector3f vector(JsonArray array) {
        return new Vector3f(array.get(0).getAsFloat(), array.get(1).getAsFloat(), array.get(2).getAsFloat());
    }

    private static float[][] rows(JsonArray rows) {
        var frames = new float[rows.size()][];
        for (var i = 0; i < frames.length; i++) {
            var row = rows.get(i).getAsJsonArray();
            frames[i] = new float[row.size()];
            for (var j = 0; j < frames[i].length; j++) {
                frames[i][j] = row.get(j).getAsFloat();
            }
        }
        return frames;
    }

    /**
     * A HumanMega gun clip ({@link HumanMegaArms#RESOURCE} "guns", tools/humanmega/humanmegadata.py): 30 fps frames laid
     * out as the reference's ({@link Solver#pose}) but taken in the source chest's own axes (chest: the source's turn,
     * head unused), a loop without its closing frame; strike (crawls: the phase of the left foot's reach), insert
     * (reloads: the magazine in, seconds), grab and out (draws: the hand closing on the weapon, the weapon clear of its
     * sheath, seconds) as the source has them.
     */
    private record MegaClip(boolean loop, float seconds, float strike, float insert, float grab, float out,
        float[][] frames) {
    }

    /** A class's draw time (TACZ's draw cooldown, seconds): the default pack's median and the guns far off it. */
    private record DrawTimes(float seconds, Map<String, Float> guns) {
    }

    /**
     * The HumanMega gun clips by class and kind (prone_aim, prone_fire, prone_reload, prone_crawl, stand_*, the draws);
     * arm in meters; the draw times by class.
     */
    private record Mega(float arm, Map<String, Map<String, MegaClip>> classes, Map<String, DrawTimes> draws) {
    }

    @Nullable
    private static volatile Mega mega;
    private static volatile boolean megaMissing;

    @Nullable
    private static Mega mega() throws IOException {
        var loaded = mega;
        if (loaded == null && !megaMissing) {
            synchronized (TacReference.class) {
                loaded = mega;
                if (loaded == null && !megaMissing) {
                    loaded = loadMega();
                    megaMissing = loaded == null;
                    mega = loaded;
                }
            }
        }
        return loaded;
    }

    @Nullable
    private static Mega loadMega() throws IOException {
        var stream = HumanMegaArms.class.getResourceAsStream(HumanMegaArms.RESOURCE);
        if (stream == null) {
            return null;
        }
        JsonObject root;
        try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            root = JsonParser.parseReader(reader).getAsJsonObject();
        }
        var guns = root.getAsJsonObject("guns");
        if (guns == null) {
            return null;
        }
        var classes = new LinkedHashMap<String, Map<String, MegaClip>>();
        var draws = new LinkedHashMap<String, DrawTimes>();
        for (var gunClass : guns.getAsJsonObject("classes").entrySet()) {
            var clips = new LinkedHashMap<String, MegaClip>();
            for (var clip : gunClass.getValue().getAsJsonObject().getAsJsonObject("clips").entrySet()) {
                var value = clip.getValue().getAsJsonObject();
                clips.put(clip.getKey(), new MegaClip(value.get("loop").getAsBoolean(),
                    value.get("seconds").getAsFloat(), value.has("strike") ? value.get("strike").getAsFloat() : 0f,
                    value.has("insert") ? value.get("insert").getAsFloat() : 0f,
                    value.has("grab") ? value.get("grab").getAsFloat() : 0f,
                    value.has("out") ? value.get("out").getAsFloat() : 0f, rows(value.getAsJsonArray("frames"))));
            }
            classes.put(gunClass.getKey(), clips);
            var draw = gunClass.getValue().getAsJsonObject().getAsJsonObject("draw");
            if (draw != null) {
                var perGun = new LinkedHashMap<String, Float>();
                draw.getAsJsonObject("guns").entrySet().forEach(gun -> perGun.put(gun.getKey(),
                    gun.getValue().getAsFloat()));
                draws.put(gunClass.getKey(), new DrawTimes(draw.get("seconds").getAsFloat(), perGun));
            }
        }
        return new Mega(guns.get("arm").getAsFloat(), classes, draws);
    }

    /** What the import did: the clips written, each with the clip it replaced (JsonNull when new), or why none. */
    record Outcome(JsonObject replaced, String skipped) {
    }

    /** A class's reload timing: feed and cooldown seconds, and {feed, cooldown} per default-pack gun clip. */
    record ReloadTimes(float feed, float cooldown, Map<String, float[]> guns) {
    }

    /** The reload timing of a class (rifle, pistol, rpg), or null without the motion data. */
    @Nullable
    static ReloadTimes reloadTimes(String name) throws IOException {
        var loaded = data();
        var gunClass = loaded == null ? null : loaded.classes.get(name);
        return gunClass == null ? null : new ReloadTimes(gunClass.feed, gunClass.cooldown, gunClass.guns);
    }

    /** Replaces the fitted gun clips with the motion-captured ones (clips the model ships itself stay). */
    static Outcome addTo(JsonObject animations, Set<String> authored, Map<String, TaczRetarget.Bone> skeleton,
        float itemScale) throws IOException {
        var loaded = data();
        if (loaded == null) {
            return new Outcome(new JsonObject(), "no motion data (" + RESOURCE + ") in the jar");
        }
        var target = new EndfieldLocomotion.Target(skeleton);
        var solver = new Solver(target, target.arm / loaded.arm, itemScale);
        var replaced = new JsonObject();
        for (var name : CLASSES) {
            var gunClass = loaded.classes.get(name);
            solver.anchor = gunClass.anchor;
            var clips = new LinkedHashMap<String, JsonObject>();
            for (var kind : new String[] {"aim", "hold"}) {
                var clip = gunClass.clips.get("aim");
                var json = solver.clip(clip, loaded.fps, clip.seconds(loaded.fps), null);
                look(animations, "tac:" + kind + ":" + name, json);
                clips.put("tac:" + kind + ":" + name, json);
            }
            var single = gunClass.clips.get("semi_fire");
            var singleShot = single == null ? null : solver.clip(single, loaded.fps, single.seconds(loaded.fps), null);
            for (var kind : new String[] {"aim", "hold"}) {
                var clip = gunClass.clips.get("aim_fire");
                clips.put("tac:" + kind + ":fire:" + name, solver.clip(clip, loaded.fps, clip.seconds(loaded.fps), null));
                for (var gun : singleShot == null ? List.<String>of() : gunClass.semi) {
                    clips.put("tac:" + kind + ":fire$" + gun, singleShot.deepCopy());
                }
            }
            var reload = gunClass.clips.get("reload");
            clips.put("tac:reload:" + name, solver.clip(reload, loaded.fps, gunClass.cooldown,
                new float[] {gunClass.insert, gunClass.feed, reload.seconds(loaded.fps), gunClass.cooldown}));
            for (var gun : gunClass.guns.entrySet()) {
                var times = gun.getValue();
                clips.put("tac:reload$" + gun.getKey(), solver.clip(reload, loaded.fps, times[1],
                    new float[] {gunClass.insert, times[0], reload.seconds(loaded.fps), times[1]}));
            }
            for (var clip : clips.entrySet()) {
                if (!authored.contains(clip.getKey())) {
                    var previous = animations.get(clip.getKey());
                    replaced.add(clip.getKey(), previous == null ? JsonNull.INSTANCE : previous.deepCopy());
                    animations.add(clip.getKey(), clip.getValue());
                }
            }
        }
        return new Outcome(replaced, replaced.size() == 0 ? "the model ships all of them" : "");
    }

    /**
     * tac:run:&lt;class&gt;: rifles and rpgs carry the class's WeaponHold pose (arms and gun, relative to its chest) on the
     * model's own sprint torso. Keys fall on the run clip's UpBody keys and UpBody and Head turn as in run, so the arms
     * and gun bob and counter-turn with the steps of tac:run, which has run's length and starts with it when the sprint
     * does; tac:run itself (legs and pelvis) is not touched. Pistols sprint one-handed ({@link #oneHanded}). Runs after
     * HeldItems (run's arms as they finally are); the clips it writes join outcome's.
     */
    static void addRun(JsonObject animations, Set<String> authored, Map<String, TaczRetarget.Bone> skeleton,
        float itemScale, Outcome outcome) throws IOException {
        var loaded = data();
        var run = animations.getAsJsonObject("run");
        var legs = animations.getAsJsonObject("tac:run");
        if (loaded == null || run == null || legs == null || !legs.has("animation_length")
            || !run.has("bones")) {
            return;
        }
        var seconds = legs.get("animation_length").getAsFloat();
        var target = new EndfieldLocomotion.Target(skeleton);
        // run is the sprint data's own cycle, tac:run the jog legs at sprint cadence: run's keys go onto tac:run's
        // period with the left foot striking at the same moment, starting on a run key so the loop closes on it.
        var cycle = Retime.of(run, legs, target);
        if (cycle == null) {
            return;
        }
        var up = keys(run.getAsJsonObject("bones"), "UpBody");
        var head = keys(run.getAsJsonObject("bones"), "Head");
        var solver = new Solver(target, target.arm / loaded.arm, itemScale);
        for (var name : CLASSES) {
            var clipName = "tac:run:" + name;
            if (authored.contains(clipName)) {
                continue;
            }
            JsonObject json;
            if (name.equals("pistol")) {
                json = oneHanded(run, animations.getAsJsonObject(clipName), seconds, target, cycle);
                if (json == null) {
                    continue;
                }
            } else {
                var gunClass = loaded.classes.get(name);
                solver.anchor = gunClass.anchor;
                var carry = gunClass.clips.get("carry").frames[0];
                var keys = new EndfieldLocomotion.Keys(target);
                for (var time : cycle.order()) {
                    solver.pose(solver.carried(carry, up.get(time), head.get(time)), keys, cycle.at(time), null);
                }
                json = keys.clip(seconds, true);
            }
            look(animations, clipName, json);
            var previous = animations.get(clipName);
            outcome.replaced().add(clipName, previous == null ? JsonNull.INSTANCE : previous.deepCopy());
            animations.add(clipName, json);
        }
    }

    /**
     * Prone with a gun from the HumanMega pack, for models with its arms (humanoid.json "motion_set": "humanmega"):
     * tac:climbing:&lt;class&gt; (lying still: hold and aim) from the class's prone aim (rifle: AssaultRifle, pistol:
     * Gun Aim02, rpg: Bazooka), tac:climbing:fire:&lt;class&gt; from its shot, tac:climbing:reload:&lt;class&gt; (rpgs
     * now too) and the per-gun reloads from its prone reload at the standing reload's feed and cooldown, and
     * tac:climb:&lt;class&gt; (crawling) for rifles and rpgs from the rifle and bazooka crawls, in step with the crawl's
     * legs; the pistol crawl stays. Only arms, hands and the gun's turn in the hand change ({@link Solver#megaKeys}):
     * torso, head and legs keep every key. Runs once the prone clips are complete (climbing and climb copy today's rifle
     * prone, its held branch included); the clips join the outcome with the clips they replace (as first replaced, when
     * an earlier step made them). Returns a note per clip for the log.
     */
    static List<String> addProne(JsonObject animations, Set<String> authored, Map<String, TaczRetarget.Bone> skeleton,
        float itemScale, Outcome outcome) throws IOException {
        var loaded = data();
        var source = mega();
        var notes = new ArrayList<String>();
        if (loaded == null || source == null) {
            notes.add("none (no HumanMega gun data in the jar)");
            return notes;
        }
        var target = new EndfieldLocomotion.Target(skeleton);
        var solver = new Solver(target, target.arm / source.arm, itemScale);
        for (var name : CLASSES) {
            var clips = source.classes.get(name);
            var hold = animations.getAsJsonObject("tac:climbing:" + name);
            if (clips == null || hold == null || !hold.has("bones")) {
                continue;
            }
            var gunClass = loaded.classes.get(name);
            solver.anchor = gunClass.anchor;
            solver.bottom = BOTTOM.get(name);
            var made = new LinkedHashMap<String, JsonObject>();
            var aim = clips.get("prone_aim");
            var still = "tac:climbing:" + name;
            if (!authored.contains(still)) {
                made.put(still, solver.mega(still, hold, aim, aim.seconds, Timing.STILL, notes));
            }
            var fire = animations.getAsJsonObject("tac:climbing:fire:" + name);
            var shot = clips.get("prone_fire");
            if (fire != null && fire.has("bones") && shot != null && !authored.contains("tac:climbing:fire:" + name)) {
                made.put("tac:climbing:fire:" + name,
                    solver.mega("tac:climbing:fire:" + name, fire, shot, shot.seconds, Timing.SHOT, notes));
            }
            var reload = clips.get("prone_reload");
            if (reload != null) {
                var times = new LinkedHashMap<String, float[]>();
                times.put("tac:climbing:reload:" + name, new float[] {gunClass.feed, gunClass.cooldown});
                gunClass.guns.forEach((gun, feedCooldown) -> times.put("tac:climbing:reload$" + gun, feedCooldown));
                for (var entry : times.entrySet()) {
                    if (!authored.contains(entry.getKey())) {
                        made.put(entry.getKey(), solver.megaReload(entry.getKey(), hold, false, reload,
                            entry.getValue()[0], entry.getValue()[1],
                            entry.getKey().endsWith(":" + name) ? notes : new ArrayList<>()));
                    }
                }
            }
            // Crawling: the pack's gun crawl (arms and gun) for rifles and rpgs, today's pistol crawl; the pelvis and
            // legs of the same crawl (the plain one for the pistol), in step with the arms.
            var crawlName = "tac:climb:" + name;
            var crawl = animations.getAsJsonObject(crawlName);
            var crawling = clips.get("prone_crawl");
            if (crawl != null && crawl.has("animation_length") && !authored.contains(crawlName)) {
                var json = crawling == null ? crawl.deepCopy() : solver.mega(crawlName, crawl, crawling,
                    crawl.get("animation_length").getAsFloat(), Timing.CRAWL, notes);
                var legs = HumanMegaArms.crawlLegs(json, CRAWL_LEGS.get(name), skeleton);
                if (legs != null) {
                    notes.add(crawlName + " legs <- " + CRAWL_LEGS.get(name) + legs);
                }
                if (crawling != null || legs != null) {
                    made.put(crawlName, json);
                }
            }
            for (var clip : made.entrySet()) {
                if (authored.contains(clip.getKey())) {
                    continue;
                }
                if (!outcome.replaced().has(clip.getKey())) {
                    var previous = animations.get(clip.getKey());
                    outcome.replaced().add(clip.getKey(), previous == null ? JsonNull.INSTANCE : previous.deepCopy());
                }
                animations.add(clip.getKey(), clip.getValue());
            }
        }
        return notes;
    }

    /**
     * Standing with a gun from the HumanMega pack, for models with its arms (humanoid.json "motion_set": "humanmega"):
     * arms, hands and the gun's turn in the hand of tac:aim:&lt;class&gt; (AimPrecise01: TACZ's aim is down the sights;
     * pistol Gun_AimPrecise02, two-handed), tac:hold:&lt;class&gt; (Aim01, pistol Gun_Aim02), their shots (Shoot01, also
     * for the single-shot guns' fire$&lt;gun&gt;, CombatGirls' before), tac:reload:&lt;class&gt; and the per-gun reloads
     * (Reload01, pistol Gun_Reload02, at TACZ's feed and cooldown) and the rifle and rpg sprints tac:run:&lt;class&gt;
     * (WeaponHold, carried on the sprint's own chest), on today's clips: torso, head, look-follow and every other key
     * stay ({@link Solver#mega}). Their clavicles rest, as the solve takes them, so a stance's clavicle swing under them
     * (crouching with a gun) does not move the hands off the gun. The pistol sprint keeps its raised arm (its free arm
     * follows run, {@link #addRun}). Runs once nothing reads these clips any more; the clips join the outcome with the
     * clips they replace (as first replaced). Returns a note per clip for the log.
     */
    static List<String> addStanding(JsonObject animations, Set<String> authored,
        Map<String, TaczRetarget.Bone> skeleton, float itemScale, Outcome outcome) throws IOException {
        var loaded = data();
        var source = mega();
        var notes = new ArrayList<String>();
        if (loaded == null || source == null) {
            notes.add("none (no HumanMega gun data in the jar)");
            return notes;
        }
        var target = new EndfieldLocomotion.Target(skeleton);
        var solver = new Solver(target, target.arm / source.arm, itemScale);
        solver.floor = Float.NEGATIVE_INFINITY;
        var clavicles = new ArrayList<String>();
        for (var left : new boolean[] {true, false}) {
            var clavicle = HumanMegaArms.clavicle(target, left);
            if (clavicle != null) {
                clavicles.add(clavicle);
            }
        }
        for (var name : CLASSES) {
            var clips = source.classes.get(name);
            if (clips == null || !clips.containsKey("stand_hold")) {
                continue;
            }
            var gunClass = loaded.classes.get(name);
            solver.anchor = gunClass.anchor;
            var made = new LinkedHashMap<String, JsonObject>();
            for (var kind : new String[] {"aim", "hold"}) {
                var still = "tac:" + kind + ":" + name;
                var pose = clips.get("stand_" + kind);
                var clip = playable(animations, authored, still);
                if (pose != null && clip != null) {
                    made.put(still, solver.mega(still, clip, pose, pose.seconds, Timing.STILL, notes));
                }
                // The shot over each fire clip's own torso: the class's (automatic guns and guns outside the default
                // pack) and the single-shot guns' (copies of one clip: solved once).
                var shot = clips.get("stand_" + kind + "_fire");
                var fires = new ArrayList<String>();
                fires.add("tac:" + kind + ":fire:" + name);
                gunClass.semi.forEach(gun -> fires.add("tac:" + kind + ":fire$" + gun));
                var solved = new HashMap<String, JsonObject>();
                for (var fire : fires) {
                    var over = playable(animations, authored, fire);
                    if (shot == null || over == null) {
                        continue;
                    }
                    var json = solved.get(over.toString());
                    if (json == null) {
                        json = solver.mega(fire, over, shot, Math.max(shot.seconds, HumanMegaArms.length(over)),
                            Timing.SHOT, solved.isEmpty() ? notes : new ArrayList<>());
                        solved.put(over.toString(), json);
                    }
                    made.put(fire, json.deepCopy());
                }
            }
            var reload = clips.get("stand_reload");
            if (reload != null) {
                var times = new LinkedHashMap<String, float[]>();
                times.put("tac:reload:" + name, new float[] {gunClass.feed, gunClass.cooldown});
                gunClass.guns.forEach((gun, feedCooldown) -> times.put("tac:reload$" + gun, feedCooldown));
                for (var entry : times.entrySet()) {
                    var over = playable(animations, authored, entry.getKey());
                    if (over != null) {
                        made.put(entry.getKey(), solver.megaReload(entry.getKey(), over, true, reload,
                            entry.getValue()[0], entry.getValue()[1],
                            entry.getKey().endsWith(":" + name) ? notes : new ArrayList<>()));
                    }
                }
            }
            var sprint = "tac:run:" + name;
            var carry = clips.get("stand_carry");
            var run = carry == null ? null : playable(animations, authored, sprint);
            if (run != null && run.has("animation_length")) {
                made.put(sprint, solver.mega(sprint, run, carry, run.get("animation_length").getAsFloat(),
                    Timing.CARRY, notes));
            }
            for (var clip : made.entrySet()) {
                var bones = clip.getValue().getAsJsonObject("bones");
                for (var clavicle : clavicles) {
                    if (!bones.has(clavicle)) {
                        var rest = new JsonArray();
                        rest.add(0);
                        rest.add(0);
                        rest.add(0);
                        var channels = new JsonObject();
                        channels.add("rotation", rest);
                        bones.add(clavicle, channels);
                    }
                }
                if (!outcome.replaced().has(clip.getKey())) {
                    var previous = animations.get(clip.getKey());
                    outcome.replaced().add(clip.getKey(), previous == null ? JsonNull.INSTANCE : previous.deepCopy());
                }
                animations.add(clip.getKey(), clip.getValue());
            }
        }
        return notes;
    }

    /**
     * Drawing a gun from the HumanMega pack, for models with its arms (humanoid.json "motion_set": "humanmega"): new
     * clips tac:draw:&lt;class&gt; (rifles and rpgs from the back over the right shoulder, pistols from the hip) and
     * tac:climbing:draw:&lt;class&gt; (lying prone, from the side), which TACZCompat plays once while TACZ's draw
     * cooldown runs. Each lasts the class's draw time (TACZ's default pack median), and tac:draw$&lt;gun&gt; /
     * tac:climbing:draw$&lt;gun&gt; the default-pack guns far off it ({@link Solver#megaDraw}): arms, hands, rest
     * clavicles and the gun in the hand over the hold they end on (tac:hold:&lt;class&gt;, tac:climbing:&lt;class&gt;),
     * whose first key the last one is. Runs after {@link #addStanding} (the holds as they finally are); the clips join
     * the outcome as new ones. Returns a note per class clip for the log. The solves are independent (each its own
     * {@link Solver} over the finished holds): they run in parallel ({@link ConversionStages#fork}) and the clips go in
     * as one thread would put them.
     */
    static List<String> addDraw(JsonObject animations, Set<String> authored, Map<String, TaczRetarget.Bone> skeleton,
        float itemScale, Outcome outcome) throws IOException {
        var loaded = data();
        var source = mega();
        var notes = new ArrayList<String>();
        if (loaded == null || source == null) {
            notes.add("none (no HumanMega gun data in the jar)");
            return notes;
        }
        var target = new EndfieldLocomotion.Target(skeleton);
        var ratio = target.arm / source.arm;
        var clavicles = new ArrayList<String>();
        for (var left : new boolean[] {true, false}) {
            var clavicle = HumanMegaArms.clavicle(target, left);
            if (clavicle != null) {
                clavicles.add(clavicle);
            }
        }
        // Per class its clips by name and the solve each takes; guns with the same draw time share one solve.
        var plans = new LinkedHashMap<String, LinkedHashMap<String, Integer>>();
        var solves = new ArrayList<ConversionStages.Stage<JsonObject>>();
        var solveNotes = new ArrayList<List<String>>();
        try {
            for (var name : CLASSES) {
                var clips = source.classes.get(name);
                var times = source.draws.get(name);
                if (clips == null || times == null) {
                    continue;
                }
                var anchor = loaded.classes.get(name).anchor;
                var made = new LinkedHashMap<String, Integer>();
                for (var prone : new boolean[] {false, true}) {
                    var hold = playable(animations, authored, (prone ? "tac:climbing:" : "tac:hold:") + name);
                    var draw = clips.get(prone ? "prone_draw" : "stand_draw");
                    var settled = clips.get(prone ? "prone_aim" : "stand_hold");
                    if (hold == null || draw == null || settled == null) {
                        continue;
                    }
                    var floor = prone ? GROUND : Float.NEGATIVE_INFINITY;
                    var bottom = prone ? corners(BOX.get(name)) : null;
                    var prefix = prone ? "tac:climbing:draw" : "tac:draw";
                    var seconds = new LinkedHashMap<String, Float>();
                    seconds.put(prefix + ":" + name, times.seconds());
                    times.guns().forEach((gun, time) -> seconds.put(prefix + "$" + gun, time));
                    var solved = new HashMap<Float, Integer>();
                    for (var entry : seconds.entrySet()) {
                        if (authored.contains(entry.getKey())) {
                            continue;
                        }
                        var solve = solved.get(entry.getValue());
                        if (solve == null) {
                            solve = solves.size();
                            var clip = entry.getKey();
                            var duration = entry.getValue();
                            var log = new ArrayList<String>();
                            solveNotes.add(clip.endsWith(":" + name) ? log : null);
                            solves.add(ConversionStages.fork(() -> {
                                var solver = new Solver(target, ratio, itemScale);
                                solver.anchor = anchor;
                                solver.floor = floor;
                                solver.bottom = bottom;
                                return solver.megaDraw(clip, hold, draw, settled, duration, log);
                            }));
                            solved.put(entry.getValue(), solve);
                        }
                        made.put(entry.getKey(), solve);
                    }
                }
                plans.put(name, made);
            }
            var results = new ArrayList<JsonObject>(solves.size());
            for (var i = 0; i < solves.size(); i++) {
                results.add(solves.get(i).take());
                if (solveNotes.get(i) != null) {
                    notes.addAll(solveNotes.get(i));
                }
            }
            for (var made : plans.values()) {
                for (var clip : made.entrySet()) {
                    var json = results.get(clip.getValue()).deepCopy();
                    var bones = json.getAsJsonObject("bones");
                    for (var clavicle : clavicles) {
                        if (!bones.has(clavicle)) {
                            var rest = new JsonArray();
                            rest.add(0);
                            rest.add(0);
                            rest.add(0);
                            var channels = new JsonObject();
                            channels.add("rotation", rest);
                            bones.add(clavicle, channels);
                        }
                    }
                    if (!outcome.replaced().has(clip.getKey())) {
                        var previous = animations.get(clip.getKey());
                        outcome.replaced().add(clip.getKey(),
                            previous == null ? JsonNull.INSTANCE : previous.deepCopy());
                    }
                    animations.add(clip.getKey(), json);
                }
            }
        } catch (IOException | RuntimeException failure) {
            for (var solve : solves) {
                if (!solve.taken()) {
                    solve.cancel();
                }
            }
            throw failure;
        }
        return notes;
    }

    /** A generated clip with bones the import may key again, else null (missing, or the model ships it). */
    @Nullable
    private static JsonObject playable(JsonObject animations, Set<String> authored, String name) {
        var clip = animations.get(name);
        return clip == null || !clip.isJsonObject() || authored.contains(name)
            || !clip.getAsJsonObject().has("bones") ? null : clip.getAsJsonObject();
    }

    /**
     * How a HumanMega gun clip is timed: a still loop (its own length), a shot, a crawl in step with the legs, or a
     * carry (one source pose held over a sprint's cycle).
     */
    private enum Timing {
        STILL, SHOT, CRAWL, CARRY
    }

    /** The chest the arms of a HumanMega gun frame hang from ({@link Solver#megaKeys}). */
    private enum Chest {
        /**
         * The clip's chest pitched as the source's ({@link Solver#aimChest}): crawls, where the arms ride the clip's
         * own crawling chest (twist and sway) and the source crawls propped some degrees higher.
         */
        PITCHED,
        /**
         * The source chest's own turn: aims, shots and reloads, standing and prone, so the gun points where the source's
         * does, straight ahead. Today's standing torso is the same capture taken from its idle (some 9 degrees of yaw
         * off the source's); today's prone bodies lie 1 to 15 degrees of yaw off the source's.
         */
        SOURCE,
        /** The clip's own chest: a sprint's carry, where the gun leans and bobs with the sprinting chest. */
        CLIP
    }

    /** The HumanMega crawls whose pelvis and legs the gun crawls take ({@link HumanMegaArms#crawlLegs}). */
    private static final Map<String, String> CRAWL_LEGS = Map.of("rifle", "Prone01_Rifle_Crawling01_Forward", "rpg",
        "Prone01_Bazooka_Crawling01_Forward", "pistol", "Prone01_Crawling01_Forward");

    /**
     * A pistol sprint: one-handed, the gun raised where today's fitted clip holds it (its first key, held on the chest
     * so it bobs with the torso) but the right arm solved again with the elbow tucked down and in toward the body; the
     * left arm swinging as in run, UpBody and Head as in run; null without a fitted clip to take the gun from. A rigid
     * arm read as stiff (user, v19.6), so the wrist pumps with the steps: it follows run's own free right wrist (chest
     * at rest) at {@link #PUMP} of its swing about the hold, on run's keys retimed like the rest, and the gun tips a
     * few degrees with the pump while the hand otherwise keeps its turn.
     */
    @Nullable
    private static JsonObject oneHanded(JsonObject run, @Nullable JsonObject fitted, float seconds,
        EndfieldLocomotion.Target target, Retime cycle) {
        if (fitted == null || !fitted.has("bones")) {
            return null;
        }
        var bones = new JsonObject();
        var runBones = run.getAsJsonObject("bones");
        var leftClavicle = HumanMegaArms.clavicle(target, true);
        for (var bone : new String[] {"UpBody", "Head", leftClavicle, "LeftArm", "LeftForeArm", "LeftHand"}) {
            if (bone != null && runBones.has(bone)) {
                bones.add(bone, cycle.channels(runBones.getAsJsonObject(bone)));
            }
        }
        var fittedBones = fitted.getAsJsonObject("bones");
        var posed = new HashMap<String, Matrix3f>();
        for (var bone : new String[] {"RightArm", "RightForeArm", "RightHand", "RightHandLocator"}) {
            var channels = fittedBones.getAsJsonObject(bone);
            if (channels == null) {
                continue;
            }
            var still = new JsonObject();
            for (var channel : new String[] {"rotation", "position"}) {
                var value = first(channels.get(channel));
                if (value != null) {
                    still.add(channel, value.deepCopy());
                }
            }
            bones.add(bone, still);
            var rotation = still.getAsJsonArray("rotation");
            if (rotation != null && rotation.get(0).getAsJsonPrimitive().isNumber()) {
                posed.put(bone, localRotation(target, bone, numbers(rotation)));
            }
        }
        // The arm hangs below the chest's chain, which stays at rest here: the solved local turns hold on any torso.
        // An offset of the shoulder (a position key) moves shoulder and wrist alike and leaves the solve as it is.
        if (posed.containsKey("RightArm") && posed.containsKey("RightForeArm")) {
            var hand = new Matrix3f(target.parentRotation("RightHand", posed)).mul(posed.getOrDefault("RightHand",
                target.rest("RightHand")));
            var wrist = target.parentTransform("RightHand", posed, new Vector3f())
                .transformPosition(target.pivot("RightHand"));
            var shoulder = target.parentTransform("RightArm", posed, new Vector3f())
                .transformPosition(target.pivot("RightArm"));
            var swing = freeWrists(runBones, target, cycle);
            var mean = new Vector3f();
            if (swing != null) {
                swing.values().forEach(mean::add);
                mean.div(swing.size());
            }
            var keys = new EndfieldLocomotion.Keys(target);
            var parent = target.parentRotation("RightArm", posed);
            for (var time : swing == null ? java.util.List.of(0f) : cycle.order()) {
                var delta = swing == null ? new Vector3f() : new Vector3f(swing.get(time)).sub(mean).mul(PUMP);
                var at = swing == null ? 0f : cycle.at(time);
                var lower = EndfieldLocomotion.limb(target, keys, at, "RightArm", "RightForeArm", "RightHand",
                    new Vector3f(1, 0, 0), shoulder, new Vector3f(wrist).add(delta), new Vector3f(TUCK), parent,
                    new Matrix3f());
                // Muzzle a little down as the hand comes forward (-z), up as it goes back.
                var tip = Math.max(-1f, Math.min(1f, delta.z / Math.max(1e-6f, PUMP * target.arm * 0.5f)));
                var tipped = new Matrix3f().rotationX((float)Math.toRadians(TIP * tip)).mul(hand);
                keys.rotation("RightHand", at, new Matrix3f(lower).transpose().mul(tipped));
            }
            var solved = keys.clip(seconds, swing != null).getAsJsonObject("bones");
            for (var bone : new String[] {"RightArm", "RightForeArm", "RightHand"}) {
                var rotation = solved.getAsJsonObject(bone).getAsJsonObject("rotation");
                var channels = bones.has(bone) ? bones.getAsJsonObject(bone) : new JsonObject();
                channels.add("rotation", swing == null ? rotation.get("0.0000") : rotation);
                bones.add(bone, channels);
            }
        }
        var clip = new JsonObject();
        clip.addProperty("loop", true);
        clip.addProperty("animation_length", seconds);
        clip.add("bones", bones);
        return clip;
    }

    /**
     * run's free right wrist (shoulder-chain only, chest at rest) at each of its keys, by run time; null when run's
     * right arm is not plain numbers (an authored clip with Molang keeps the still arm).
     */
    @Nullable
    private static java.util.TreeMap<Float, Vector3f> freeWrists(JsonObject runBones, EndfieldLocomotion.Target target,
        Retime cycle) {
        try {
            var upper = keys(runBones, "RightArm");
            var fore = keys(runBones, "RightForeArm");
            if (upper.isEmpty() || fore.isEmpty()) {
                return null;
            }
            var result = new java.util.TreeMap<Float, Vector3f>();
            for (var time : cycle.order()) {
                var posed = new HashMap<String, Matrix3f>();
                posed.put("RightArm", localRotation(target, "RightArm", at(upper, time)));
                posed.put("RightForeArm", localRotation(target, "RightForeArm", at(fore, time)));
                result.put(time, target.parentTransform("RightHand", posed, new Vector3f())
                    .transformPosition(target.pivot("RightHand")));
            }
            return result;
        } catch (RuntimeException molang) {
            return null;
        }
    }

    /** A bone's local rotation for a numeric keyframe (degrees, x and y negated, added to the rest). */
    private static Matrix3f localRotation(EndfieldLocomotion.Target target, String bone, float[] key) {
        var rest = target.bone(bone).rest();
        return new Matrix3f().rotationZYX(rest.z + (float)Math.toRadians(key[2]),
            rest.y - (float)Math.toRadians(key[1]), rest.x - (float)Math.toRadians(key[0]));
    }

    /** A bone's numeric keys of a channel by time (a constant channel at 0), empty without the channel. */
    private static java.util.TreeMap<Float, float[]> keys(JsonObject bones, String bone) {
        return keys(bones, bone, "rotation");
    }

    private static java.util.TreeMap<Float, float[]> keys(JsonObject bones, String bone, String name) {
        var result = new java.util.TreeMap<Float, float[]>();
        var channels = bones.getAsJsonObject(bone);
        var channel = channels == null ? null : channels.get(name);
        if (channel == null) {
            return result;
        }
        if (channel.isJsonArray()) {
            result.put(0f, numbers(channel.getAsJsonArray()));
            return result;
        }
        for (var key : channel.getAsJsonObject().entrySet()) {
            var value = key.getValue();
            if (value.isJsonObject()) {
                var frame = value.getAsJsonObject();
                value = frame.has("post") ? frame.get("post") : frame.get("pre");
            }
            result.put(Float.parseFloat(key.getKey()), numbers(value.getAsJsonArray()));
        }
        return result;
    }

    /**
     * run's cycle laid onto tac:run's: run time t plays at ((t - start) mod run's length) * tac:run's length / run's
     * length. start is the run key nearest to where both clips' left feet strike together (the left ankle furthest
     * forward of the body, just before it lands), so the bob, the counter-turn and a free arm's swing keep step with
     * the legs tac:run plays; starting on a key, the loop closes on that key's own value.
     */
    private record Retime(float start, float source, float period, java.util.List<Float> order) {
        @Nullable
        static Retime of(JsonObject run, JsonObject legs, EndfieldLocomotion.Target target) {
            if (!run.has("animation_length")) {
                return null;
            }
            var source = run.get("animation_length").getAsFloat();
            var period = legs.get("animation_length").getAsFloat();
            var times = keys(run.getAsJsonObject("bones"), "UpBody").keySet();
            var keys = new java.util.ArrayList<Float>();
            for (var time : times) {
                if (time < source - 1e-4f) {
                    keys.add(time);
                }
            }
            if (keys.size() < 2 || period <= 0) {
                return null;
            }
            var aligned = strike(run, source, target) - strike(legs, period, target) * source / period;
            aligned = (float)(aligned - source * Math.floor(aligned / source));
            var start = keys.get(0);
            for (var key : keys) {
                if (circular(key, aligned, source) < circular(start, aligned, source)) {
                    start = key;
                }
            }
            // Keys in the order they play, the start key first: Keys closes the loop on its first key.
            var retime = new Retime(start, source, period, keys);
            keys.sort(java.util.Comparator.comparingDouble(retime::at));
            return retime;
        }

        private static float circular(float a, float b, float length) {
            var d = Math.abs(a - b) % length;
            return Math.min(d, length - d);
        }

        /** When a clip's left ankle is furthest forward of the body (the step's strike), seconds into the clip. */
        private static float strike(JsonObject clip, float length, EndfieldLocomotion.Target target) {
            var bones = clip.getAsJsonObject("bones");
            var root = keys(bones, "Root", "position");
            var down = keys(bones, "DownBody");
            var leg = keys(bones, "LeftLeg");
            var knee = keys(bones, "LeftLowerLeg");
            var best = Float.MAX_VALUE;
            var when = 0f;
            for (var i = 0; i < 240; i++) {
                var time = length * i / 240;
                var posed = new HashMap<String, Matrix3f>();
                for (var entry : Map.of("DownBody", down, "LeftLeg", leg, "LeftLowerLeg", knee).entrySet()) {
                    var key = TacReference.at(entry.getValue(), time);
                    if (key != null) {
                        posed.put(entry.getKey(), localRotation(target, entry.getKey(), key));
                    }
                }
                var offset = TacReference.at(root, time);
                var shift = offset == null ? new Vector3f() : new Vector3f(-offset[0], offset[1], offset[2]);
                // Forward is -z: the most forward ankle relative to the body's own travel.
                var forward = target.parentTransform("LeftFoot", posed, shift)
                    .transformPosition(target.pivot("LeftFoot")).z - shift.z;
                if (forward < best) {
                    best = forward;
                    when = time;
                }
            }
            return when;
        }

        /** Where a run key time plays in tac:run. */
        float at(float time) {
            var shifted = time - start;
            shifted -= source * (float)Math.floor(shifted / source);
            return Math.min(shifted * period / source, period);
        }

        /**
         * A bone's run channels retimed: every key moves to at(), values as they are (held-item Molang included), and
         * the start key's value closes the loop at the period.
         */
        JsonObject channels(JsonObject bone) {
            var out = new JsonObject();
            for (var channel : bone.entrySet()) {
                if (!channel.getValue().isJsonObject() || channel.getValue().getAsJsonObject().has("vector")) {
                    out.add(channel.getKey(), channel.getValue().deepCopy());
                    continue;
                }
                var moved = new java.util.TreeMap<Float, JsonElement>();
                JsonElement closing = null;
                for (var key : channel.getValue().getAsJsonObject().entrySet()) {
                    var time = Float.parseFloat(key.getKey());
                    if (time >= source - 1e-4f) {
                        continue;
                    }
                    moved.put(at(time), key.getValue().deepCopy());
                    if (Math.abs(time - start) < 1e-4f) {
                        closing = key.getValue().deepCopy();
                    }
                }
                var keyed = new JsonObject();
                moved.forEach((time, value) -> keyed.add(String.format(Locale.ROOT, "%.4f", time), value));
                if (closing != null) {
                    keyed.add(String.format(Locale.ROOT, "%.4f", period), closing);
                }
                out.add(channel.getKey(), keyed);
            }
            return out;
        }
    }

    private static float[] numbers(JsonArray array) {
        return new float[] {array.get(0).getAsFloat(), array.get(1).getAsFloat(), array.get(2).getAsFloat()};
    }

    /** Linear between the keys around time; null without keys. */
    @Nullable
    private static float[] at(java.util.TreeMap<Float, float[]> keys, float time) {
        var before = keys.floorEntry(time);
        var after = keys.ceilingEntry(time);
        if (before == null || after == null || before.getKey().equals(after.getKey())) {
            return before != null ? before.getValue() : after != null ? after.getValue() : null;
        }
        var share = (time - before.getKey()) / (after.getKey() - before.getKey());
        var out = new float[3];
        for (var i = 0; i < 3; i++) {
            out[i] = before.getValue()[i] + (after.getValue()[i] - before.getValue()[i]) * share;
        }
        return out;
    }

    /**
     * Look-follow of today's clip: UpBody's, Arm's and Head's Molang turns less their neutral values, on UpperBody, Arm
     * and MHead (constant channels; the numeric pose stays in UpBody and Head).
     */
    private static void look(JsonObject animations, String name, JsonObject clip) {
        var source = animations.getAsJsonObject(name);
        var bones = source == null ? null : source.getAsJsonObject("bones");
        if (bones == null) {
            return;
        }
        var into = clip.getAsJsonObject("bones");
        for (var pair : new String[][] {{"UpBody", "UpperBody"}, {"Arm", "Arm"}, {"Head", "MHead"}}) {
            var channels = bones.getAsJsonObject(pair[0]);
            var value = channels == null ? null : first(channels.get("rotation"));
            if (value == null) {
                continue;
            }
            var delta = new JsonArray();
            var any = false;
            for (var component : value) {
                if (component.isJsonPrimitive() && component.getAsJsonPrimitive().isString()) {
                    var expression = component.getAsString();
                    delta.add("(" + expression + ")-(" + String.format(Locale.ROOT, "%.4f",
                        NeutralMolang.evaluate(expression)) + ")");
                    any = true;
                } else {
                    delta.add(0);
                }
            }
            if (any) {
                var channel = new JsonObject();
                channel.add("rotation", delta);
                into.add(pair[1], channel);
            }
        }
    }

    /** A channel's value at its first key: a constant vector, or the first key's post (else pre) vector. */
    @Nullable
    private static JsonArray first(@Nullable JsonElement channel) {
        if (channel == null) {
            return null;
        }
        if (channel.isJsonArray()) {
            return channel.getAsJsonArray().size() == 3 ? channel.getAsJsonArray() : null;
        }
        var object = channel.getAsJsonObject();
        if (object.has("vector")) {
            return first(object.get("vector"));
        }
        String earliest = null;
        for (var key : object.keySet()) {
            if (earliest == null || Float.parseFloat(key) < Float.parseFloat(earliest)) {
                earliest = key;
            }
        }
        if (earliest == null) {
            return null;
        }
        var value = object.get(earliest);
        if (value.isJsonObject()) {
            var frame = value.getAsJsonObject();
            value = frame.has("post") ? frame.get("post") : frame.get("pre");
        }
        return first(value);
    }

    /** Poses the imported skeleton from reference frames and keys it. */
    private static final class Solver {
        private final EndfieldLocomotion.Target target;
        /** Imported arm length per reference meter. */
        private final float ratio;
        private final float itemScale;
        private final Map<String, Matrix3f> restWorld = new HashMap<>();
        Vector3f anchor = new Vector3f();
        /** The gun's lowest points ({@link #BOTTOM}) where a floor keeps it clear of the ground, else null. */
        float @Nullable [][] bottom;
        /** The model y the palms, fingers and gun stay above (prone: the ground; standing: none). */
        float floor = GROUND;

        Solver(EndfieldLocomotion.Target target, float ratio, float itemScale) {
            this.target = target;
            this.ratio = ratio;
            this.itemScale = itemScale;
        }

        private Matrix3f restWorld(String bone) {
            return restWorld.computeIfAbsent(bone,
                name -> new Matrix3f(target.parentRotation(name, Map.of())).mul(target.rest(name)));
        }

        /** A bone's local rotation for a keyframe (degrees, x and y negated, added to the rest). */
        private Matrix3f local(String bone, @Nullable float[] key) {
            var rest = target.bone(bone).rest();
            return key == null ? target.rest(bone) : new Matrix3f().rotationZYX(rest.z + (float)Math.toRadians(key[2]),
                rest.y - (float)Math.toRadians(key[1]), rest.x - (float)Math.toRadians(key[0]));
        }

        /**
         * A carry frame (chest-relative, identity chest and head) on a torso: run's UpBody and Head keys become the
         * chest and head turns, and the palms, elbows, hands and gun turn with that chest.
         */
        float[] carried(float[] carry, @Nullable float[] upKey, @Nullable float[] headKey) {
            var upBody = local("UpBody", upKey);
            var chest = new Matrix3f(target.parentRotation("UpBody", Map.of())).mul(upBody)
                .mul(new Matrix3f(restWorld("UpBody")).transpose());
            var head = new Matrix3f(target.parentRotation("Head", Map.of("UpBody", upBody))).mul(local("Head", headKey))
                .mul(new Matrix3f(restWorld("Head")).transpose());
            var frame = carry.clone();
            put(frame, 0, chest);
            put(frame, 4, head);
            for (var at : new int[] {8, 11, 18, 21}) {
                var v = new Vector3f(carry[at], carry[at + 1], carry[at + 2]).mul(chest);
                frame[at] = v.x;
                frame[at + 1] = v.y;
                frame[at + 2] = v.z;
            }
            for (var at : new int[] {14, 24, 28}) {
                put(frame, at, new Matrix3f(chest).mul(rotation(carry, at)));
            }
            return frame;
        }

        private static void put(float[] frame, int at, Matrix3f rotation) {
            var q = new Quaternionf().setFromUnnormalized(rotation);
            frame[at] = q.x;
            frame[at + 1] = q.y;
            frame[at + 2] = q.z;
            frame[at + 3] = q.w;
        }

        /**
         * Keys a clip of seconds on its key step; warp {source insert, output insert, source end, output end} maps
         * output time onto the frames piecewise linearly (reloads), else output time is frame time.
         */
        JsonObject clip(Clip clip, float fps, float seconds, @Nullable float[] warp) {
            var keys = new EndfieldLocomotion.Keys(target);
            var steady = clip.firstShoulders ? steady(clip.frames[0]) : null;
            var count = Math.round(seconds / clip.step);
            for (var k = 0; k <= count; k++) {
                var time = Math.min(k * clip.step, seconds);
                if (clip.loop && k == count) {
                    break; // Keys.clip closes the loop on the first key
                }
                var source = warp == null ? time : time <= warp[1] ? time * warp[0] / warp[1]
                    : warp[0] + (time - warp[1]) * (warp[2] - warp[0]) / (warp[3] - warp[1]);
                pose(sample(clip.frames, source * fps), keys, time, steady);
            }
            if (!clip.loop && count * clip.step < seconds - 1e-4f) {
                pose(sample(clip.frames, (warp == null ? seconds : warp[2]) * fps), keys, seconds, steady);
            }
            return keys.clip(seconds, clip.loop);
        }

        private static float[] sample(float[][] frames, float at) {
            var position = Math.max(0f, Math.min(at, frames.length - 1));
            var i = Math.min((int)position, frames.length - 2);
            var share = position - i;
            var a = frames[i];
            var b = frames[i + 1];
            var out = new float[a.length];
            for (var j = 0; j < a.length; j++) {
                out[j] = a[j] + (b[j] - a[j]) * share;
            }
            return out;
        }

        private static Matrix3f rotation(float[] frame, int at) {
            return new Matrix3f().set(
                new Quaternionf(frame[at], frame[at + 1], frame[at + 2], frame[at + 3]).normalize());
        }

        private Vector3f scaled(float[] frame, int at) {
            return new Vector3f(frame[at], frame[at + 1], frame[at + 2]).mul(ratio);
        }

        /**
         * One frame: 0 chest, 4 head (turns from idle), 8 / 18 right / left palm and 11 / 21 elbow from their
         * shoulder (meters), 14 / 24 right / left hand turn from idle, 28 RightHandLocator world rotation, 32 left
         * palm from the gun anchor (meters, locator axes), 35 left hand on the gun (0..1). With steady, the palms are
         * placed from its shoulders and its pull, else from the shoulders as this frame's chest carries them.
         */
        private void pose(float[] frame, EndfieldLocomotion.Keys keys, float time, @Nullable Steady steady) {
            var posed = new HashMap<String, Matrix3f>();
            var upBody = upBody(rotation(frame, 0), posed);
            posed.put("UpBody", upBody);
            keys.rotation("UpBody", time, upBody);
            var head = new Matrix3f(rotation(frame, 4)).mul(restWorld("Head"));
            keys.rotation("Head", time, new Matrix3f(target.parentRotation("Head", posed)).transpose().mul(head));

            var gun = rotation(frame, 28);
            var rightShoulder = steady == null ? shoulder("Right", posed) : steady.right;
            var leftShoulder = steady == null ? shoulder("Left", posed) : steady.left;
            var pull = steady == null ? pull(frame, rightShoulder, leftShoulder) : steady.pull;
            var rightHand = arm("Right", frame, 8, 11, 14, rightShoulder, pull, null, 0f, keys, time, posed);
            var locator = new Matrix3f(rightHand).transpose().mul(gun);
            posed.put("RightHandLocator", locator);
            keys.rotation("RightHandLocator", time, locator);
            var locatorFrame = target.parentTransform("RightHandLocator", posed, ZERO)
                .translate(target.pivot("RightHandLocator")).mul(new Matrix4f().set(locator));
            var onGun = locatorFrame.transformPosition(new Vector3f(anchor).mul(itemScale).add(scaled(frame, 32)));
            arm("Left", frame, 18, 21, 24, leftShoulder, new Vector3f(), onGun, frame[35], keys, time, posed);
        }

        /**
         * Where the left palm goes if the right palm reaches its place (the gun turns as the reference's): a left arm
         * too short for it pulls the gun toward its shoulder, as far as that hand is on the gun. Returns that pull.
         */
        private Vector3f pull(float[] frame, Vector3f rightShoulder, Vector3f leftShoulder) {
            var onGunOffset = new Vector3f(anchor).mul(itemScale).add(scaled(frame, 32)).mul(rotation(frame, 28));
            var leftWrist = new Vector3f(rightShoulder).add(scaled(frame, 8)).add(onGunOffset)
                .lerp(new Vector3f(leftShoulder).add(scaled(frame, 18)), 1 - frame[35])
                .sub(palmOffset("Left").mul(hand("Left", frame, 24)));
            var gap = leftWrist.distance(leftShoulder) - REACH * length("Left");
            return gap > 0 ? new Vector3f(leftShoulder).sub(leftWrist).normalize().mul(gap * frame[35])
                : new Vector3f();
        }

        private Matrix3f upBody(Matrix3f chest, Map<String, Matrix3f> posed) {
            return new Matrix3f(target.parentRotation("UpBody", posed)).transpose()
                .mul(new Matrix3f(chest).mul(restWorld("UpBody")));
        }

        /** A first frame's shoulders and pull, kept for a clip whose palms stay against them (firstShoulders). */
        private Steady steady(float[] first) {
            var posed = new HashMap<String, Matrix3f>();
            posed.put("UpBody", upBody(rotation(first, 0), posed));
            var right = shoulder("Right", posed);
            var left = shoulder("Left", posed);
            return new Steady(right, left, pull(first, right, left));
        }

        /** The shoulders and left-reach pull a firstShoulders clip keeps from its first frame. */
        private record Steady(Vector3f right, Vector3f left, Vector3f pull) {
        }

        private Vector3f shoulder(String side, Map<String, Matrix3f> posed) {
            return target.parentTransform(side + "Arm", posed, ZERO).transformPosition(target.pivot(side + "Arm"));
        }

        private Vector3f palmOffset(String side) {
            return new Vector3f(target.pivot(side + "HandLocator")).sub(target.pivot(side + "Hand"));
        }

        private float length(String side) {
            return target.pivot(side + "Arm").distance(target.pivot(side + "ForeArm"))
                + target.pivot(side + "ForeArm").distance(target.pivot(side + "Hand"));
        }

        private Matrix3f hand(String side, float[] frame, int turn) {
            return new Matrix3f(rotation(frame, turn)).mul(restWorld(side + "Hand"));
        }

        /**
         * Keys one arm: the palm at base (its shoulder or where it stays) plus its shoulder-relative place and shift,
         * or toward onGun by weight; returns the hand's world rotation.
         */
        private Matrix3f arm(String side, float[] frame, int palm, int elbow, int turn, Vector3f base, Vector3f shift,
            @Nullable Vector3f onGun, float weight, EndfieldLocomotion.Keys keys, float time,
            Map<String, Matrix3f> posed) {
            var shoulder = shoulder(side, posed);
            var palmGoal = new Vector3f(base).add(scaled(frame, palm)).add(shift);
            if (onGun != null) {
                palmGoal.lerp(onGun, weight);
            }
            var hand = hand(side, frame, turn);
            var wrist = palmGoal.sub(palmOffset(side).mul(hand));
            var parent = target.parentRotation(side + "Arm", posed);
            var upper = new Matrix3f();
            var lower = EndfieldLocomotion.limb(target, keys, time, side + "Arm", side + "ForeArm", side + "Hand",
                new Vector3f(1, 0, 0), shoulder, wrist, scaled(frame, elbow), parent, upper);
            posed.put(side + "Arm", new Matrix3f(parent).transpose().mul(upper));
            posed.put(side + "ForeArm", new Matrix3f(upper).transpose().mul(lower));
            var handLocal = new Matrix3f(lower).transpose().mul(hand);
            posed.put(side + "Hand", handLocal);
            keys.rotation(side + "Hand", time, handLocal);
            return hand;
        }

        // ---- HumanMega gun clips (motion_set "humanmega") --------------------------------------------------------

        /**
         * clip with its arms, hands and RightHandLocator from a HumanMega gun clip, every other key as it was: a still
         * loop keyed 15 times a second over seconds (the source's own length, which the clip takes), a shot 30 times a
         * second over seconds (at least its length; the clip takes it too), a crawl 30 times a second over the clip's
         * own cycle, the source's left-foot reach on the clip's own and its cycle stretched to the clip's, a carry 30
         * times a second over the clip's own cycle with the source's first frame on the clip's own chest ({@link
         * Chest#CLIP}: the gun leans with a sprinting chest).
         */
        JsonObject mega(String name, JsonObject clip, MegaClip source, float seconds, Timing timing,
            List<String> notes) {
            var json = clip.deepCopy();
            var loop = timing != Timing.SHOT;
            var count = Math.max(4, Math.round(seconds * (timing == Timing.STILL ? 15f : 30f)));
            var times = new float[loop ? count : count + 1];
            for (var k = 0; k < times.length; k++) {
                times[k] = seconds * k / count;
            }
            var arms = new HumanMegaArms.GunArms(target, HumanMegaArms.neutral(json), seconds, times);
            var shift = timing == Timing.CRAWL ? source.strike - arms.strike() : 0f;
            var at = new float[times.length];
            for (var k = 0; k < times.length; k++) {
                var phase = times[k] / seconds + shift;
                at[k] = timing == Timing.CARRY ? 0f : loop ? (phase - (float)Math.floor(phase)) * source.seconds
                    : times[k];
            }
            megaKeys(json, arms, source, times, at, seconds, loop,
                timing == Timing.CARRY ? Chest.CLIP : timing == Timing.CRAWL ? Chest.PITCHED : Chest.SOURCE);
            if (timing != Timing.CRAWL) {
                json.addProperty("animation_length", seconds);
            }
            notes.add(name + arms.summary());
            return json;
        }

        /**
         * A reload: arms, hands and RightHandLocator from the source reload, 20 keys a second, warped so the magazine
         * goes in at feed and the clip ends at cooldown. onto: over clip's own keys (standing: its torso stays), else
         * a clip of these bones alone over clip (prone: the lying hold it plays over), whose bones keep the hold's
         * position offsets (a bone keyed here takes none from the hold).
         */
        JsonObject megaReload(String name, JsonObject clip, boolean onto, MegaClip source, float feed, float cooldown,
            List<String> notes) {
            var count = Math.round(cooldown / STEP);
            var times = new float[count + 1];
            var at = new float[count + 1];
            for (var k = 0; k <= count; k++) {
                times[k] = k == count ? cooldown : Math.min(k * STEP, cooldown);
                at[k] = times[k] <= feed ? times[k] * source.insert / feed
                    : source.insert + (times[k] - feed) * (source.seconds - source.insert) / (cooldown - feed);
            }
            var arms = new HumanMegaArms.GunArms(target, HumanMegaArms.neutral(clip), cooldown, times);
            if (onto) {
                var json = clip.deepCopy();
                megaKeys(json, arms, source, times, at, cooldown, false, Chest.SOURCE);
                notes.add(name + arms.summary());
                return json;
            }
            var json = new JsonObject();
            json.addProperty("loop", "hold_on_last_frame");
            json.addProperty("animation_length", cooldown);
            json.add("bones", new JsonObject());
            megaKeys(json, arms, source, times, at, cooldown, false, Chest.SOURCE);
            var holdBones = clip.getAsJsonObject("bones");
            for (var bone : json.getAsJsonObject("bones").entrySet()) {
                var held = holdBones.getAsJsonObject(bone.getKey());
                var position = held == null ? null : PosedSkeleton.sample(held.get("position"), 0f);
                if (position != null) {
                    var constant = new JsonArray();
                    for (var value : position) {
                        constant.add(value);
                    }
                    bone.getValue().getAsJsonObject().add("position", constant);
                }
            }
            notes.add(name + arms.summary());
            return json;
        }

        /** Share of a draw's time the source takes to get the weapon clear ({@link MegaClip#out}); the rest blends. */
        private static final float DRAW_SHARE = 0.6f;
        /** RightHandLocator scale while the drawn gun is still in its sheath (the item drawn there all but vanishes). */
        private static final float SHEATHED = 0.001f;
        /** Rounds of raising a drawn gun's palm off the floor and easing it again ({@link #megaKeys}). */
        private static final int LIFT_ROUNDS = 4;

        /**
         * A draw of seconds, 30 keys a second: a clip of the arm bones, hands and RightHandLocator alone, played over
         * the hold (tac:hold:&lt;class&gt; or tac:climbing:&lt;class&gt;), whose bones keep the hold's position
         * offsets. The source draw up to the weapon clear of its sheath ({@link MegaClip#out}) takes the first
         * {@link #DRAW_SHARE} of the time, hanging from the hold's own chest; then the frame blends (smootherstep) into
         * the first frame of settled, the source pose the hold was solved from, and the chest into that pose's chest,
         * so the last key is the hold's first one (set exactly). The gun shows from the moment the source hand closes
         * on the weapon ({@link MegaClip#grab}: before, the RightHandLocator scales it down to nothing) and only then
         * keeps clear of the floor.
         */
        JsonObject megaDraw(String name, JsonObject hold, MegaClip draw, MegaClip settled, float seconds,
            List<String> notes) {
            var posed = HumanMegaArms.neutral(hold);
            var count = Math.max(4, Math.round(seconds * 30f));
            var times = new float[count + 1];
            for (var k = 0; k <= count; k++) {
                times[k] = seconds * k / count;
            }
            var arms = new HumanMegaArms.GunArms(target, posed, seconds, times);
            var split = DRAW_SHARE * seconds;
            var shown = draw.out > 0 ? draw.grab / draw.out * split : 0f;
            var end = settled.frames[0];
            var endChest = new Quaternionf(end[0], end[1], end[2], end[3]).normalize();
            var frames = new float[times.length][];
            var chests = new Matrix3f[times.length];
            var lifts = new boolean[times.length];
            for (var k = 0; k < times.length; k++) {
                var t = times[k];
                var w = t <= split ? 0f : HumanMegaArms.smoother((t - split) / (seconds - split));
                frames[k] = blend(megaSample(draw, t <= split ? t / split * draw.out : draw.out), end, w);
                chests[k] = new Matrix3f().set(new Quaternionf().setFromNormalized(arms.chest(k)).slerp(endChest, w));
                lifts[k] = t >= shown - 1e-4f;
            }
            var last = new HashMap<String, float[]>();
            var holdBones = posed.getAsJsonObject("bones");
            for (var bone : holdBones.entrySet()) {
                var value = PosedSkeleton.sample(bone.getValue().getAsJsonObject().get("rotation"), 0f);
                if (value != null) {
                    last.put(bone.getKey(), value);
                }
            }
            var json = new JsonObject();
            json.addProperty("loop", "hold_on_last_frame");
            json.addProperty("animation_length", seconds);
            json.add("bones", new JsonObject());
            megaKeys(json, arms, frames, chests, times, seconds, false, lifts, last);
            for (var bone : json.getAsJsonObject("bones").entrySet()) {
                var held = hold.getAsJsonObject("bones").getAsJsonObject(bone.getKey());
                var position = held == null ? null : PosedSkeleton.sample(held.get("position"), 0f);
                if (position != null) {
                    var constant = new JsonArray();
                    for (var value : position) {
                        constant.add(value);
                    }
                    bone.getValue().getAsJsonObject().add("position", constant);
                }
            }
            if (shown > 1e-4f) {
                var scale = new JsonObject();
                scale.add("0.0000", uniform(SHEATHED));
                var step = new JsonObject();
                step.add("pre", uniform(SHEATHED));
                step.add("post", uniform(1f));
                scale.add(String.format(Locale.ROOT, "%.4f", shown), step);
                json.getAsJsonObject("bones").getAsJsonObject("RightHandLocator").add("scale", scale);
            }
            notes.add(name + String.format(Locale.ROOT, " (%.3f s, gun shown at %.3f s", seconds, shown)
                + arms.summary().replaceFirst("^ \\(", ", "));
            return json;
        }

        private static JsonArray uniform(float value) {
            var vector = new JsonArray();
            vector.add(value);
            vector.add(value);
            vector.add(value);
            return vector;
        }

        /** Frame a turned share w of the way to frame b: quaternion slots slerped, every other value linear. */
        private static float[] blend(float[] a, float[] b, float w) {
            var out = a.clone();
            if (w <= 0f) {
                return out;
            }
            for (var m = 0; m < out.length; m++) {
                out[m] = a[m] + (b[m] - a[m]) * w;
            }
            for (var q : QUATERNIONS) {
                var turned = new Quaternionf(a[q], a[q + 1], a[q + 2], a[q + 3]).normalize()
                    .slerp(new Quaternionf(b[q], b[q + 1], b[q + 2], b[q + 3]).normalize(), w);
                out[q] = turned.x;
                out[q + 1] = turned.y;
                out[q + 2] = turned.z;
                out[q + 3] = turned.w;
            }
            return out;
        }

        /**
         * Keys json's arms, hands and RightHandLocator at times from the source frames at the source times at, on the
         * trunk arms poses (the clip's keys at neutral Molang). Per key the source's palms, elbows, hand turns and gun,
         * taken in its chest's axes, go into the chest {@link Chest} picks and are placed as {@link #pose} places the
         * reference's: the right palm from its shoulder, the gun turned as the source's, the left palm on the TACZ
         * anchor plus the source palm's offset from its own as far as the source's left hand is on its gun, else from
         * its shoulder ({@link #reach}). Above the
         * floor (prone: the ground, model y 0) the right palm rises by what the gun's lowest point ({@link #lowest})
         * lacks and a free left palm stays on it. Both arms go through the HumanMega joint limits; the right one is
         * eased before the gun and the left hand are placed on it.
         */
        private void megaKeys(JsonObject json, HumanMegaArms.GunArms arms, MegaClip source, float[] times, float[] at,
            float seconds, boolean loop, Chest facing) {
            var n = times.length;
            var frames = new float[n][];
            var chests = new Matrix3f[n];
            for (var k = 0; k < n; k++) {
                var frame = frames[k] = megaSample(source, at[k]);
                chests[k] = facing == Chest.CLIP ? arms.chest(k) : facing == Chest.SOURCE ? rotation(frame, 0)
                    : aimChest(arms.chest(k), rotation(frame, 0));
            }
            megaKeys(json, arms, frames, chests, times, seconds, loop, null, null);
        }

        /**
         * {@link #megaKeys} on frames hanging from chests: lifts (null: every key) marks the keys where the gun keeps
         * clear of the floor; last (null: none) holds keyframe degrees by bone the last key's arms and RightHandLocator
         * take instead of the solve's, before the easing (which keeps a clip's last key).
         */
        private void megaKeys(JsonObject json, HumanMegaArms.GunArms arms, float[][] frames, Matrix3f[] chests,
            float[] times, float seconds, boolean loop, boolean @Nullable [] lifts, @Nullable Map<String, float[]> last) {
            var n = times.length;
            var scratch = new EndfieldLocomotion.Keys(target);
            var poles = new Vector3f[2];
            for (var k = 0; k < n; k++) {
                var frame = frames[k];
                var chest = chests[k];
                var trunk = arms.frame(k, Map.of());
                var shoulder = trunk.point("RightArm");
                var pull = megaPull(frame, chest, shoulder, trunk.point("LeftArm"));
                var reached = chest.transform(scaled(frame, 8));
                var hand = new Matrix3f(chest).mul(rotation(frame, 14)).mul(restWorld("RightHand"));
                var palm = above(new Vector3f(shoulder).add(reached).add(pull), hand, "Right", floor);
                var elbow = chest.transform(scaled(frame, 11));
                poles[1] = reach(arms, k, false, shoulder, palm, hand, reached, elbow, poles[1], floor, scratch);
                // A drawn gun first turns clear of the floor as far as it can (clear), the palm rises for the rest.
                var gun = new Matrix3f(chest).mul(rotation(frame, 28));
                if (lifts != null && lifts[k]) {
                    gun = clear(arms, k, gun);
                }
                var lift = lifts == null || lifts[k] ? floor - lowest(arms, k, gun) : 0f;
                if (lift > 0) {
                    poles[1] = reach(arms, k, false, shoulder, palm.add(0, lift, 0), hand, reached, elbow, poles[1],
                        floor, scratch);
                }
            }
            if (last != null) {
                arms.pin(false, n - 1, last);
                arms.easeBetween(false);
            } else {
                arms.ease(false, loop);
            }
            for (var round = 0; round < LIFT_ROUNDS && lifts != null && bottom != null; round++) {
                // A drawn gun's palm, moved by the easing, rises again where the gun turned clear of the floor as far as
                // it can still reaches under it, and the rise is eased over the keys around (the hand lifts early).
                var lifted = false;
                for (var k = 0; k < n - 1; k++) {
                    if (!lifts[k]) {
                        continue;
                    }
                    var frame = frames[k];
                    var gun = clear(arms, k, new Matrix3f(chests[k]).mul(rotation(frame, 28)));
                    var lift = floor - lowest(arms, k, gun);
                    if (lift > 0) {
                        var posed = arms.frame(k, Map.of());
                        var hand = posed.rotation("RightHand");
                        var palm = posed.point("RightHand").add(palmOffset("Right").mul(hand)).add(0, lift, 0);
                        reach(arms, k, false, posed.point("RightArm"), palm, hand,
                            chests[k].transform(scaled(frame, 8)), chests[k].transform(scaled(frame, 11)), null, floor,
                            scratch);
                        lifted = true;
                    }
                }
                if (!lifted) {
                    break;
                }
                arms.easeBetween(false);
            }
            var locator = new EndfieldLocomotion.Keys(target);
            var pinned = last == null ? null : last.get("RightHandLocator");
            for (var k = 0; k < n; k++) {
                var frame = frames[k];
                var posed = arms.frame(k, Map.of());
                var gun = new Matrix3f(chests[k]).mul(rotation(frame, 28));
                if (lifts != null && lifts[k] && k < n - 1) {
                    gun = clear(arms, k, gun);
                }
                var turn = k == n - 1 && pinned != null
                    ? HeldItems.Frame.local(target.bone("RightHandLocator").rest(), pinned)
                    : posed.rotation("RightHand").transpose().mul(gun);
                locator.rotation("RightHandLocator", times[k], turn);
                var held = arms.frame(k, Map.of("RightHandLocator", arms.key("RightHandLocator", turn)));
                var onGun = held.world("RightHandLocator").transformPosition(target.pivot("RightHandLocator")
                    .add(new Vector3f(anchor).mul(itemScale)).add(scaled(frame, 32)));
                var shoulder = posed.point("LeftArm");
                var reached = chests[k].transform(scaled(frame, 18));
                var hand = new Matrix3f(chests[k]).mul(rotation(frame, 24)).mul(restWorld("LeftHand"));
                var palm = above(new Vector3f(shoulder).add(reached).lerp(onGun, frame[35]), hand, "Left", floor);
                poles[0] = reach(arms, k, true, shoulder, palm, hand, reached, chests[k].transform(scaled(frame, 21)),
                    poles[0], floor, scratch);
            }
            if (last != null) {
                arms.pin(true, n - 1, last);
                arms.easeBetween(true);
            } else {
                arms.ease(true, loop);
            }
            arms.write(json, loop, last);
            if (pinned != null) {
                locator.spliceTo("RightHandLocator", times[n - 1], pinned);
                locator.raw("RightHandLocator", "rotation", times[n - 1], pinned);
            }
            var bones = json.getAsJsonObject("bones");
            var channels = bones.has("RightHandLocator") ? bones.getAsJsonObject("RightHandLocator") : new JsonObject();
            channels.add("rotation", locator.clip(seconds, loop).getAsJsonObject("bones")
                .getAsJsonObject("RightHandLocator").get("rotation"));
            bones.add("RightHandLocator", channels);
        }

        /**
         * A drawn gun (world rotation) at key k turned about the grip, up or down across its own length by the least
         * angle (2 degree steps, at most 90) that brings its lowest point ({@link #lowest}) above the floor; the least
         * deep one if none does. Unchanged without a floor or when it clears.
         */
        private Matrix3f clear(HumanMegaArms.GunArms arms, int k, Matrix3f gun) {
            if (bottom == null || lowest(arms, k, gun) >= floor) {
                return gun;
            }
            var muzzle = gun.transform(new Vector3f(0, -1, 0));
            var axis = new Vector3f(muzzle).cross(0, 1, 0);
            if (axis.lengthSquared() < 1e-6f) {
                axis.set(1, 0, 0);
            }
            axis.normalize();
            var best = gun;
            var bestLow = lowest(arms, k, gun);
            for (var degrees = 2; degrees <= 90; degrees += 2) {
                for (var sign : new int[] {1, -1}) {
                    var turned = new Matrix3f().rotation((float)Math.toRadians(sign * degrees), axis).mul(gun);
                    var low = lowest(arms, k, turned);
                    if (low >= floor) {
                        return turned;
                    }
                    if (low > bestLow) {
                        bestLow = low;
                        best = turned;
                    }
                }
            }
            return best;
        }

        /** A palm raised until it and the fingers past it (as far again as from the wrist, 0.8) clear the floor. */
        private Vector3f above(Vector3f palm, Matrix3f hand, String side, float floor) {
            var tip = palmOffset(side).mul(hand).mul(0.8f).add(palm);
            return palm.add(0, Math.max(0f, floor - Math.min(palm.y, tip.y)), 0);
        }

        /**
         * One arm at key k: the palm reached with the hand turned so and the elbow toward {@link #swivel}'s side, within
         * the limits, then once more from the wrist the fitted hand gives (a clamped wrist turn moves the palm and the
         * fingers, which stay above the floor). The source's palm and elbow are from its shoulder; returns the pole,
         * the next key's fallback.
         */
        private Vector3f reach(HumanMegaArms.GunArms arms, int k, boolean left, Vector3f shoulder, Vector3f palm,
            Matrix3f hand, Vector3f sourcePalm, Vector3f sourceElbow, @Nullable Vector3f previous, float floor,
            EndfieldLocomotion.Keys scratch) {
            var side = left ? "Left" : "Right";
            var parent = arms.frame(k, Map.of()).rotation(target.bone(side + "Arm").parent());
            var turned = hand;
            Vector3f pole = null;
            for (var pass = 0; pass < 2; pass++) {
                var wrist = above(new Vector3f(palm), turned, side, floor).sub(palmOffset(side).mul(turned));
                pole = swivel(sourcePalm, sourceElbow, new Vector3f(wrist).sub(shoulder), previous);
                var upper = new Matrix3f();
                var lower = EndfieldLocomotion.limb(target, scratch, 0f, side + "Arm", side + "ForeArm", side + "Hand",
                    new Vector3f(1, 0, 0), shoulder, wrist, pole, parent, upper);
                arms.fit(left, k, upper, lower, turned);
                turned = arms.frame(k, Map.of()).rotation(side + "Hand");
            }
            return pole;
        }

        /**
         * Where an elbow bends toward from its shoulder: the source elbow's offset from the source's shoulder-palm line,
         * turned as that line turns onto this arm's shoulder-wrist line (the palm may go elsewhere, the TACZ anchor);
         * previous (the key before's) where the source arm is about straight.
         */
        private static Vector3f swivel(Vector3f sourcePalm, Vector3f sourceElbow, Vector3f reach,
            @Nullable Vector3f previous) {
            var axis = new Vector3f(sourcePalm).normalize();
            var offset = new Vector3f(sourceElbow).sub(new Vector3f(axis).mul(sourceElbow.dot(axis)));
            if (!axis.isFinite() || offset.length() < 0.05f * sourceElbow.length()) {
                return previous != null ? previous : new Vector3f(sourceElbow);
            }
            return new Quaternionf().rotationTo(axis, new Vector3f(reach).normalize()).transform(offset);
        }

        /** The world height of the gun's lowest point ({@link #BOTTOM}) in the right hand as fitted at key k. */
        private float lowest(HumanMegaArms.GunArms arms, int k, Matrix3f gun) {
            if (bottom == null) {
                return Float.POSITIVE_INFINITY;
            }
            var turn = arms.frame(k, Map.of()).rotation("RightHand").transpose().mul(gun);
            var locator = arms.frame(k, Map.of("RightHandLocator", arms.key("RightHandLocator", turn)))
                .world("RightHandLocator");
            var low = Float.POSITIVE_INFINITY;
            for (var point : bottom) {
                low = Math.min(low, locator.transformPosition(target.pivot("RightHandLocator")
                    .add(new Vector3f(point[0], point[1], point[2]).mul(itemScale))).y);
            }
            return low;
        }

        /** {@link #pull} for a HumanMega frame: its vectors in the chest's axes, the shoulders where the clip has them. */
        private Vector3f megaPull(float[] frame, Matrix3f chest, Vector3f right, Vector3f left) {
            var gun = new Matrix3f(chest).mul(rotation(frame, 28));
            var onGunOffset = new Vector3f(anchor).mul(itemScale).add(scaled(frame, 32)).mul(gun);
            var leftHand = new Matrix3f(chest).mul(rotation(frame, 24)).mul(restWorld("LeftHand"));
            var leftWrist = new Vector3f(right).add(chest.transform(scaled(frame, 8))).add(onGunOffset)
                .lerp(new Vector3f(left).add(chest.transform(scaled(frame, 18))), 1 - frame[35])
                .sub(palmOffset("Left").mul(leftHand));
            var gap = leftWrist.distance(left) - REACH * length("Left");
            return gap > 0 ? new Vector3f(left).sub(leftWrist).normalize().mul(gap * frame[35]) : new Vector3f();
        }

        /**
         * The chest a HumanMega gun frame hangs from: the clip's chest (its turn from rest) turned about its own
         * sideways axis by the pitch the source's chest (its turn from the source's rest) has over it, so the gun points
         * up or down as the source points it (the source lies propped some 10 degrees higher than the prone clips) while
         * the arms keep the clip's twist and lean.
         */
        private static Matrix3f aimChest(Matrix3f chest, Matrix3f source) {
            var side = new Vector3f(1, 0, 0).mul(chest).normalize();
            var spine = new Vector3f(0, 1, 0).mul(chest);
            var wanted = new Vector3f(0, 1, 0).mul(source);
            spine.sub(new Vector3f(side).mul(spine.dot(side)));
            wanted.sub(new Vector3f(side).mul(wanted.dot(side)));
            if (spine.lengthSquared() < 1e-8f || wanted.lengthSquared() < 1e-8f) {
                return chest;
            }
            spine.normalize();
            wanted.normalize();
            var angle = (float)Math.atan2(new Vector3f(spine).cross(wanted).dot(side), spine.dot(wanted));
            return new Matrix3f().rotation(angle, side).mul(chest);
        }

        /** Quaternion slots of a frame (chest, head, right hand, left hand, gun). */
        private static final int[] QUATERNIONS = {0, 4, 14, 24, 28};

        /** The source frame at seconds at (a loop wraps over its frames), quaternions blended on one hemisphere. */
        private static float[] megaSample(MegaClip clip, float at) {
            var frames = clip.frames;
            var n = frames.length;
            float position;
            int i;
            int j;
            if (clip.loop) {
                position = at / clip.seconds * n;
                position -= (float)Math.floor(position / n) * n;
                i = Math.min((int)position, n - 1);
                j = (i + 1) % n;
            } else {
                position = Math.max(0f, Math.min(at / clip.seconds * (n - 1), n - 1));
                i = Math.min((int)position, n - 2);
                j = i + 1;
            }
            var share = position - i;
            var a = frames[i];
            var b = frames[j].clone();
            for (var q : QUATERNIONS) {
                if (a[q] * b[q] + a[q + 1] * b[q + 1] + a[q + 2] * b[q + 2] + a[q + 3] * b[q + 3] < 0) {
                    for (var c = 0; c < 4; c++) {
                        b[q + c] = -b[q + c];
                    }
                }
            }
            var out = new float[a.length];
            for (var m = 0; m < a.length; m++) {
                out[m] = a[m] + (b[m] - a[m]) * share;
            }
            return out;
        }
    }
}
