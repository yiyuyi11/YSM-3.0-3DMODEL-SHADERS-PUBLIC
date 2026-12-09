package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.joml.Vector3f;

/**
 * The face of an imported humanoid, the way Arknights: Endfield runs it: the eyes look along the head with small idle
 * saccades and the odd glance aside, and only meet the camera on occasion; the lids blink every few seconds, now and
 * then twice, and follow the gaze down; brows and mouth drift a little; and the face reacts to the game state.
 *
 * <p>
 * One parallel layer ({@link #LAYER}) drives every face channel. A driver channel on Head (rotation, adding 0) runs a
 * Molang program each frame that keeps its state in {@code v.fe_*}: time since the last frame, when the player last
 * attacked or was hit, since when she stands still, when she left and met the ground. Pseudo-random timing hashes
 * time buckets ({@code frac(|sin(n)| * 43758.5453)}): a blink once in every 3.6 s bucket at a hashed offset, so blinks
 * come 1.4 to 5.9 s apart, at the game's pace (shut in 35 ms, open again at 320 ms), a fifth of them doubled, one in
 * eight slow, one in ten half; a micro-saccade every 0.85 s; in two of five 2.9 s buckets a glance 5 to 8.5 degrees
 * aside held for 0.7 to 1.6 s. The gaze rests a little below the head's line and never follows the view: the view
 * direction (ysm.head_yaw and head_pitch, which the native renderer already gives the Head) only makes the eyes lead a
 * turn for a moment. Standing still with nothing else going on, she looks straight along the head - at the camera in
 * front view - 3 to 5 s after stopping, then away, and later on in half of the 10 s windows for about two seconds;
 * never while moving, attacking, eating, hurt or asleep. Every weight eases toward its target by the frame time, and
 * the gaze jumps like a saccade (40 ms), so the layer is stable at any frame rate.
 *
 * <p>
 * State expressions, highest priority first: dead (eyes closed, mouth slack), asleep (eyes closed), hurt (wince: brows
 * knit and down, eyes squeezed, teeth clenched; 0.3 s past the hurt time, then fading), eating (chewing, eyes eased),
 * attacking (focus, two faces taken in turn swing by swing) or aiming (fight stance), for 1.2 s after the last swing,
 * low health (worried brows, heavy lids, mouth corners down; with sprinting as well), sprinting (effort, panting), a
 * jump's takeoff (0.4 s of effort, teeth set), the air after 0.35 s off the ground (eyes wide, mouth a little open),
 * landing after half a second or more of it (a squeeze for 0.3 s, harder the longer the fall), sneaking (serious,
 * lips closed), under water (lips pressed, a squint), flying or gliding (thrilled), the look at the camera (a soft
 * smile) and, calm (standing a while; walking at half strength), one of three moods per 7 s or none: relaxed,
 * confident, a soft smile.
 *
 * <p>
 * Bone-rigged faces with Endfield's facial joints get bone poses: lid ring joints eye{Lf,Rt}01-08 (01-05 upper, inner
 * corner to outer; 06-08 lower), brows brow*01-05 with the crease lines browLine*01-03, the lip ring, jaw, teeth and
 * tongue, and the irises, which turn about the eyeball's centre so the eye whites stay in their sockets. On the 24
 * Endfield characters' own models the poses are the game's ({@link EndfieldFacePoses}: its skeletal face morph
 * controllers, {@link #GAME}); on other models with that rig they are sculpted: offsets scale with the lid opening
 * and the mouth width, closed lids meet a fifth of the way up the opening and stay in front of the iris, brows slide
 * along the forehead's slope. Faces with VRM-preset blend shapes (the MMD standard morphs) get the same signals as
 * expression weights: the blink driver bone ({@link HumanoidImport#BLINK_BONE}, closed at scale 0) and {@code
 * expression.<preset>} driver bones (weight on X), except presets that swap parts of the face out
 * ({@link HumanoidImport#swapExpressions}: Girls' Frontline 2's なごみ pushes the eyes and lashes 1.7 to 3.9 cm into
 * the head for an emotion card), which only work whole: at the relaxed mood's 0.2 to 0.5 the lashes sank behind the
 * lids. Other models with eye bones get the gaze on those bones.
 */
final class FaceLayer {
    /** The parallel layer that drives the face. */
    static final String LAYER = "parallel3";
    /** Lid and brow offsets are fractions of the lid opening (upper 03 to lower 07), mouth offsets of its width. */
    private static final String[] SIDES = {"Lf", "Rt"};
    /** Upper lid joints over the lower ones they close onto. */
    private static final int[][] LID_PAIRS = {{2, 8}, {3, 7}, {4, 6}};
    /** Brow joints 01 (inner) to 05 (outer), as fractions of the lid opening: raised, knit, worried, lowered. */
    private static final float[] BROW_RAISE = {0.133f, 0.152f, 0.161f, 0.142f, 0.114f};
    private static final float[] BROW_KNIT = {-0.142f, -0.114f, -0.066f, -0.028f, -0.009f};
    private static final float BROW_KNIT_INWARD = 0.066f;
    private static final float[] BROW_WORRY = {0.152f, 0.114f, 0.038f, -0.028f, -0.057f};
    private static final float[] BROW_LOWER = {-0.095f, -0.095f, -0.085f, -0.076f, -0.066f};
    /** The forehead leans back above the brows: a brow moving up comes forward this much (pixels per pixel). */
    private static final float FOREHEAD_SLOPE = 0.45f;
    /** Mouth fully open (chewing peak): the lower lip drops this share of the mouth's width. */
    private static final float MOUTH_OPEN = 0.24f;
    /**
     * Scale of a joint a game controller parks away (EndfieldFacePoses' hidden joints: the closed mouth's line), so
     * its own vertices collapse onto its pivot. Never 0: the renderer skips a bone with a zero scale axis, and with it
     * every meshlet with a vertex weighted to it, which also took the face around the mouth.
     */
    private static final String HIDDEN_SCALE = "0.0001";

    /** Weights the driver computes, each a shape of the bone-rigged face. */
    private static final String UPPER = "v.fe_u", LOWER = "v.fe_l", RAISE = "v.fe_br", KNIT = "v.fe_bf",
        WORRY = "v.fe_bw", BROW_DOWN = "v.fe_bd", OPEN = "v.fe_mo", SMILE = "v.fe_ms", FROWN = "v.fe_mf",
        GRIMACE = "v.fe_mg", GAZE_PITCH = "v.fe_gx", GAZE_YAW = "v.fe_gy";

    /**
     * VRM presets (which the MMD readers map their standard morphs to) and their weights, in a fixed order (Map.of
     * iterates in a per-JVM random order, which made the generated JSON differ run to run). The blink preset is the
     * blink driver bone, closed by scale.
     */
    private static final List<Map.Entry<String, String>> PRESETS = List.of(
        Map.entry("happy", "0.5 * v.fe_wc + 0.35 * v.fe_i3 + 0.25 * v.fe_i2 + 0.3 * v.fe_wy"),
        Map.entry("relaxed", "0.6 * v.fe_ws + 0.5 * v.fe_i1 + 0.2 * v.fe_i2"),
        Map.entry("sad", "math.min(0.7 * v.fe_wh + 0.6 * v.fe_wl + v.fe_wd, 1)"),
        Map.entry("angry", "0.4 * v.fe_wa + 0.35 * v.fe_wj + 0.3 * v.fe_wk + 0.15 * v.fe_wn"),
        Map.entry("surprised", "0.4 * v.fe_wf"),
        Map.entry("ih", "0.7 * v.fe_wh + 0.4 * v.fe_wj + 0.35 * v.fe_wk"),
        Map.entry("aa", "math.clamp(v.fe_mo, 0, 1)"), Map.entry("oh", "0.5 * v.fe_wd + 0.3 * v.fe_wf"),
        Map.entry("lookUp", "math.max(-v.fe_gx, 0) / 6"), Map.entry("lookDown", "math.max(v.fe_gx, 0) / 7"),
        Map.entry("lookLeft", "math.max(-v.fe_gy, 0) / 9"), Map.entry("lookRight", "math.max(v.fe_gy, 0) / 9"));

    /**
     * The game's own faces on its characters' models ({@link EndfieldFacePoses}): per driver weight the controllers it
     * plays and their share. Closure (v.fe_c) is the game's blink controller (eye favour_a closes the lids); the
     * expressions are the game's gameplay ones where it has them (sprint, attack a / b, fightidle, pain) and its
     * dialog ones otherwise; jump, fall and landing faces, idle variants (relaxed, confident, soft smile), sneaking,
     * underwater and flying are mixes of them.
     */
    private static final List<Term> GAME = List.of(new Term("v.fe_c", "eye.favour_a", 1),
        new Term("v.fe_gs", "eye.happy_s", .5f), new Term("v.fe_gs", "eye.happysquint_a", .15f),
        new Term("v.fe_gs", "brow.happy_s", .7f), new Term("v.fe_gs", "mouth.happy_s", .8f),
        new Term("v.fe_wr", "eye.sprint_a", 1), new Term("v.fe_wr", "brow.sprint_a", 1),
        new Term("v.fe_gp", "mouth.sprint_a", 1),
        new Term("v.fe_ga", "eye.attack_a", 1), new Term("v.fe_ga", "brow.attack_a", 1),
        new Term("v.fe_ga", "mouth.attack_a", 1),
        new Term("v.fe_gb", "eye.attack_b", 1), new Term("v.fe_gb", "brow.attack_b", 1),
        new Term("v.fe_gb", "mouth.attack_b", 1),
        new Term("v.fe_gf", "eye.fightidle_a", 1), new Term("v.fe_gf", "brow.fightidle_a", 1),
        new Term("v.fe_gf", "mouth.fightidle_a", 1),
        new Term("v.fe_wh", "eye.pain_a", 1), new Term("v.fe_wh", "brow.pain_a", 1),
        new Term("v.fe_wh", "mouth.pain_a", 1),
        new Term("v.fe_wl", "eye.worried_a", 1), new Term("v.fe_wl", "brow.worried_a", 1),
        new Term("v.fe_wl", "mouth.worried_a", 1),
        new Term("v.fe_we", "eye.happy_s", .6f), new Term("v.fe_we", "brow.happy_s", .5f),
        new Term("v.fe_we", "mouth.happy_s", .3f), new Term("v.fe_gc", "mouth.a_normal", .55f),
        new Term("v.fe_ws", "brow.relax_a", .8f), new Term("v.fe_ws", "mouth.relax_a", .8f),
        new Term("v.fe_wd", "brow.sad_s", .7f), new Term("v.fe_wd", "mouth.sad_s", .5f),
        new Term("v.fe_wd", "mouth.a_sad", .15f),
        new Term("v.fe_wj", "eye.attack_b", .5f), new Term("v.fe_wj", "brow.attack_b", .6f),
        new Term("v.fe_wj", "mouth.e_angry", .5f),
        new Term("v.fe_wf", "eye.surprised_s", .6f), new Term("v.fe_wf", "brow.surprised_s", .6f),
        new Term("v.fe_wf", "mouth.o_surprised", .35f),
        new Term("v.fe_wk", "eye.pain_a", .5f), new Term("v.fe_wk", "brow.angry_s", .4f),
        new Term("v.fe_wk", "mouth.i_angry", .45f),
        new Term("v.fe_i1", "eye.relax_a", .7f), new Term("v.fe_i1", "brow.relax_a", .7f),
        new Term("v.fe_i1", "mouth.relax_a", .7f),
        new Term("v.fe_i2", "eye.happy_s", .4f), new Term("v.fe_i2", "brow.happy_s", .6f),
        new Term("v.fe_i2", "mouth.confidence_a", .75f),
        new Term("v.fe_i3", "eye.happysquint_a", .15f), new Term("v.fe_i3", "mouth.happy_s", .35f),
        new Term("v.fe_wn", "eye.serious_a", .7f), new Term("v.fe_wn", "brow.serious_a", .7f),
        new Term("v.fe_wn", "mouth.bizui_a", .6f),
        new Term("v.fe_ww", "eye.pain_a", .3f), new Term("v.fe_ww", "mouth.bizui_a", 1),
        new Term("v.fe_wg", "brow.surprised_s", .3f),
        new Term("v.fe_wy", "eye.surprised_s", .3f), new Term("v.fe_wy", "brow.happy_s", .5f),
        new Term("v.fe_wy", "mouth.happy_m", .5f));

    /** A controller's share in a driver weight's face. */
    private record Term(String weight, String control, float share) {
    }

    /**
     * The canonical hashes ({@link ImportMotionDefaults#canonicalHash}) of the face layers an earlier FaceLayer wrote
     * into the 24 shipped Endfield packs' static main.animation.json: RawModelAssembler puts today's layer in place of
     * one of these (never of a layer its author changed).
     */
    private static final Set<String> EARLIER = Set.of(
        "a57b1b0387c1ec65b131c07d734c5e58d9f230208e2729b85617cb860b4c632e",
        "acb0f6ced85b977c45e57c3a8e8e272521f152815c1a60c1714df30577ee671e",
        "f240fe1e69fb38929a9652e435232864dba17accea58cb5cffbbe587f46545ea",
        "dd6e3de69e803129d7bebee5e5325910fa25093bc9dd47efd1291bb9961ce0f6",
        "4957f2e8aa0d327d5b730da44439b1de88541528060d532d15d81fae77ca42d6",
        "5a5487a0701d249ba008769f3d1ab04875d656ad27ced8419c1871465ef71757",
        "23d0aee0ad4d2560d21ee5b87dc2b3a25050e993061ad29458aa1a7380a9a34a",
        "aac1eb3ea20e706ba16d3125a2d4558f3e2b708f5b663199559fcb53307097df",
        "3757a09c374af50bdbda22eaeafc87039f7f08dc7542ed7ceeb26ba6815e3757",
        "12f4ce1c68ce15adfe0490695634ecb666fe2944a63946d884864cf695059fdb",
        "f36dd6bf6aa57740af015cdc305fce54ddf8ad71fd512eea856aae41baadddb2",
        "fd8cd34df24a80f9dfdcedbc3fee290058d0450d09c042ff826453214264b181",
        "d21b22d762275cc02ef12b5011ac215e60ae67499e9529f3727e9cad5f0051db",
        "0577290f5987f7680c706590b1291752a4e6d359785feee12ec9e6c3702b7a40",
        "b3f7695d08e9003c36f2370cf70f8ddb8be53a99e8aa39bb7f2ca527b09bafbe",
        "8bbb7414a11f931e18933d204949441315da84e63ad9a2d62e0b71797d009b12",
        "f50001662b7b1418f4d8a00b635613c9b7308c71ddc2687e9ed041e0809672a6",
        "886dd85c5b7e8512d40d21b40d30bc6ca9eb33d5f18f917826e441d6f1d0522f",
        "6bd2ab58214c2b0599e48f8894872fd1c13778a9cabb23ae1174d26638bf59e7",
        "dc74770b2a49123437ad037db29c02ccb425ac55ae06e8cda492e80cc5fc27a8",
        "fa1c878122f38a5fbdd1f4225eb10e511c66fe7ebfd63218c7840300f086b58a",
        "288db3e7fa601f2dd605c55b0c8ee3291884ef1f3e77c30bc9041511582703ad",
        "09a3f5f24d5c2be4236e4a12c2367e113d0c8ed9063fa7cb58c04d37d110e732",
        "cf57421a3163143cf66587628bdf8a335783e809a3744e9bc676a713ea1b4439");

    /** Whether a shipped face layer is one an earlier FaceLayer made ({@link #EARLIER}). */
    static boolean earlier(com.google.gson.JsonElement clip) {
        return EARLIER.contains(ImportMotionDefaults.canonicalHash(clip));
    }

    /** Whether the character has at least half the controllers {@link #GAME} takes from a part ("eye.", ...). */
    private static boolean covered(EndfieldFacePoses.Poses poses, String part) {
        var wanted = new java.util.HashSet<String>();
        for (var term : GAME) {
            if (term.control().startsWith(part)) {
                wanted.add(term.control());
            }
        }
        var present = wanted.stream().filter(poses.controls()::containsKey).count();
        return present * 2 >= wanted.size();
    }

    private FaceLayer() {}

    /**
     * Adds the face layer unless the model brings its own. Without eye bones, Endfield facial joints or expressions
     * there is no face to drive.
     *
     * @param swaps expression driver bones that swap parts of the face out ({@link HumanoidImport#swapExpressions}),
     *     never driven here
     */
    static void addTo(JsonObject animations, Set<String> authored, Map<String, TaczRetarget.Bone> skeleton,
        Set<String> swaps) {
        if (authored.contains(LAYER)) {
            return;
        }
        var bones = new JsonObject();
        var rig = isEndfieldFace(skeleton);
        var game = rig ? EndfieldFacePoses.find(skeleton) : null;
        if (game != null) {
            addGame(bones, skeleton, game);
        } else if (rig) {
            addRig(bones, skeleton);
        } else {
            for (var eye : List.of("LeftEye", "RightEye")) {
                if (skeleton.containsKey(eye)) {
                    bones.add(eye, channel("rotation", GAZE_PITCH, GAZE_YAW, "0"));
                }
            }
        }
        if (skeleton.containsKey(HumanoidImport.BLINK_BONE)) {
            var closed = "1 - math.clamp(" + UPPER + ", 0, 1)";
            bones.add(HumanoidImport.BLINK_BONE, channel("scale", closed, closed, closed));
        }
        for (var preset : PRESETS) {
            var bone = HumanoidImport.EXPRESSION_BONE_PREFIX + preset.getKey();
            if (skeleton.containsKey(bone) && !swaps.contains(bone)) {
                bones.add(bone, channel("position", preset.getValue(), "0", "0"));
            }
        }
        if (bones.size() == 0) {
            return;
        }
        // The driver runs first; channels evaluated before it in a frame read the previous frame's values.
        var face = new JsonObject();
        face.add("Head", channel("rotation", driver(), "0", "0"));
        bones.entrySet().forEach(entry -> face.add(entry.getKey(), entry.getValue()));
        var animation = new JsonObject();
        animation.addProperty("loop", true);
        animation.add("bones", face);
        animations.add(LAYER, animation);
    }

    /** Endfield's facial rig: the lid rings and the irises under the eye bones, on both sides. */
    private static boolean isEndfieldFace(Map<String, TaczRetarget.Bone> skeleton) {
        for (var side : SIDES) {
            for (var i = 1; i <= 8; i++) {
                if (!skeleton.containsKey(lid(side, i))) {
                    return false;
                }
            }
            var iris = skeleton.get("face" + side + "IrisJoint");
            if (iris == null || iris.parent() == null || !skeleton.containsKey(iris.parent())) {
                return false;
            }
        }
        return true;
    }

    private static String lid(String side, int index) {
        return "eye" + side + "0" + index + "Joint";
    }

    /**
     * Channels of Endfield's facial joints. Shapes are model-space pixel offsets per weight, summed per joint into
     * linear Molang; position keyframes store X negated.
     */
    private static void addRig(JsonObject bones, Map<String, TaczRetarget.Bone> skeleton) {
        var shapes = new Shapes(skeleton);
        if (sculpt(shapes, true, true, true) && skeleton.containsKey("jawJoint")) {
            bones.add("jawJoint", channel("rotation", JAW_OPEN + " * " + OPEN, "0", "0"));
        }
        shapes.emit(bones);
        for (var side : SIDES) {
            var name = "face" + side + "IrisJoint";
            var gaze = gaze(skeleton, name, skeleton.get(skeleton.get(name).parent()).pivot());
            var channels = channel("rotation", GAZE_PITCH, GAZE_YAW, "0");
            channels.add("position", array(gaze));
            bones.add(name, channels);
        }
    }

    /** The jaw's turn (degrees, keyframe x) per unit of mouth opening in the sculpted shapes. */
    private static final float JAW_OPEN = 3.5f;

    /**
     * The sculpted shapes of the lids, the brows and the mouth (each when asked) into shapes; true when the mouth's
     * are there (the jaw then opens with it).
     */
    private static boolean sculpt(Shapes shapes, boolean lids, boolean brows, boolean mouth) {
        for (var side : SIDES) {
            var opening = shapes.y(lid(side, 3)) - shapes.y(lid(side, 7));
            // Lids: the upper ring closes 90% of the way onto the lower one, which rises a fifth, both kept in front of
            // the iris; the corners give a little and the crease line follows the upper lid.
            if (lids) {
                for (var pair : LID_PAIRS) {
                    var gap = shapes.y(lid(side, pair[0])) - shapes.y(lid(side, pair[1]));
                    shapes.add(lid(side, pair[0]), UPPER, 0, -0.9f * gap, -0.12f * opening);
                    shapes.add(lid(side, pair[1]), LOWER, 0, 0.2f * gap, -0.072f * opening);
                }
                shapes.add(lid(side, 1), UPPER, 0, -0.096f * opening, -0.036f * opening);
                shapes.add(lid(side, 5), UPPER, 0, -0.12f * opening, -0.036f * opening);
                for (var i = 1; i <= 3; i++) {
                    shapes.add("browLine" + side + "0" + i + "Joint", UPPER, 0, -0.25f * opening, 0);
                }
            }
            if (!brows) {
                continue;
            }
            // Brows slide along the forehead; the crease lines take part of the brow's rise. A fixed order: each
            // joint's offset sums its weights' terms in it.
            for (var entry : List.of(Map.entry(RAISE, BROW_RAISE), Map.entry(KNIT, BROW_KNIT),
                Map.entry(WORRY, BROW_WORRY), Map.entry(BROW_DOWN, BROW_LOWER))) {
                var rise = entry.getValue();
                for (var i = 0; i < 5; i++) {
                    var name = "brow" + side + "0" + (i + 1) + "Joint";
                    var inward = entry.getKey().equals(KNIT) ? BROW_KNIT_INWARD * (1 - i / 4f) * opening : 0;
                    var dy = rise[i] * opening;
                    shapes.add(name, entry.getKey(), shapes.inward(name, inward), dy, -FOREHEAD_SLOPE * dy);
                }
                for (var i = 0; i < 3; i++) {
                    var dy = 0.4f * rise[i * 2] * opening;
                    shapes.add("browLine" + side + "0" + (i + 1) + "Joint", entry.getKey(), 0, dy,
                        -FOREHEAD_SLOPE * dy);
                }
            }
        }
        var width = Math.abs(shapes.x("lipLup1Joint") - shapes.x("lipRup1Joint"));
        if (!mouth || width <= 0) {
            return false;
        }
        // Mouth: the lower lip and jaw drop, the upper lip lifts a little, the corners draw in.
        var open = MOUTH_OPEN * width;
        shapes.add("lipMdnJoint", OPEN, 0, -open, 0.15f * open);
        shapes.add("lipMupJoint", OPEN, 0, 0.12f * open, 0);
        shapes.add("faceMdToothDnJoint", OPEN, 0, -0.55f * open, 0.2f * open);
        shapes.add("TongueMd01Joint", OPEN, 0, -0.4f * open, 0.1f * open);
        shapes.add("TongueMd02Joint", OPEN, 0, -0.5f * open, 0.1f * open);
        shapes.add("faceMdJawDnJoint", OPEN, 0, -0.35f * open, 0);
        // The corner joints (up1 and dn1) share a pivot and move together.
        var lower = new float[] {0, 0.65f, 0.9f, 1f};
        var upper = new float[] {0, 0.06f, 0.1f, 0.12f};
        for (var lip : List.of("L", "R")) {
            for (var i = 1; i <= 4; i++) {
                var down = "lip" + lip + "dn" + i + "Joint";
                shapes.add(down, OPEN, 0, -open * lower[i - 1], 0.15f * open * lower[i - 1]);
                shapes.add("lip" + lip + "up" + i + "Joint", OPEN, 0, open * upper[i - 1], 0);
            }
            for (var corner : List.of("up1", "dn1")) {
                var name = "lip" + lip + corner + "Joint";
                shapes.add(name, OPEN, shapes.inward(name, 0.12f * open), -0.1f * open, 0);
            }
            // Corners (outward positive): a smile lifts and widens them, the cheeks rising with it; a frown drops
            // them; a grimace pulls them wide and bares the teeth.
            corners(shapes, lip, SMILE, 0.089f * width, 0.033f * width, 0, 0);
            corners(shapes, lip, FROWN, -0.078f * width, -0.011f * width, 0, 0);
            corners(shapes, lip, GRIMACE, -0.022f * width, 0.067f * width, 0.056f * width, -0.078f * width);
            var side = lip.equals("L") ? "Lf" : "Rt";
            shapes.add("face" + side + "CheekOtJoint", SMILE, 0, 0.045f * width, 0);
            shapes.add("face" + side + "CheekOtDnJoint", SMILE, 0, 0.036f * width, 0);
        }
        shapes.add("lipMupJoint", GRIMACE, 0, 0.056f * width, 0);
        shapes.add("lipMdnJoint", GRIMACE, 0, -0.078f * width, 0);
        return true;
    }

    /**
     * An iris's gaze position (x, y, z): irises turn about the eyeball's centre, the eye whites stay, so the iris joint
     * turns and moves by (R - I) r, r from the eyeball's centre to the iris's pivot, R the keyframe turn (model X and Y
     * negated, ZYX order).
     */
    private static String[] gaze(Map<String, TaczRetarget.Bone> skeleton, String name, Vector3f eye) {
        Vector3f iris = skeleton.get(name).pivot();
        float rx = iris.x - eye.x, ry = iris.y - eye.y, rz = iris.z - eye.z;
        // Constants in parentheses, so a negative one never follows a minus sign.
        var y1 = String.format(Locale.ROOT, "((%.4f) * math.cos(%s) + (%.4f) * math.sin(%s))", ry, GAZE_PITCH, rz,
            GAZE_PITCH);
        var z1 = String.format(Locale.ROOT, "((%.4f) * math.cos(%s) - (%.4f) * math.sin(%s))", rz, GAZE_PITCH,
            ry, GAZE_PITCH);
        var x = String.format(Locale.ROOT, "(%.4f) * (1 - math.cos(%s)) + %s * math.sin(%s)", rx, GAZE_YAW, z1,
            GAZE_YAW);
        var y = String.format(Locale.ROOT, "%s - (%.4f)", y1, ry);
        var z = String.format(Locale.ROOT, "(%.4f) * math.sin(%s) + %s * math.cos(%s) - (%.4f)", rx, GAZE_YAW, z1,
            GAZE_YAW, rz);
        return new String[] {x, y, z};
    }

    /**
     * Channels of the game's own faces ({@link #GAME}): per joint and channel axis the sum over the driver weights of
     * the weight times its controllers' changes (linear, as the game sums its controllers); the irises add the gaze
     * about the game's eyeball centres, a joint a controller parks away (the closed mouth's line) shrinks to nothing as
     * that weight rises. A part (lids, brows, mouth) whose controllers the character mostly lacks (karin and whiten
     * have only their gameplay ones, lastrite no brows; the lids also need the blink, the mouth the open "a") keeps the
     * sculpted shapes ({@link #sculpt}).
     */
    private static void addGame(JsonObject bones, Map<String, TaczRetarget.Bone> skeleton,
        EndfieldFacePoses.Poses poses) {
        var lids = poses.controls().containsKey("eye.favour_a") && covered(poses, "eye.");
        var brows = covered(poses, "brow.");
        var mouth = poses.controls().containsKey("mouth.a_normal") && covered(poses, "mouth.");
        var changes = new LinkedHashMap<String, Map<String, float[]>>();
        var hidden = new LinkedHashMap<String, Map<String, Float>>();
        for (var term : GAME) {
            var part = term.control().substring(0, term.control().indexOf('.'));
            if (!(part.equals("eye") ? lids : part.equals("brow") ? brows : mouth)) {
                continue;
            }
            var control = poses.controls().get(term.control());
            if (control != null) {
                control.forEach((bone, values) -> {
                    var sum = changes.computeIfAbsent(bone, ignored -> new LinkedHashMap<>())
                        .computeIfAbsent(term.weight(), ignored -> new float[9]);
                    for (var i = 0; i < 9; i++) {
                        sum[i] += term.share() * values[i];
                    }
                });
            }
            for (var bone : poses.hidden().getOrDefault(term.control(), List.of())) {
                hidden.computeIfAbsent(bone, ignored -> new LinkedHashMap<>()).merge(term.weight(), term.share(),
                    Float::sum);
            }
        }
        var shapes = new Shapes(skeleton);
        if (sculpt(shapes, !lids, !brows, !mouth) && skeleton.containsKey("jawJoint")) {
            changes.computeIfAbsent("jawJoint", ignored -> new LinkedHashMap<>())
                .computeIfAbsent(OPEN, ignored -> new float[9])[3] += JAW_OPEN;
        }
        shapes.into(changes);
        var irises = new java.util.HashMap<String, Vector3f>();
        for (var side : SIDES) {
            var iris = "face" + side + "IrisJoint";
            irises.put(iris, poses.eyes().getOrDefault(iris, skeleton.get(skeleton.get(iris).parent()).pivot()));
            changes.computeIfAbsent(iris, ignored -> new LinkedHashMap<>());
        }
        for (var entry : changes.entrySet()) {
            var bone = entry.getKey();
            if (!skeleton.containsKey(bone)) {
                continue;
            }
            var eye = irises.get(bone);
            var position = eye != null ? gaze(skeleton, bone, eye) : new String[] {"", "", ""};
            var rotation = eye != null ? new String[] {GAZE_PITCH, GAZE_YAW, ""} : new String[] {"", "", ""};
            var scale = new String[] {"", "", ""};
            for (var axis = 0; axis < 3; axis++) {
                position[axis] = sum(position[axis], entry.getValue(), axis);
                rotation[axis] = sum(rotation[axis], entry.getValue(), 3 + axis);
                scale[axis] = sum("", entry.getValue(), 6 + axis);
            }
            var channels = new JsonObject();
            if (!String.join("", position).isEmpty()) {
                channels.add("position", array(zero(position)));
            }
            if (!String.join("", rotation).isEmpty()) {
                channels.add("rotation", array(zero(rotation)));
            }
            var hide = hidden.remove(bone);
            if (!String.join("", scale).isEmpty() || hide != null) {
                var shown = hide == null ? "" : "math.clamp(1 - 4 * (" + sum("", hide) + "), " + HIDDEN_SCALE + ", 1)";
                for (var axis = 0; axis < 3; axis++) {
                    // Controls add up: two strong ones at once (happysquint + blink on the lashes) could take 1 + sum
                    // to 0 or below, which hides (0) or mirrors (< 0) the bone; it never goes below HIDDEN_SCALE.
                    var grown = scale[axis].isEmpty() ? "" : "math.max(1 + " + scale[axis] + ", " + HIDDEN_SCALE + ")";
                    // An axis no control scales stays 1: an empty value is Molang 0, and the renderer skips a bone
                    // with a zero scale axis together with every meshlet weighted to it (the whole face vanished).
                    scale[axis] = grown.isEmpty() ? shown.isEmpty() ? "1" : shown
                        : shown.isEmpty() ? grown : grown + " * " + shown;
                }
                channels.add("scale", array(scale));
            }
            if (channels.size() > 0) {
                bones.add(bone, channels);
            }
        }
        hidden.forEach((bone, weights) -> {
            if (skeleton.containsKey(bone)) {
                var shown = "math.clamp(1 - 4 * (" + sum("", weights) + "), " + HIDDEN_SCALE + ", 1)";
                bones.add(bone, channel("scale", shown, shown, shown));
            }
        });
    }

    /** base plus "share * weight" per driver weight of one value index; "" when both are empty. */
    private static String sum(String base, Map<String, float[]> weights, int index) {
        var out = new StringBuilder(base);
        weights.forEach((weight, values) -> {
            if (Math.abs(values[index]) >= 5e-5f) {
                out.append(out.length() == 0 ? "" : " + ")
                    .append(String.format(Locale.ROOT, "%.4f * %s", values[index], weight));
            }
        });
        return out.toString();
    }

    private static String sum(String base, Map<String, Float> weights) {
        var out = new StringBuilder(base);
        weights.forEach((weight, share) -> out.append(out.length() == 0 ? "" : " + ")
            .append(String.format(Locale.ROOT, "%.4f * %s", share, weight)));
        return out.toString();
    }

    private static String[] zero(String[] axes) {
        var out = axes.clone();
        for (var i = 0; i < 3; i++) {
            if (out[i].isEmpty()) {
                out[i] = "0";
            }
        }
        return out;
    }

    private static void corners(Shapes shapes, String lip, String weight, float rise, float outward, float upperLip,
        float lowerLip) {
        for (var corner : List.of("up", "dn")) {
            var lift = corner.equals("up") ? upperLip : lowerLip;
            var name1 = "lip" + lip + corner + "1Joint";
            var name2 = "lip" + lip + corner + "2Joint";
            shapes.add(name1, weight, shapes.inward(name1, -outward), rise, 0);
            shapes.add(name2, weight, shapes.inward(name2, -0.5f * outward), 0.45f * rise + lift, 0);
            shapes.add("lip" + lip + corner + "3Joint", weight, 0, 0.15f * rise + lift, 0);
            shapes.add("lip" + lip + corner + "4Joint", weight, 0, lift, 0);
        }
    }

    /** Per joint and axis, the pixel offset per unit of each weight. */
    private static final class Shapes {
        private final Map<String, TaczRetarget.Bone> skeleton;
        private final Map<String, Map<String, float[]>> offsets = new LinkedHashMap<>();

        Shapes(Map<String, TaczRetarget.Bone> skeleton) {
            this.skeleton = skeleton;
        }

        float x(String bone) {
            var found = skeleton.get(bone);
            return found == null ? 0 : found.pivot().x;
        }

        float y(String bone) {
            var found = skeleton.get(bone);
            return found == null ? 0 : found.pivot().y;
        }

        /** Model X offset that moves a joint toward the face's midline by the given amount. */
        float inward(String bone, float amount) {
            return x(bone) < 0 ? amount : -amount;
        }

        void add(String bone, String weight, float x, float y, float z) {
            if (!skeleton.containsKey(bone)) {
                return;
            }
            var offset = offsets.computeIfAbsent(bone, ignored -> new LinkedHashMap<>())
                .computeIfAbsent(weight, ignored -> new float[3]);
            offset[0] += x;
            offset[1] += y;
            offset[2] += z;
        }

        /** The offsets as position keys (x negated) per joint and weight, added into a 9-value table. */
        void into(Map<String, Map<String, float[]>> changes) {
            offsets.forEach((bone, weights) -> weights.forEach((weight, offset) -> {
                var sum = changes.computeIfAbsent(bone, ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(weight, ignored -> new float[9]);
                sum[0] -= offset[0];
                sum[1] += offset[1];
                sum[2] += offset[2];
            }));
        }

        void emit(JsonObject bones) {
            offsets.forEach((bone, weights) -> {
                var axes = new String[3];
                for (var axis = 0; axis < 3; axis++) {
                    var sum = new StringBuilder();
                    for (var entry : weights.entrySet()) {
                        // Position keyframes store X negated.
                        var value = (axis == 0 ? -1 : 1) * entry.getValue()[axis];
                        if (Math.abs(value) < 5e-5f) {
                            continue;
                        }
                        sum.append(sum.length() == 0 ? "" : " + ")
                            .append(String.format(Locale.ROOT, "%.4f * %s", value, entry.getKey()));
                    }
                    axes[axis] = sum.length() == 0 ? "0" : sum.toString();
                }
                var existing = bones.getAsJsonObject(bone);
                var channels = existing != null ? existing : new JsonObject();
                channels.add("position", array(axes));
                bones.add(bone, channels);
            });
        }
    }

    /**
     * The Molang program behind every weight: state timers, blink, gaze and expression weights, eased by the frame
     * time. Returns 0, the driver channel's own value.
     */
    private static String driver() {
        var code = new StringBuilder();
        // Frame time; v.fe_t starts unset (0), so the first frame steps at most a quarter second.
        code.append("v.fe_dt = math.clamp(query.life_time - v.fe_t, 0, 0.25); v.fe_t = query.life_time;");
        // Actions: a swing with nearly any item (most use no animation), or drawing a bow, crossbow, trident or shield.
        code.append("t.swing = ctrl.swing('mainhand', 'empty') || ctrl.swing('mainhand', ':none')"
            + " || ctrl.swing('offhand', ':none');");
        code.append("t.aim = ctrl.use('mainhand', ':bow') || ctrl.use('mainhand', ':crossbow')"
            + " || ctrl.use('mainhand', ':spear') || ctrl.use('offhand', ':bow') || ctrl.use('offhand', ':crossbow')"
            + " || ctrl.use('mainhand', ':block') || ctrl.use('offhand', ':block');");
        code.append("v.fe_atk = (t.swing || t.aim) ? v.fe_t : v.fe_atk; v.fe_hit = ctrl.attacked ? v.fe_t : v.fe_hit;");
        // Swings counted, so the attack face alternates between the game's two.
        code.append("v.fe_sn = (t.swing && !v.fe_s0) ? v.fe_sn + 1 : v.fe_sn; v.fe_s0 = t.swing;");
        // States, highest priority first; each lower one yields to those above it.
        code.append("t.dead = ctrl.death; t.sleep = ctrl.sleep && !t.dead; t.awake = !t.dead && !t.sleep;");
        code.append("t.hurt = (t.awake && v.fe_hit > 0) ? math.clamp(1 - (v.fe_t - v.fe_hit - 0.3) / 0.4, 0, 1) : 0;");
        code.append("t.eat = (t.awake && query.is_eating) ? 1 - t.hurt : 0;");
        code.append("t.atk = (t.awake && v.fe_atk > 0) ? math.clamp(1 - (v.fe_t - v.fe_atk - 1.2) / 0.6, 0, 1)"
            + " * (1 - t.hurt) * (1 - t.eat) : 0;");
        code.append("t.free = (1 - t.hurt) * (1 - t.eat) * (1 - t.atk);");
        code.append("t.low = (t.awake && query.max_health > 0 && query.health <= query.max_health * 0.3)"
            + " ? t.free : 0;");
        code.append("t.run = (t.awake && ctrl.run) ? t.free : 0;");
        code.append("t.move = ctrl.walk || ctrl.run || ctrl.sneak || ctrl.jump || ctrl.swim || ctrl.swim_stand"
            + " || ctrl.fly || ctrl.elytra_fly || ctrl.climb || ctrl.ladder_up || ctrl.ladder_down;");
        code.append("t.lift = ctrl.swim || ctrl.swim_stand || ctrl.fly || ctrl.elytra_fly || ctrl.climb"
            + " || ctrl.ladder_up || ctrl.ladder_down || query.is_riding;");
        // In the air: the takeoff of a jump, the time off the ground, the landing after half a second or more of it
        // (none swimming, flying, climbing or riding).
        code.append("t.gnd = query.is_on_ground;");
        code.append("v.fe_jt = (!t.gnd && v.fe_g0 && query.vertical_speed > 1 && !t.lift) ? v.fe_t : v.fe_jt;");
        code.append("v.fe_gt = (t.gnd || t.lift) ? v.fe_t : v.fe_gt; t.air = v.fe_t - v.fe_gt;");
        code.append("v.fe_lt = (t.gnd && !v.fe_g0 && v.fe_af > 0.45) ? v.fe_t : v.fe_lt;");
        code.append("v.fe_af = t.gnd ? v.fe_af : t.air; v.fe_g0 = t.gnd;");
        code.append("t.jump = (t.awake && v.fe_jt > 0 && v.fe_t - v.fe_jt < 0.4) ? t.free : 0;");
        code.append("t.fall = (t.awake && !t.gnd && !t.lift && t.air > 0.35) ? t.free : 0;");
        code.append("t.land = (t.awake && v.fe_lt > 0 && v.fe_t - v.fe_lt < 0.3)"
            + " ? t.free * math.clamp((v.fe_af - 0.25) / 0.6, 0.4, 1) : 0;");
        // Standing still with nothing going on: a look at the camera 3 to 5.2 s in, later in half the 10 s windows.
        code.append("v.fe_still = (t.move || !t.awake || t.free < 1) ? v.fe_t : v.fe_still;");
        code.append("t.still = v.fe_t - v.fe_still;");
        code.append("t.n = math.floor((t.still - 8) / 10); t.p = t.still - 8 - t.n * 10;");
        code.append("t.look = (t.still > 3 && t.still < 5.2) || (t.still > 8 && ")
            .append(hash("t.n * 137.5 + v.fe_still * 41")).append(" < 0.5 && t.p > 2 && t.p < 4.4);");
        // Calm (standing a while, or walking at half strength): one of three moods per 7 s, or none.
        code.append("t.calm = (t.awake && t.free >= 1 && !t.look && !query.is_sneaking)"
            + " ? (t.move ? (ctrl.walk ? 0.5 : 0) : (t.still > 1.5 ? 1 : 0)) : 0;");
        code.append("t.mood = ").append(hash("math.floor(v.fe_t / 7) * 91.7 + 31")).append(";");
        ease(code, "v.fe_wd", "t.dead ? 1 : 0", "0.3");
        ease(code, "v.fe_ws", "t.sleep ? 1 : 0", "0.4");
        ease(code, "v.fe_wh", "t.hurt", "0.05");
        ease(code, "v.fe_we", "t.eat", "0.15");
        ease(code, "v.fe_wa", "t.atk", "0.12");
        ease(code, "v.fe_wv", "t.aim ? 1 : 0", "0.15");
        ease(code, "v.fe_wb", "math.mod(v.fe_sn, 2)", "0.1");
        ease(code, "v.fe_wl", "t.low", "0.5");
        ease(code, "v.fe_wr", "t.run", "0.3");
        ease(code, "v.fe_wc", "t.look ? t.free : 0", "0.25");
        ease(code, "v.fe_wj", "t.jump", "0.05");
        ease(code, "v.fe_wf", "t.fall", "0.25");
        ease(code, "v.fe_wk", "t.land", "0.04");
        ease(code, "v.fe_wn", "(t.awake && query.is_sneaking) ? t.free : 0", "0.3");
        ease(code, "v.fe_ww", "(t.awake && ysm.eye_in_water) ? 1 - t.hurt : 0", "0.2");
        ease(code, "v.fe_wy", "(t.awake && (ctrl.fly || ctrl.elytra_fly)) ? t.free : 0", "0.4");
        ease(code, "v.fe_i1", "(t.mood >= 0.25 && t.mood < 0.5) ? t.calm : 0", "0.8");
        ease(code, "v.fe_i2", "(t.mood >= 0.5 && t.mood < 0.75) ? t.calm : 0", "0.8");
        ease(code, "v.fe_i3", "t.mood >= 0.75 ? t.calm : 0", "0.8");
        // Blink, once per 3.6 s bucket at a hashed offset, at the game's pace (shut in 35 ms, held to 155 ms, open at
        // 320 ms); one in five twice (again 0.36 s later), one in eight slow (233 ms down, 233 up), one in ten half.
        code.append("t.bn = math.floor(v.fe_t / 3.6); t.bd = v.fe_t - t.bn * 3.6 - 0.25 - 2.3 * ")
            .append(hash("t.bn * 137.5 + 11")).append("; t.bk = ").append(hash("t.bn * 211.3 + 7")).append(";");
        code.append("t.blink = math.clamp(math.min(t.bd / 0.035, (0.32 - t.bd) / 0.165), 0, 1);");
        code.append("t.blink = t.bk < 0.12 ? math.clamp(math.min(t.bd / 0.233, (0.467 - t.bd) / 0.234), 0, 1)"
            + " : (t.bk < 0.22 ? 0.45 * t.blink : (t.bk < 0.42 ? math.max(t.blink,"
            + " math.clamp(math.min((t.bd - 0.36) / 0.035, (0.68 - t.bd) / 0.165), 0, 1)) : t.blink));");
        // Gaze in eye-turn degrees (X down, Y to her right): a micro-saccade every 0.85 s, resting 2.2 degrees below
        // the head's line; in two of five 2.9 s buckets a glance aside. Moving, the eyes keep to the path ahead;
        // focused, they hold forward; at the camera, they look straight along the head.
        code.append("t.mn = math.floor(v.fe_t / 0.85); t.gy = (").append(hash("t.mn * 97.1 + 3"))
            .append(" - 0.5) * 3; t.gx = (").append(hash("t.mn * 61.7 + 5")).append(" - 0.5) * 1.6;");
        code.append("t.gn = math.floor(v.fe_t / 2.9); t.gp = v.fe_t - t.gn * 2.9;");
        code.append("t.glance = !t.move && t.free >= 1 && t.awake && ").append(hash("t.gn * 73.3 + 13"))
            .append(" < 0.42 && t.gp > 0.4 && t.gp < 1.1 + 0.9 * ").append(hash("t.gn * 29.9 + 17")).append(";");
        code.append("t.gy = t.glance ? (").append(hash("t.gn * 53.1 + 19")).append(" < 0.5 ? -1 : 1) * (5 + 3.5 * ")
            .append(hash("t.gn * 37.7 + 23")).append(") : t.gy * (t.move ? 0.5 : 1);");
        code.append("t.gx = t.glance ? (").append(hash("t.gn * 41.9 + 29"))
            .append(" - 0.35) * 7 : t.gx + (t.move ? 0.8 : 2.2);");
        code.append("t.gy = (t.look || !t.awake) ? 0 : t.gy * (1 - 0.7 * t.atk);");
        code.append("t.gx = t.look ? 0 : (t.awake ? t.gx * (1 - 0.7 * t.atk) : 3);");
        // A turn of the view: the eyes lead it for a moment, then settle back along the head.
        ease(code, "v.fe_hy", "ysm.head_yaw", "0.3");
        ease(code, "v.fe_hp", "ysm.head_pitch", "0.3");
        code.append("t.gy = t.gy + math.clamp((v.fe_hy - ysm.head_yaw) * 0.35, -6, 6);");
        code.append("t.gx = t.gx + math.clamp((v.fe_hp - ysm.head_pitch) * 0.3, -4, 4);");
        ease(code, GAZE_YAW, "math.clamp(t.gy, -9, 9)", "0.04");
        ease(code, GAZE_PITCH, "math.clamp(t.gx, -6, 7)", "0.04");
        // Lids: squints by state, the upper lid following the gaze down (and up), then closing over all of it;
        // closed, the upper lid stops where it meets a raised lower lid. Wide open in the air.
        code.append("t.su = 0.4 * v.fe_wh + 0.15 * v.fe_we + 0.25 * v.fe_wl + 0.25 * v.fe_wa + 0.12 * v.fe_wr"
            + " - 0.08 * v.fe_wc + 0.03 * math.max(v.fe_gx, 0) - 0.02 * math.max(-v.fe_gx, 0)"
            + " + 0.35 * v.fe_wk + 0.2 * v.fe_wj + 0.3 * v.fe_ww - 0.1 * v.fe_wf;");
        code.append("t.cl = math.max(t.blink, math.max(v.fe_ws, v.fe_wd)); v.fe_c = t.cl;");
        code.append("v.fe_l = math.max(1.6 * v.fe_wh + 0.6 * v.fe_we + 1.4 * v.fe_wa + 0.5 * v.fe_wr"
            + " + 0.8 * v.fe_wk + 0.4 * v.fe_wj, t.cl);");
        code.append("v.fe_u = math.min(t.su + (1 - t.su) * t.cl, (1.1 - 0.2 * v.fe_l) / 0.9);");
        // Brows and mouth: state shapes plus a slow idle drift; a glance lifts the brows a touch.
        code.append("t.idle = 1 - math.max(math.max(v.fe_wh, v.fe_we),"
            + " math.max(v.fe_wa, math.max(v.fe_ws, v.fe_wd)));");
        ease(code, "v.fe_wg", "t.glance ? 1 : 0", "0.15");
        code.append("v.fe_br = 0.35 * v.fe_wc + 0.15 * v.fe_we + 0.25 * v.fe_wg + 0.5 * v.fe_wf + 0.3 * v.fe_wy"
            + " + t.idle * (0.08 * math.sin(v.fe_t * 23) + 0.05 * math.sin(v.fe_t * 61 + 40));");
        code.append("v.fe_bf = 1.2 * v.fe_wh + 0.45 * v.fe_wr + 0.6 * v.fe_wa + 0.5 * v.fe_wj + 0.4 * v.fe_wk"
            + " + 0.3 * v.fe_wn;");
        code.append("v.fe_bw = v.fe_wl - 0.2 * v.fe_ws;");
        code.append("v.fe_bd = 0.4 * v.fe_wh + 0.7 * v.fe_wa + 0.2 * v.fe_wk;");
        code.append("v.fe_mo = 0.12 * v.fe_ws + 0.3 * v.fe_wd"
            + " + v.fe_we * (0.1 + 0.9 * math.abs(math.sin(v.fe_t * 330)))"
            + " + v.fe_wr * (0.35 + 0.25 * math.abs(math.sin(v.fe_t * 250)))"
            + " + 0.06 * v.fe_wl * math.abs(math.sin(v.fe_t * 160)) + t.idle * 0.04 * (1 + math.sin(v.fe_t * 37))"
            + " + 0.25 * v.fe_wf + 0.1 * v.fe_wj;");
        code.append("v.fe_ms = 0.6 * v.fe_wc * (1 - v.fe_wl) + t.idle * 0.12 * math.sin(v.fe_t * 17 + 10)"
            + " + 0.35 * v.fe_i3 + 0.25 * v.fe_i2 + 0.3 * v.fe_wy;");
        code.append("v.fe_mf = 0.8 * v.fe_wl + 0.25 * v.fe_wa;");
        code.append("v.fe_mg = v.fe_wh + 0.4 * v.fe_wj + 0.5 * v.fe_wk;");
        // The game's faces ({@link #GAME}): smile, panting, attack a / b against aiming, chewing.
        code.append("v.fe_gs = v.fe_wc * (1 - v.fe_wl);");
        code.append("v.fe_gp = v.fe_wr * (0.8 + 0.2 * math.abs(math.sin(v.fe_t * 250)));");
        code.append("v.fe_gf = v.fe_wa * v.fe_wv; v.fe_ga = v.fe_wa * (1 - v.fe_wv) * (1 - v.fe_wb);"
            + " v.fe_gb = v.fe_wa * (1 - v.fe_wv) * v.fe_wb;");
        code.append("v.fe_gc = v.fe_we * math.abs(math.sin(v.fe_t * 330));");
        code.append("return 0;");
        return code.toString();
    }

    /** Eases a variable toward a target with the given time constant in seconds, by this frame's time. */
    private static void ease(StringBuilder code, String variable, String target, String seconds) {
        code.append(variable).append(" = ").append(variable).append(" + ((").append(target).append(") - ")
            .append(variable).append(") * math.min(v.fe_dt / ").append(seconds).append(", 1);");
    }

    /** A pseudo-random number in [0, 1) that stays fixed for a given argument (Molang's sine takes degrees). */
    private static String hash(String argument) {
        return "math.mod(math.abs(math.sin(" + argument + ") * 43758.5453), 1)";
    }

    private static JsonObject channel(String name, String x, String y, String z) {
        var channels = new JsonObject();
        channels.add(name, array(x, y, z));
        return channels;
    }

    /** A channel's three axis values; an empty one would be Molang 0 (a zero scale axis hides the bone's meshlets). */
    private static JsonArray array(String... values) {
        var array = new JsonArray();
        for (var value : values) {
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("face layer: empty channel value in "
                    + java.util.Arrays.asList(values));
            }
            array.add(value);
        }
        return array;
    }
}
