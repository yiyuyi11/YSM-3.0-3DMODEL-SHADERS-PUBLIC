package loco;

import com.elfmcys.ysm.client.animation.loco.LocoDriver;
import com.elfmcys.ysm.client.animation.loco.LocoStateMachine;
import com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.FloatExpression;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.geckolib3.core.builder.LoopType;
import com.elfmcys.ysm.geckolib3.core.controller.CodedAnimationController;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.keyframe.BoneAnimation;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrame;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrameProcessor;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.EasingType;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.RawBoneKeyFrame;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneTopLevelSnapshot;
import com.elfmcys.ysm.geckolib3.core.util.MathUtil;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import java.io.DataOutputStream;
import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Loco harness: drives YSM's real main controller offline at 20 ticks and 60 frames per second through scripted
 * movement, and writes every frame's bone pose.
 *
 * <p>Mode rev28 runs v18's own CodedAnimationController (classpath without the patched classes) with the REV 28 main
 * predicate's choice of clip; the other modes run the patched controller, LocoPlayback, and the patched predicate's
 * default branch (LocoDriver, LocoStateMachine) with the main set: mode tacpass with TACZ's main channel passed through
 * as before the gun set (REVISION 29 to 33), mode loco with it through the gun set's driver and the sprint hold
 * following the legs, mode nofollow the same without the following. The predicate is emulated (AnimationRegister's
 * rules for the states used here, TacCompatInner's for TACZ's main and hold channels); movement follows Minecraft's
 * ground physics (push 0.098 / 0.1274 per tick, friction 0.546, air 0.02 and 0.91, gravity 0.08, jump 0.42); a remote
 * player is seen through position packets every 2 ticks interpolated over 3 ticks. Keyframes are YSM's own
 * (RawBoneKeyFrame, BoneKeyFrameProcessor) built from the clip JSON the way the pojo parser reads it; the per-bone
 * accumulation is AnimationProcessor.tickAnimation's for the controllers.
 *
 * <p>Usage: LocoSim rev28|tacpass|loco|nofollow &lt;model dir (main.json, model.json)&gt; &lt;out dir&gt; [--no-loco]
 * [scenario...] Writes &lt;scenario&gt;.&lt;mode&gt;[.noloco].bin (float32 frames x bones x 9: rotation incl. rest
 * (radians), position (pixels), scale) and .json (bones, per frame: time, ticks, body forward position and height
 * (blocks), limb swing, predicate state, controller state, the legs' and the hold controller's clip and phase).
 */
public final class LocoSim {
    /** Render frames per second (-Dloco.fps=240 to check that a metric is not a sampling artefact). */
    private static final float FPS = Float.parseFloat(System.getProperty("loco.fps", "60"));

    // ---- scenarios -----------------------------------------------------------------------------------------------

    /** One stretch of input: seconds, forward (1, 0, -1), sprint, jump (on its first tick), crouch, a state flag. */
    record Step(double seconds, int forward, boolean sprint, boolean jump, boolean sneak, String flag) {
    }

    static Step idle(double s) {
        return new Step(s, 0, false, false, false, null);
    }

    static Step walk(double s) {
        return new Step(s, 1, false, false, false, null);
    }

    static Step run(double s) {
        return new Step(s, 1, true, false, false, null);
    }

    static Step flag(double s, int forward, boolean sprint, String flag) {
        return new Step(s, forward, sprint, false, false, flag);
    }

    /** gun: the class of the TACZ gun held in every step (TACZ's main and hold channels), or null. */
    record Scenario(String name, boolean remote, double wall, double stepAt, String gun, List<Step> steps) {
    }

    static final Map<String, Scenario> SCENARIOS = new LinkedHashMap<>();

    static void add(String name, boolean remote, double wall, double stepAt, Step... steps) {
        SCENARIOS.put(name, new Scenario(name, remote, wall, stepAt, null, List.of(steps)));
    }

    /** A scenario with a gun of the class in the main hand throughout. */
    static void gun(String name, String gunClass, Step... steps) {
        var armed = new ArrayList<Step>();
        for (var s : steps) {
            armed.add(new Step(s.seconds, s.forward, s.sprint, s.jump, s.sneak, "gun"));
        }
        SCENARIOS.put(name, new Scenario(name, false, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, gunClass,
            List.copyOf(armed)));
    }

    static {
        var inf = Double.POSITIVE_INFINITY;
        add("rest_walk_stop", false, inf, inf, idle(1), walk(3), idle(2.5));
        add("rest_run_stop", false, inf, inf, idle(1), run(3), idle(2.5));
        add("run_walk_stop", false, inf, inf, idle(1), run(2), walk(1.5), idle(2.5));
        add("stop_restart", false, inf, inf, idle(1), walk(2), idle(0.15), walk(1.5), idle(2.5));
        add("tap", false, inf, inf, idle(1), walk(0.1), idle(2));
        add("sprint_stop", false, inf, inf, idle(1), run(2.35), idle(2.5));
        add("wall", false, 3.0, inf, idle(1), walk(2.5), idle(2));
        add("remote_walk", true, inf, inf, idle(1), walk(3), idle(2.5));
        add("remote_run", true, inf, inf, idle(1), run(3), idle(2.5));
        add("remote_restart", true, inf, inf, idle(1), walk(2), idle(0.15), walk(1.5), idle(2.5));
        add("step_down", false, inf, 4.0, idle(1), walk(3), idle(2));
        add("knockback", false, inf, inf, idle(1), flag(0.05, 0, false, "push"), idle(2));
        add("teleport", false, inf, inf, idle(1), walk(1.5), flag(0.05, 1, false, "teleport"), walk(1), idle(2));
        // Non-loco states (pose-equality with REV 28)
        add("eq_jump", false, inf, inf, idle(1), new Step(0.05, 0, false, true, false, null), idle(1.2),
            new Step(0.05, 0, false, true, false, null), idle(1.5));
        add("eq_sneak", false, inf, inf, idle(1), new Step(1, 0, false, false, true, null),
            new Step(1.5, 1, false, false, true, null), new Step(1.5, 0, false, false, true, null), idle(1.5));
        add("eq_swim", false, inf, inf, idle(1), flag(2, 0, false, "swim"), idle(1.5));
        add("eq_bfm", false, inf, inf, idle(1), flag(0.8, 0, false, "bfm_slide"), idle(0.5),
            flag(0.6, 0, false, "bfm_dive"), idle(1.5));
        // With a TACZ gun (main: tac:idle / tac:walk / tac:run legs; hold_mainhand: tac:hold:<class> / tac:run:<class>)
        for (var cls : new String[] {"rifle", "pistol"}) {
            gun("gun_walk_stop_" + cls, cls, idle(1), walk(3), idle(2.5));
            gun("gun_run_stop_" + cls, cls, idle(1), run(3), idle(2.5));
            gun("gun_restart_" + cls, cls, idle(1), walk(2), idle(0.15), walk(1.5), idle(2.5));
            gun("gun_run_restart_" + cls, cls, idle(1), run(2), idle(0.15), run(1.5), idle(2.5));
            gun("gun_tap_" + cls, cls, idle(1), walk(0.1), idle(2));
        }
        add("eq_walk_back", false, inf, inf, idle(1), new Step(2, -1, false, false, false, null), idle(2));
    }

    // ---- movement --------------------------------------------------------------------------------------------------

    /** Minecraft's movement along the body's facing (x) and height. */
    static final class Body {
        double x;
        double y;
        double vx;
        double vy;
        boolean onGround = true;
        boolean sprinting;
        boolean blocked;
        final double wall;
        final double stepAt;

        Body(double wall, double stepAt) {
            this.wall = wall;
            this.stepAt = stepAt;
        }

        double ground(double at) {
            return at >= stepAt ? -0.5 : 0;
        }

        void tick(Step in, boolean first) {
            if (Math.abs(vx) < 0.003) {
                vx = 0;
            }
            if ("teleport".equals(in.flag) && first) {
                x += 40;
            }
            if ("push".equals(in.flag) && first) {
                vx += 0.5;
            }
            // The step says whether the player sprints (run_walk_stop ends the sprint with W still held, as hunger or
            // using an item would); releasing W, a wall or crouching end it as in Minecraft.
            sprinting = in.sprint && in.forward > 0 && !blocked && !in.sneak;
            var wasOnGround = onGround;
            if (in.jump && first && onGround) {
                vy = 0.42;
                if (sprinting) {
                    vx += 0.2;
                }
            }
            var speed = wasOnGround ? (sprinting ? 0.13 : 0.1) : (sprinting ? 0.026 : 0.02);
            vx += speed * in.forward * 0.98 * (in.sneak ? 0.3 : 1);
            var nx = x + vx;
            blocked = false;
            if (nx > wall) {
                nx = wall;
                vx = 0;
                blocked = true;
            }
            var ny = y + vy;
            var floor = ground(nx);
            if (ny <= floor) {
                ny = floor;
                vy = 0;
                onGround = true;
            } else {
                onGround = false;
            }
            x = nx;
            y = ny;
            vx *= wasOnGround ? 0.546 : 0.91;
            vy = (vy - 0.08) * 0.98;
        }
    }

    /** What the client shows of the entity: the body itself (local) or its interpolated packets (remote). */
    static final class View {
        double x;
        double y;
        double xo;
        double yo;
        boolean onGround = true;
        boolean sprinting;
        double targetX;
        double targetY;
        int steps;
        float speed;
        float speedOld;
        double limbPosition;

        void local(Body body) {
            xo = x;
            yo = y;
            x = body.x;
            y = body.y;
            onGround = body.onGround;
            sprinting = body.sprinting;
        }

        void remote(Body body, int tick) {
            if (tick % 2 == 0) {
                targetX = body.x;
                targetY = body.y;
                steps = 3;
                onGround = body.onGround;
            }
            sprinting = body.sprinting;
            xo = x;
            yo = y;
            if (steps > 0) {
                x += (targetX - x) / steps;
                y += (targetY - y) / steps;
                steps--;
            }
        }

        /** LivingEntity.calculateEntityAnimation: limb swing from this tick's horizontal travel. */
        void animate() {
            var target = (float)Math.min(Math.abs(x - xo) * 4, 1);
            speedOld = speed;
            speed += (target - speed) * 0.4f;
            limbPosition += speed;
        }
    }

    // ---- model -----------------------------------------------------------------------------------------------------

    static final class SimEntity extends AnimatableEntity<Object> {
        final Map<String, Animation> clips;

        SimEntity(Map<String, Animation> clips) {
            this.clips = clips;
        }

        @Override
        public Animation getAnimation(String name) {
            return clips.get(name);
        }
    }

    static int molang;

    static Map<String, Animation> clips(JsonObject file, boolean withLoco) {
        var result = new HashMap<String, Animation>();
        for (var entry : file.getAsJsonObject("animations").entrySet()) {
            if (!withLoco && (entry.getKey().startsWith("loco:") || entry.getKey().startsWith("tac:loco:"))) {
                continue;
            }
            result.put(entry.getKey(), clip(entry.getKey(), entry.getValue().getAsJsonObject()));
        }
        return result;
    }

    /** As YSM reads a clip: pojo Animation / BoneKeyFrameList, BakedAnimationMapper, BoneKeyFrameProcessor. */
    static Animation clip(String name, JsonObject json) {
        var bones = new ArrayList<BoneAnimation>();
        var last = 0f;
        var bonesJson = json.getAsJsonObject("bones");
        if (bonesJson != null) {
            for (var entry : bonesJson.entrySet()) {
                var channels = entry.getValue().getAsJsonObject();
                var raws = new ArrayList<List<RawBoneKeyFrame>>();
                for (var channel : new String[] {"rotation", "position", "scale"}) {
                    var list = raws(channels.get(channel));
                    raws.add(list);
                    if (!list.isEmpty()) {
                        last = Math.max(last, (float)list.get(list.size() - 1).startTick);
                    }
                }
                bones.add(new BoneAnimation(entry.getKey(), frames(raws.get(0), true), frames(raws.get(1), false),
                    frames(raws.get(2), false)));
            }
        }
        var length = json.has("animation_length") ? json.get("animation_length").getAsFloat() * 20 : last;
        return new Animation(name, length, LoopType.fromJson(json.get("loop")), null, bones, List.of(), List.of());
    }

    static List<BoneKeyFrame> frames(List<RawBoneKeyFrame> raws, boolean rotation) {
        return raws.isEmpty() ? List.of() : BoneKeyFrameProcessor.process(raws, rotation);
    }

    static List<RawBoneKeyFrame> raws(JsonElement json) {
        var result = new ArrayList<RawBoneKeyFrame>();
        if (json == null || json.isJsonNull()) {
            return result;
        }
        if (json.isJsonArray() || json.isJsonPrimitive()) {
            result.add(raw(0, json, null, EasingType.LINEAR));
            return result;
        }
        for (var entry : json.getAsJsonObject().entrySet()) {
            var tick = Float.parseFloat(entry.getKey()) * 20;
            var value = entry.getValue();
            if (value.isJsonArray() || value.isJsonPrimitive()) {
                result.add(raw(tick, value, null, EasingType.LINEAR));
                continue;
            }
            var object = value.getAsJsonObject();
            if (object.has("vector")) {
                result.add(raw(tick, object.get("vector"), null, EasingType.fromJson(object.get("easing"))));
                continue;
            }
            var pre = object.get("pre");
            var post = object.get("post");
            var hasPre = pre != null && !pre.isJsonNull();
            var hasPost = post != null && !post.isJsonNull();
            result.add(raw(tick, hasPre ? pre : post, hasPre && hasPost ? post : null,
                EasingType.fromJson(object.get("lerp_mode"))));
        }
        result.sort((a, b) -> Double.compare(a.startTick, b.startTick));
        return result;
    }

    static RawBoneKeyFrame raw(float tick, JsonElement pre, JsonElement post, EasingType easing) {
        var raw = new RawBoneKeyFrame();
        raw.startTick = tick;
        raw.easingType = easing == EasingType.CATMULLROM ? EasingType.CATMULLROM : EasingType.LINEAR;
        var p = values(pre);
        raw.preXValue = p[0];
        raw.preYValue = p[1];
        raw.preZValue = p[2];
        raw.contiguous = post == null;
        if (post != null) {
            var q = values(post);
            raw.postXValue = q[0];
            raw.postYValue = q[1];
            raw.postZValue = q[2];
        }
        return raw;
    }

    static FloatExpression[] values(JsonElement json) {
        if (json.isJsonPrimitive()) {
            var v = value(json);
            return new FloatExpression[] {v, v, v};
        }
        var array = json.getAsJsonArray();
        var x = value(array.get(0));
        return array.size() >= 3 ? new FloatExpression[] {x, value(array.get(1)), value(array.get(2))}
            : new FloatExpression[] {x, x, x};
    }

    static FloatExpression value(JsonElement json) {
        var primitive = json.getAsJsonPrimitive();
        if (primitive.isNumber()) {
            return new FloatExpression.Literal(primitive.getAsFloat());
        }
        try {
            return new FloatExpression.Literal(Float.parseFloat(primitive.getAsString()));
        } catch (NumberFormatException e) {
            molang++;
            return new FloatExpression.Literal(0f);
        }
    }

    static List<BoneTopLevelSnapshot> bones(JsonArray bones, List<String> names) {
        var result = new ArrayList<BoneTopLevelSnapshot>();
        var attributes = new float[bones.size() * 14];
        for (var i = 0; i < bones.size(); i++) {
            var b = bones.get(i).getAsJsonObject();
            var pivot = b.getAsJsonArray("pivot");
            var rotate = b.getAsJsonArray("rotate");
            var proto = BoneProto.newBuilder().setName(b.get("name").getAsString())
                .addPivot(pivot.get(0).getAsFloat()).addPivot(pivot.get(1).getAsFloat()).addPivot(pivot.get(2).getAsFloat())
                .addRotate(rotate.get(0).getAsFloat()).addRotate(rotate.get(1).getAsFloat())
                .addRotate(rotate.get(2).getAsFloat());
            if (!b.get("parent").isJsonNull()) {
                proto.setParent(b.get("parent").getAsString());
            }
            names.add(b.get("name").getAsString());
            result.add(new BoneTopLevelSnapshot(new AnimatedGeoBone(new GeoBone(proto.build(), null), attributes, i)));
        }
        return result;
    }

    // ---- one run ---------------------------------------------------------------------------------------------------

    static final class Run implements IAnimationPredicate<SimEntity> {
        /** The default branch through LocoDriver (REVISION 29 on): every mode but rev28. */
        final boolean loco;
        /** TACZ's main channel through the gun set's driver: modes loco and nofollow. */
        final boolean gunLoco;
        /** The sprint hold clip follows the legs' loop (off in mode nofollow, to measure what it corrects). */
        final boolean follow;
        final Scenario scenario;
        final SimEntity entity;
        final Body body;
        final View view = new View();
        final LocoDriver driver;
        final LocoDriver gunDriver;
        final Hold hold = new Hold();
        Step step;
        int tick;
        float partial;
        String chosen = "";

        Run(String mode, Scenario scenario, SimEntity entity) {
            this.loco = !mode.equals("rev28");
            this.gunLoco = mode.equals("loco") || mode.equals("nofollow");
            this.follow = !mode.equals("nofollow");
            this.scenario = scenario;
            this.entity = entity;
            this.body = new Body(scenario.wall, scenario.stepAt);
            this.driver = loco ? new LocoDriver() : null;
            // TacCompatInner.playGunMainAnimation: tac:<state> where the model has it, else the state.
            this.gunDriver = gunLoco ? new LocoDriver("tac:", (event, name, loop) -> IAnimationPredicate.playAnimation(
                event, event.getAnimatableEntity().getAnimation("tac:" + name) != null ? "tac:" + name : name, loop))
                : null;
        }

        /** TacCompatInner.playGunHoldAnimation for the scenario's gun (never aiming): sprint or hold. */
        final class Hold implements IAnimationPredicate<SimEntity> {
            String chosen = "";

            @Override
            public PlayState test(AnimationEvent<SimEntity> event) {
                if (!"gun".equals(step.flag) || scenario.gun == null) {
                    chosen = "";
                    return PlayState.STOP;
                }
                var name = (view.onGround && view.sprinting ? "tac:run:" : "tac:hold:") + scenario.gun;
                chosen = name;
                if (gunLoco && follow && gunDriver.runLooping(tick)) {
                    // TACZCompat.playGunHoldAnimation with the gun legs looping: the request follows their phase.
                    var controller = event.getCodedController();
                    controller.setLocoFollower(gunDriver);
                    try {
                        return IAnimationPredicate.playAnimation(event, name, LoopType.LOOP);
                    } finally {
                        controller.setLocoFollower(null);
                    }
                }
                return IAnimationPredicate.playAnimation(event, name, LoopType.LOOP);
            }
        }

        void sample(LocoStateMachine.Tick sample, double dx, boolean backward) {
            sample.tick = tick;
            sample.dx = dx;
            sample.dy = view.y - view.yo;
            sample.dz = 0;
            sample.onGround = view.onGround;
            sample.sprinting = view.sprinting;
            sample.intent = scenario.remote ? -1 : step.forward != 0 ? 1 : 0;
            sample.backward = backward;
        }

        float limb() {
            return view.speedOld + (view.speed - view.speedOld) * partial;
        }

        /** The REV 28 predicate's choice (AnimationRegister) for the states the scenarios use. */
        @Override
        public PlayState test(AnimationEvent<SimEntity> event) {
            String name;
            var loop = LoopType.LOOP;
            var limb = limb();
            var dx = view.x - view.xo;
            var backward = dx < -1e-4;
            if ("swim".equals(step.flag)) {
                name = "swim";
            } else if ("bfm_dive".equals(step.flag)) {
                name = "bfm:dive";
                loop = LoopType.HOLD_ON_LAST_FRAME;
            } else if ("bfm_slide".equals(step.flag)) {
                name = "bfm:slide";
            } else if (!view.onGround) {
                name = "jump";
            } else if (step.sneak) {
                name = limb > 0.05f && backward && entity.getAnimation("sneak_back") != null ? "sneak_back"
                    : limb > 0.05f ? "sneak" : "sneaking";
            } else if (view.sprinting) {
                name = "run";
            } else if (limb > 0.05f && backward && entity.getAnimation("walk_back") != null) {
                name = "walk_back";
            } else if (limb > 0.05f) {
                name = "walk";
            } else {
                name = "idle";
            }
            chosen = name;
            if ("gun".equals(step.flag)) {
                if (gunLoco && gunDriver.available(event)) {
                    sample(gunDriver.tick(), dx, backward);
                    return gunDriver.play(event, name, loop);
                }
                // TACZ's branch: tac:<state> where the model has it, never the default branch.
                var gun = entity.getAnimation("tac:" + name) != null ? "tac:" + name : name;
                chosen = gun;
                return IAnimationPredicate.playAnimation(event, gun, loop);
            }
            if (loco && driver.available(event)) {
                sample(driver.tick(), dx, backward);
                return driver.play(event, name, loop);
            }
            return IAnimationPredicate.playAnimation(event, name, loop);
        }
    }

    public static void main(String[] args) throws Exception {
        var mode = args[0];
        if (!List.of("rev28", "tacpass", "loco", "nofollow").contains(mode)) {
            throw new IllegalArgumentException("mode: rev28, tacpass, loco or nofollow, not " + mode);
        }
        var dir = Path.of(args[1]);
        var out = Path.of(args[2]);
        Files.createDirectories(out);
        var withLoco = true;
        var wanted = new ArrayList<String>();
        for (var i = 3; i < args.length; i++) {
            if (args[i].equals("--no-loco")) {
                withLoco = false;
            } else {
                wanted.add(args[i]);
            }
        }
        // numeric.py's copy (Molang baked for empty hands) when present.
        var clipsFile = Files.exists(dir.resolve("main.num.json")) ? dir.resolve("main.num.json") : dir.resolve("main.json");
        var file = JsonParser.parseString(Files.readString(clipsFile)).getAsJsonObject();
        var modelJson = JsonParser.parseString(Files.readString(dir.resolve("model.json"))).getAsJsonObject();
        for (var scenario : SCENARIOS.values()) {
            if (!wanted.isEmpty() && !wanted.contains(scenario.name)) {
                continue;
            }
            var clips = clips(file, withLoco);
            var names = new ArrayList<String>();
            var bones = bones(modelJson.getAsJsonArray("bones"), names);
            run(mode, scenario, clips, bones, names, out.resolve(scenario.name + "." + mode + (withLoco ? "" : ".noloco")));
        }
        if (molang > 0) {
            System.out.println("note: " + molang + " Molang key values read as 0");
        }
    }

    static void run(String mode, Scenario scenario, Map<String, Animation> clips, List<BoneTopLevelSnapshot> bones,
        List<String> names, Path out) throws Exception {
        var entity = new SimEntity(clips);
        var sim = new Run(mode, scenario, entity);
        var controller = new CodedAnimationController<SimEntity>(entity, "player.main", 0.1f, sim);
        var holdController = new CodedAnimationController<SimEntity>(entity, "player.hold_mainhand", 0.1f, sim.hold);
        var controllers = List.of(controller, holdController);
        for (var c : controllers) {
            c.updateModel(bones, new Object2ReferenceOpenHashMap<>(), name -> null);
        }
        // The stub's no-argument constructor (javac sees v18's inner class through the controllers' class files).
        var evaluation = (EntityExpressionRuntime.Evaluation)Class.forName(
            "com.elfmcys.ysm.expression.aot.EntityExpressionRuntime$Evaluation").getDeclaredConstructor().newInstance();
        var active = new ArrayList<BoneTopLevelSnapshot>();

        var total = 0.0;
        for (var s : scenario.steps) {
            total += s.seconds;
        }
        var frames = (int)Math.round(total * FPS);
        // Only bones some clip moves: every other bone keeps its rest pose (no other controllers run here).
        var animated = new java.util.HashSet<String>();
        for (var clip : clips.values()) {
            for (var bone : clip.boneAnimations) {
                animated.add(bone.boneName);
            }
        }
        var written = new ArrayList<BoneTopLevelSnapshot>();
        var writtenNames = new ArrayList<String>();
        for (var i = 0; i < names.size(); i++) {
            if (animated.contains(names.get(i))) {
                written.add(bones.get(i));
                writtenNames.add(names.get(i));
            }
        }
        var meta = new StringBuilder("{\"scenario\":\"").append(scenario.name).append("\",\"mode\":\"").append(mode)
            .append("\",\"remote\":").append(scenario.remote).append(",\"fps\":").append(FPS).append(",\"bones\":[");
        for (var i = 0; i < writtenNames.size(); i++) {
            meta.append(i == 0 ? "\"" : ",\"").append(writtenNames.get(i)).append('"');
        }
        meta.append("],\"steps\":[");
        var at = 0.0;
        for (var i = 0; i < scenario.steps.size(); i++) {
            var s = scenario.steps.get(i);
            meta.append(i == 0 ? "" : ",").append(String.format(Locale.ROOT, "[%.4f,%d,%b,\"%s\"]", at, s.forward,
                s.sprint, s.flag == null ? "" : s.flag));
            at += s.seconds;
        }
        meta.append("],\"frames\":[");
        try (var bin = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(out + ".bin")))) {
            var nextTick = 1;
            var stepIndex = 0;
            var stepEnd = scenario.steps.get(0).seconds * 20;
            var stepStart = 0;
            sim.step = scenario.steps.get(0);
            for (var f = 0; f < frames; f++) {
                var r = f / (FPS / 20f);
                while (nextTick <= Math.floor(r)) {
                    while (nextTick > stepEnd + 1e-6 && stepIndex + 1 < scenario.steps.size()) {
                        stepIndex++;
                        sim.step = scenario.steps.get(stepIndex);
                        stepStart = nextTick;
                        stepEnd += sim.step.seconds * 20;
                    }
                    sim.body.tick(sim.step, nextTick == stepStart || stepIndex == 0 && nextTick == 1);
                    if (scenario.remote) {
                        sim.view.remote(sim.body, nextTick);
                    } else {
                        sim.view.local(sim.body);
                    }
                    sim.view.animate();
                    nextTick++;
                }
                sim.tick = nextTick - 1;
                sim.partial = r - sim.tick;
                var event = new AnimationEvent<SimEntity>(entity, sim.tick, sim.partial);
                controller.process(event, evaluation, false);
                holdController.process(event, evaluation, false);
                apply(controllers, event.renderTicks, evaluation, active);
                for (var bone : written) {
                    var b = bone.bone;
                    bin.writeFloat(b.getRotationX());
                    bin.writeFloat(b.getRotationY());
                    bin.writeFloat(b.getRotationZ());
                    bin.writeFloat(b.getPositionX());
                    bin.writeFloat(b.getPositionY());
                    bin.writeFloat(b.getPositionZ());
                    bin.writeFloat(b.getScaleX());
                    bin.writeFloat(b.getScaleY());
                    bin.writeFloat(b.getScaleZ());
                }
                var x = sim.view.xo + (sim.view.x - sim.view.xo) * sim.partial;
                var y = sim.view.yo + (sim.view.y - sim.view.yo) * sim.partial;
                var legs = phase(controller, event.renderTicks);
                var arms = phase(holdController, event.renderTicks);
                meta.append(f == 0 ? "" : ",").append(String.format(Locale.ROOT,
                    "[%.5f,%.4f,%.6f,%.6f,%.4f,\"%s\",\"%s\",\"%s\",%.5f,\"%s\",%.5f,\"%s\"]", f / FPS, event.renderTicks, x,
                    y, sim.limb(), sim.chosen, controller.getStateName(), legs.name, legs.phase, arms.name, arms.phase,
                    holdController.getStateName()));
            }
        }
        meta.append("]}");
        Files.writeString(Path.of(out + ".json"), meta);
    }

    /** A controller's clip and its phase (cycles; -1 when none) at render time now, read through its fields. */
    record Phase(String name, float phase) {
    }

    static Phase phase(CodedAnimationController<?> controller, float now) {
        try {
            Object loco = null;
            try {
                var field = CodedAnimationController.class.getDeclaredField("loco");
                field.setAccessible(true);
                loco = field.get(controller);
            } catch (NoSuchFieldException v18) {
                // REVISION 28's controller has no loco playback.
            }
            if (loco != null && (boolean)get(loco, "playing") && get(loco, "clip") != null) {
                var clip = (Animation)get(loco, "clip");
                var t = (float)get(loco, "start") + (now - (float)get(loco, "origin")) * (float)get(loco, "rate");
                var length = clip.animationLength;
                t = (boolean)get(loco, "loop") ? (length > 0 ? ((t % length) + length) % length : 0)
                    : Math.max(0, Math.min(t, length));
                return new Phase((String)get(loco, "clipName"), length > 0 ? t / length : 0);
            }
            var field = CodedAnimationController.class.getDeclaredField("animationPlayer");
            field.setAccessible(true);
            var player = (com.elfmcys.ysm.geckolib3.core.controller.AnimationPlayer)field.get(controller);
            var anim = player.getCurrentAnim();
            if (anim == null) {
                return new Phase("", -1);
            }
            if (player.getState() != com.elfmcys.ysm.geckolib3.core.AnimationState.RUNNING) {
                return new Phase(anim.name, 0);
            }
            var length = anim.animationLength;
            var t = player.getAnimTicks(now);
            return new Phase(anim.name, length > 0 ? (t % length) / length : 0);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object get(Object target, String name) throws ReflectiveOperationException {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    /** AnimationProcessor.tickAnimation's accumulation for the controllers in order, then the bones' commit. */
    static void apply(List<CodedAnimationController<SimEntity>> controllers, float renderTicks,
        EntityExpressionRuntime.Evaluation evaluation, List<BoneTopLevelSnapshot> activeModelBones) {
        for (var controller : controllers) {
        controller.visitBoneAnimationQueues(boneAnimation -> {
            var snapshot = boneAnimation.getSnapshot();
            if (!snapshot.hasAnimation) {
                snapshot.hasAnimation = true;
                activeModelBones.add(snapshot);
            }
            boneAnimation.pollRotationPoint(evaluation).ifPresent(rot -> {
                if (!snapshot.isCurrentlyRunningRotationAnimation) {
                    snapshot.isCurrentlyRunningRotationAnimation = true;
                    snapshot.rotation.set(0, 0, 0);
                }
                snapshot.lastRotationUpdateTime = renderTicks;
                rot.applyRotation(snapshot.rotation, boneAnimation.getSnapshot().bone.getInitialRotation());
                snapshot.cachedPointData.set(snapshot.rotation);
            });
            boneAnimation.pollPositionPoint(evaluation).ifPresent(position -> {
                if (!snapshot.isCurrentlyRunningPositionAnimation) {
                    snapshot.isCurrentlyRunningPositionAnimation = true;
                    snapshot.position.set(0, 0, 0);
                }
                snapshot.lastPositionUpdateTime = renderTicks;
                position.apply(snapshot.position);
            });
            boneAnimation.pollScalePoint(evaluation).ifPresent(scale -> {
                if (!snapshot.isCurrentlyRunningScaleAnimation) {
                    snapshot.isCurrentlyRunningScaleAnimation = true;
                    snapshot.scale.set(1, 1, 1);
                }
                snapshot.lastScaleUpdateTime = renderTicks;
                scale.apply(snapshot.scale);
            });
        });
        }
        var resetSpeed = 3f;
        var iterator = activeModelBones.iterator();
        while (iterator.hasNext()) {
            var snapshot = iterator.next();
            var active = false;
            if (snapshot.isCurrentlyRunningRotationAnimation) {
                active = true;
                snapshot.isCurrentlyRunningRotationAnimation = false;
                snapshot.rotationOffset = null;
            } else {
                if (snapshot.rotationOffset == null) {
                    snapshot.rotationOffset = new org.joml.Vector3f(snapshot.rotation);
                }
                var progress = (renderTicks - snapshot.lastRotationUpdateTime) / resetSpeed;
                if (progress < 1f) {
                    active = true;
                    MathUtil.lerpRotationValues(progress, snapshot.rotationOffset, MathUtil.ZERO,
                        snapshot.bone.getInitialRotation(), snapshot.rotation);
                } else {
                    snapshot.rotation.set(MathUtil.ZERO);
                }
            }
            if (snapshot.isCurrentlyRunningPositionAnimation) {
                active = true;
                snapshot.isCurrentlyRunningPositionAnimation = false;
                snapshot.positionOffset = null;
            } else {
                if (snapshot.positionOffset == null) {
                    snapshot.positionOffset = new org.joml.Vector3f(snapshot.position);
                }
                var progress = (renderTicks - snapshot.lastPositionUpdateTime) / resetSpeed;
                if (progress < 1f) {
                    active = true;
                    MathUtil.lerpValues(progress, snapshot.positionOffset, MathUtil.ZERO, snapshot.position);
                } else {
                    snapshot.position.set(0, 0, 0);
                }
            }
            if (snapshot.isCurrentlyRunningScaleAnimation) {
                active = true;
                snapshot.isCurrentlyRunningScaleAnimation = false;
                snapshot.scaleOffset = null;
            } else {
                if (snapshot.scaleOffset == null) {
                    snapshot.scaleOffset = new org.joml.Vector3f(snapshot.scale);
                }
                var progress = (renderTicks - snapshot.lastScaleUpdateTime) / resetSpeed;
                if (progress < 1f) {
                    active = true;
                    MathUtil.lerpValues(progress, snapshot.scaleOffset, MathUtil.ONE, snapshot.scale);
                } else {
                    snapshot.scale.set(1, 1, 1);
                }
            }
            snapshot.commit();
            if (!active) {
                snapshot.hasAnimation = false;
                iterator.remove();
            }
        }
    }
}
