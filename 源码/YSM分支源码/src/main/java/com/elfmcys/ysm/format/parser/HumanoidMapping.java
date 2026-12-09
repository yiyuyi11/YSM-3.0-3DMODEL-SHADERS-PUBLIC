package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.ArrayList;
import java.util.Set;

/**
 * Completes a source's humanoid bone map: guesses from common rig naming conventions, applies a user's humanoid.json,
 * derives hips and the pelvis bone from the hierarchy, and checks that the limbs form chains.
 */
final class HumanoidMapping {
    static final String OVERRIDE_FILE = "humanoid.json";
    /** Humanoid bones that may be mapped besides {@link HumanoidImport#REQUIRED_HUMANOID}. */
    static final Set<String> OPTIONAL =
        Set.of("neck", "chest", "lowerBody", "leftShoulder", "rightShoulder", "leftEye", "rightEye");

    private static final Set<String> EXCLUDED = Set.of("end", "nub", "twist", "roll", "tip", "helper", "ik", "ctrl",
        "control", "target", "pole", "adj", "null", "dummy", "ref", "socket", "share", "weapon", "attach", "fx",
        "finger", "thumb", "index", "middle", "ring", "pinky", "little", "toe", "toes", "eye", "jaw", "breast", "hair",
        "skirt", "cloth", "tail", "ear", "corrective", "deform", "scale", "offset");

    private HumanoidMapping() {}

    /**
     * Guesses humanoid bones for names following common conventions (XNALara, 3ds Max Biped, Valve, Mixamo, Unreal,
     * Unity). Only fills bones that are not mapped yet.
     */
    static void guessFromNames(HumanoidSource source) {
        var candidates = new HashMap<String, Integer>();
        for (var node = 0; node < source.nodeCount(); node++) {
            var tokens = tokens(source.nodeNames.get(node));
            if (tokens.isEmpty() || tokens.stream().anyMatch(EXCLUDED::contains)) {
                continue;
            }
            var concept = concept(tokens);
            if (concept == null) {
                continue;
            }
            var side = side(tokens);
            var key = switch (concept) {
                case "hips", "spine", "neck", "head" -> side == 0 ? concept : null;
                default -> side == 0 ? null : (side < 0 ? "left" : "right") + concept;
            };
            if (key == null) {
                continue;
            }
            // Several matches (spine, spine1, spine2): keep the one closest to the root.
            var existing = candidates.get(key);
            if (existing == null || depth(source, node) < depth(source, existing)) {
                candidates.put(key, node);
            }
        }
        candidates.forEach(source.humanoid::putIfAbsent);
    }

    /** Lower-case words split at case changes, digits and punctuation. */
    static List<String> tokens(String name) {
        var spaced = name.replaceAll("([a-z])([A-Z])", "$1 $2").replaceAll("([A-Za-z])([0-9])", "$1 $2")
            .replaceAll("([0-9])([A-Za-z])", "$1 $2").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
        return spaced.isEmpty() ? List.of() : List.of(spaced.split(" "));
    }

    /** -1 left, 1 right, 0 center. */
    private static int side(List<String> tokens) {
        if (tokens.contains("left") || tokens.contains("l")) {
            return -1;
        }
        if (tokens.contains("right") || tokens.contains("r")) {
            return 1;
        }
        return 0;
    }

    /** Humanoid bone suffix (UpperArm, Hand, ...) or center bone name; null when no rule matches. */
    private static String concept(List<String> tokens) {
        var t = new HashSet<>(tokens);
        if (t.contains("hand") || t.contains("wrist")) {
            return "Hand";
        }
        if (t.contains("forearm") || t.contains("lowerarm") || t.contains("elbow")
            || (t.contains("arm") && (t.contains("fore") || t.contains("lower")))) {
            return "LowerArm";
        }
        if (t.contains("upperarm") || (t.contains("arm") && t.contains("upper"))
            || (t.contains("arm") && t.contains("shoulder") && t.contains("2"))) {
            return "UpperArm";
        }
        if (t.contains("clavicle") || t.contains("collar")
            || (t.contains("shoulder") && (!t.contains("arm") || t.contains("1")))) {
            return "Shoulder";
        }
        if (t.contains("arm")) {
            return "UpperArm";
        }
        if (t.contains("thigh") || t.contains("upleg")
            || (t.contains("leg") && (t.contains("up") || t.contains("upper")))) {
            return "UpperLeg";
        }
        if (t.contains("foot") || t.contains("ankle")) {
            return "Foot";
        }
        if (t.contains("calf") || t.contains("knee") || t.contains("shin") || t.contains("lowerleg")
            || t.contains("leg")) {
            return "LowerLeg";
        }
        if (t.contains("neck")) {
            return "neck";
        }
        if (t.contains("head")) {
            return "head";
        }
        if (t.contains("spine") || t.contains("chest") || t.contains("torso")) {
            return "spine";
        }
        if (t.contains("hips") || t.contains("hip") || t.contains("pelvis")) {
            return "hips";
        }
        return null;
    }

    private static int depth(HumanoidSource source, int node) {
        var depth = 0;
        for (var current = source.skeletonParents.getInt(node); current >= 0 && depth <= source.nodeCount();
            current = source.skeletonParents.getInt(current)) {
            depth++;
        }
        return depth;
    }

    /** Range accepted for humanoid.json's height, in blocks. */
    static final float MIN_HEIGHT = 0.25f;
    static final float MAX_HEIGHT = 16f;
    /** Range accepted for humanoid.json's item_scale. */
    static final float MIN_ITEM_SCALE = 0.25f;
    static final float MAX_ITEM_SCALE = 4f;
    /** Upper bounds of the inertia limits (degrees / model units per second). */
    static final float MAX_INERTIA_TURN = 36000f;
    static final float MAX_INERTIA_MOVE = 1000f;
    /** Upper bound of humanoid.json's back_keep clearance and back_keep_hair_gap, model units. */
    static final float MAX_BACK_KEEP_GAP = 0.2f;
    /** Upper bound of humanoid.json's slow_walk_below, blocks per second (sprinting with Speed II is about 7.9). */
    static final float MAX_SLOW_WALK_BELOW = 10f;

    /**
     * Applies humanoid.json: an object from humanoid bone names (hips, spine, leftUpperArm, ...) to node names, an
     * optional "height": the rendered height in blocks from the feet to the top of the mesh, an optional "item_scale":
     * the size of held items relative to the default model's, an optional "outline": true to keep the model's own
     * toon outlines, and optional "cloth_colliders" / "cloth_follow": true or false to fit leg colliders to skirt
     * chains / let the upper skirt follow the thighs (both off by default but cloth colliders for PMX / PMD, see
     * {@link ClothColliders} and {@link SpringTune#gachaDefaults}), optional "anti_clip",
     * "anti_clip_colliders", "anti_clip_backstop", "anti_clip_push", "anti_clip_hem_colliders", "anti_clip_hem_links",
     * "anti_clip_hem_link_collision", "anti_clip_hem_sync", "anti_clip_push_smooth", "anti_clip_push_skin",
     * "anti_clip_inertia": false to turn
     * the anti-clip layers off (all on by default, see {@link AntiClip}), optional "anti_clip_inertia_turn_limit"
     * (degrees per second), "anti_clip_inertia_move_limit" (model units per second; 0 turns a limit off),
     * "anti_clip_world_inertia" (0..1) and "anti_clip_hem_chains" (bone names, one joint per chain, of the chains that
     * make the hem when the rule misses it), optional "spring_damping_hair" / "spring_damping_cloth" (0..1),
     * "spring_stiffness_hair" / "spring_stiffness_cloth" (multipliers), "spring_body_velocity_seconds" (0..1; 0:
     * the native 0.1 s) and "skirt_float" (0..1: lower-body cloth softer and lighter toward the hem, 0 by default; see
     * {@link SpringTune}), optional "gacha_springs": true or false for the gacha style's per-class float and damping and
     * swing limits (on by default for PMX / PMD, off for the other formats; see {@link SpringTune#gachaDefaults} and
     * {@link SwingLimits}) and "skirt_weight": "heavy", "light" or "auto" (the default: heavy for long skirts that hug
     * the legs, see {@link SpringTune#heavy}) for its skirts and "skirt_rings": true to close a skirt's panels and its
     * centre strands into rings in the cloth island ({@link HipClothContacts#groups}), "island_hem_links": true to keep
     * a model's links between island joints as the island's lateral links when it has no joints between strips (VRM;
     * {@link HipClothContacts#island}), "endfield_mc2": false to keep a model's own springs where an Arknights:
     * Endfield character's original Magica Cloth 2 setup ships ({@link EndfieldMc2Setup}; on by default), "hair_look":
     * false to let the strands hanging from the head turn with every head turn as animated ({@link HairLook}; on by
     * default: below the head's pivot they follow the neck by depth), optional
     * "skirt_links": true to
     * link a skirt's neighbouring strands level by level in the default springs or "cone" to also give their joints
     * below the top a wide cone in place of their swing limits ({@link SkirtLinks}; off by default), with
     * "skirt_link_stretch" (0..1, default {@link AntiClip#LINK_STRETCH}) for how far those links may stretch, optional
     * "material_alpha"
     * (material name to opacity 0..1; see {@link MaterialOpacity}), optional "stockings" (material names: the
     * stocking class of the class map instead of the name rule, [] for none; see {@link HumanoidImport}), optional
     * "woven_materials" (material names) and "woven_vertex_ranges" ([start, end) source vertex index pairs) for the
     * woven cloth class ({@link SpecularAtlas#WOVEN}: endfield_npr's fabric sheen), optional
     * "back_keep": true or false, or a
     * clearance in model units (0..0.2), to keep veils, back hair and capes behind the back, with "back_keep_cone"
     * (degrees of swing about the animated pose, 0: none), "back_keep_stiffness" (a factor), "back_keep_hair_gap"
     * (model units, 0..0.2, further off the hair they yield to) and "back_keep_bones" / "back_keep_exclude" (bone names:
     * those bones' joints and the joints below them join or leave the back chains; see {@link BackKeep}), off by
     * default but back keep for PMX / PMD, optional "mmd_mutual_colliders": true to let two simulated PMX parts keep
     * pushing each other (by default the outer one yields, see {@link MmdPhysics}), optional "hip_cloth_contacts": true
     * for contacts
     * between headwear and clothes near the hips ({@link HipClothContacts}) and "cloth_solver": "xpbd" to solve those
     * two groups as one native XPBD cloth island ({@link HipClothContacts#island}), "xpbd_body" to solve every spring
     * joint but the breasts' and the arms' as one ({@link ClothIsland}; models whose parts do not collide with each
     * other, such as VRM, keep the hip island) or "verlet", the default, to keep the per-joint springs, with "xpbd"
     * optional "cloth_damping": "magica" to step the island's cloth pieces with Magica Cloth 2's velocity attenuation,
     * contact friction and particle speed limit (any other value: the plain XPBD step, the default), "cloth_solver":
     * "magica" for the "xpbd" island stepped as Magica Cloth 2 BoneCloth (that damping plus masses by depth and
     * triangle bending, optional "cloth_bend" its bending stiffness 0..1, default
     * {@link HumanoidSource#DEFAULT_CLOTH_BEND}), the leg colliders of "cloth_colliders" tuned per model with
     * "cloth_collider_skin" / "cloth_collider_rest_depth" (model units), "cloth_collider_scale" ({"thigh", "calf",
     * "knee", "between"} radius multipliers), "cloth_collider_bands" ({"thigh", "calf"} capsule counts),
     * "cloth_collider_chains" (spring bones whose chains get them, no skirt detection) or written out as
     * "cloth_colliders_manual" ({@link ClothColliders}),
     * optional "loco_transitions": false to leave out the walk and run starts
     * and stops ({@link LocoTransitions}, on by default), optional "slow_walk_below" (blocks per second, default
     * {@link EndfieldLocomotion#SLOW_WALK_BELOW}; 0: off) for the ground speed under which Endfield's walk loop blends
     * in ({@link EndfieldLocomotion}), optional "tac_reference": false to keep the fitted default gun
     * clips instead of the motion-captured ones ({@link TacReference}, on by default), optional "prone_gun_style":
     * false to keep the procedural prone instead of the rifle prone without a gun ({@link ProneGunStyle}, on by
     * default), optional "idle_breeze": false to keep hair and cloth still while standing ({@link IdleBreeze}, on by
     * default), and an optional "animations" object naming the user animation overlays ({@link AnimationOverlay}, read
     * there). Listed bones replace any guess.
     */
    static void applyOverride(HumanoidSource source, ByteBuffer json) throws IOException {
        final JsonObject object;
        try {
            object =
                JsonParser.parseString(StandardCharsets.UTF_8.decode(json.duplicate()).toString()).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException(OVERRIDE_FILE + " is not a JSON object", invalid);
        }
        for (var entry : object.entrySet()) {
            if (entry.getKey().equals(AnimationOverlay.KEY)) {
                continue;
            }
            if (entry.getKey().equals("height")) {
                source.height = number(entry.getValue(), "height", "a number of blocks", MIN_HEIGHT, MAX_HEIGHT);
                continue;
            }
            if (entry.getKey().equals("item_scale")) {
                source.itemScale = number(entry.getValue(), "item_scale", "a number", MIN_ITEM_SCALE, MAX_ITEM_SCALE);
                continue;
            }
            switch (entry.getKey()) {
                case "anti_clip_inertia_turn_limit" -> {
                    source.antiClipInertiaTurnLimit = number(entry.getValue(), entry.getKey(),
                        "a number of degrees per second", 0f, MAX_INERTIA_TURN);
                    continue;
                }
                case "anti_clip_inertia_move_limit" -> {
                    source.antiClipInertiaMoveLimit = number(entry.getValue(), entry.getKey(),
                        "a number of model units per second", 0f, MAX_INERTIA_MOVE);
                    continue;
                }
                case "anti_clip_world_inertia" -> {
                    source.antiClipWorldInertia = number(entry.getValue(), entry.getKey(), "a share", 0f, 1f);
                    continue;
                }
                case "spring_damping_hair" -> {
                    source.springDampingHair = number(entry.getValue(), entry.getKey(), "a share", 0f, 1f);
                    continue;
                }
                case "spring_damping_cloth" -> {
                    source.springDampingCloth = number(entry.getValue(), entry.getKey(), "a share", 0f, 1f);
                    continue;
                }
                case "spring_damping_upper_torso" -> {
                    source.springDampingUpperTorso = number(entry.getValue(), entry.getKey(), "a share", 0f, 1f);
                    continue;
                }
                case "skirt_float" -> {
                    source.skirtFloat = number(entry.getValue(), entry.getKey(), "a share", 0f, 1f);
                    continue;
                }
                case "slow_walk_below" -> {
                    source.slowWalkBelow = number(entry.getValue(), entry.getKey(), "a number of blocks per second",
                        0f, MAX_SLOW_WALK_BELOW);
                    continue;
                }
                case "spring_stiffness_hair" -> {
                    source.springStiffnessHair = number(entry.getValue(), entry.getKey(), "a factor", 0f,
                        SpringTune.MAX_STIFFNESS);
                    continue;
                }
                case "spring_stiffness_cloth" -> {
                    source.springStiffnessCloth = number(entry.getValue(), entry.getKey(), "a factor", 0f,
                        SpringTune.MAX_STIFFNESS);
                    continue;
                }
                case "spring_body_velocity_seconds" -> {
                    source.springBodyVelocitySeconds = number(entry.getValue(), entry.getKey(), "a number of seconds",
                        0f, 1f);
                    continue;
                }
                case "back_keep" -> {
                    var value = entry.getValue();
                    if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) {
                        source.backKeep = value.getAsBoolean();
                    } else {
                        source.backKeepClearance = number(value, entry.getKey(),
                            "true, false or a clearance in model units", 0f, MAX_BACK_KEEP_GAP);
                        source.backKeep = true;
                    }
                    continue;
                }
                case "back_keep_cone" -> {
                    source.backKeepCone = number(entry.getValue(), entry.getKey(), "a number of degrees", 0f, 180f);
                    continue;
                }
                case "back_keep_stiffness" -> {
                    source.backKeepStiffness = number(entry.getValue(), entry.getKey(), "a factor", 0f,
                        SpringTune.MAX_STIFFNESS);
                    continue;
                }
                case "back_keep_hair_gap" -> {
                    source.backKeepHairGap = number(entry.getValue(), entry.getKey(), "a number of model units", 0f,
                        MAX_BACK_KEEP_GAP);
                    continue;
                }
                case "cloth_softness" -> {
                    source.clothSoftness = number(entry.getValue(), entry.getKey(), "a number from 0 to 1", 0f, 1f);
                    continue;
                }
                case "cloth_bend" -> {
                    source.clothBend = number(entry.getValue(), entry.getKey(), "a number from 0 to 1", 0f, 1f);
                    continue;
                }
                case "cloth_collider_skin" -> {
                    source.clothColliderSkin = number(entry.getValue(), entry.getKey(), "a length in model units", 0f,
                        0.1f);
                    continue;
                }
                case "cloth_collider_rest_depth" -> {
                    source.clothColliderRestDepth = number(entry.getValue(), entry.getKey(),
                        "a length in model units", 0f, 0.1f);
                    continue;
                }
                case "cloth_collider_scale" -> {
                    var parts = List.of("thigh", "calf", "knee", "between");
                    if (!entry.getValue().isJsonObject()) {
                        throw new IOException(OVERRIDE_FILE + ": cloth_collider_scale must map " + parts
                            + " to radius multipliers");
                    }
                    for (var part : entry.getValue().getAsJsonObject().entrySet()) {
                        var index = parts.indexOf(part.getKey());
                        if (index < 0) {
                            throw new IOException(OVERRIDE_FILE + ": cloth_collider_scale: unknown part '"
                                + part.getKey() + "' (expected one of " + parts + ")");
                        }
                        source.clothColliderScale[index] = number(part.getValue(),
                            "cloth_collider_scale." + part.getKey(), "a multiplier", 0.25f, 4f);
                    }
                    continue;
                }
                case "cloth_collider_bands" -> {
                    if (!entry.getValue().isJsonObject()) {
                        throw new IOException(OVERRIDE_FILE + ": cloth_collider_bands must be like {\"thigh\": 4, "
                            + "\"calf\": 2}");
                    }
                    for (var part : entry.getValue().getAsJsonObject().entrySet()) {
                        var bands = (int)number(part.getValue(), "cloth_collider_bands." + part.getKey(),
                            "a whole number", 1f, 8f);
                        if (bands != part.getValue().getAsFloat()) {
                            throw new IOException(OVERRIDE_FILE + ": cloth_collider_bands." + part.getKey()
                                + " must be a whole number from 1 to 8");
                        }
                        switch (part.getKey()) {
                            case "thigh" -> source.clothThighBands = bands;
                            case "calf" -> source.clothCalfBands = bands;
                            default -> throw new IOException(OVERRIDE_FILE + ": cloth_collider_bands: unknown part '"
                                + part.getKey() + "' (expected thigh or calf)");
                        }
                    }
                    continue;
                }
                case "cloth_collider_chains" -> {
                    var value = entry.getValue();
                    if (!value.isJsonArray()) {
                        throw new IOException(OVERRIDE_FILE + ": cloth_collider_chains must be a list of bone names");
                    }
                    var names = new ArrayList<String>();
                    for (var element : value.getAsJsonArray()) {
                        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
                            throw new IOException(OVERRIDE_FILE + ": cloth_collider_chains must be a list of bone "
                                + "names");
                        }
                        names.add(element.getAsString());
                    }
                    source.clothColliderChains = List.copyOf(names);
                    continue;
                }
                case "cloth_colliders_manual" -> {
                    var value = entry.getValue();
                    var format = OVERRIDE_FILE + ": cloth_colliders_manual must be a list of {\"bone\": name, "
                        + "\"head\": [x, y, z], \"tail\": [x, y, z], \"radius\": r}";
                    if (!value.isJsonArray()) {
                        throw new IOException(format);
                    }
                    var colliders = new ArrayList<HumanoidSource.ManualCollider>();
                    for (var element : value.getAsJsonArray()) {
                        if (!element.isJsonObject()) {
                            throw new IOException(format);
                        }
                        var capsule = element.getAsJsonObject();
                        var bone = capsule.get("bone");
                        if (bone == null || !bone.isJsonPrimitive() || !bone.getAsJsonPrimitive().isString()
                            || capsule.get("radius") == null) {
                            throw new IOException(format);
                        }
                        colliders.add(new HumanoidSource.ManualCollider(bone.getAsString(),
                            point(capsule.get("head"), format), point(capsule.get("tail"), format),
                            number(capsule.get("radius"), "cloth_colliders_manual radius", "a length in model units",
                                0.001f, 1f)));
                    }
                    source.clothCollidersManual = List.copyOf(colliders);
                    continue;
                }
                case "skirt_link_stretch" -> {
                    source.skirtLinkStretch = number(entry.getValue(), entry.getKey(), "a number from 0 to 1", 0f, 1f);
                    continue;
                }
                case "cloth_damping" -> {
                    var value = entry.getValue();
                    source.clothDampingMagica = value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                        && value.getAsString().equals("magica");
                    continue;
                }
                case "motion_set" -> {
                    var value = entry.getValue();
                    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                        || !(value.getAsString().equals(HumanMegaArms.HUMANMEGA)
                            || value.getAsString().equals(HumanMegaArms.CLASSIC))) {
                        throw new IOException(OVERRIDE_FILE + ": motion_set must be \"" + HumanMegaArms.HUMANMEGA
                            + "\" or \"" + HumanMegaArms.CLASSIC + "\"");
                    }
                    source.motionSet = value.getAsString();
                    continue;
                }
                case "cloth_solver" -> {
                    var value = entry.getValue();
                    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                        || !(value.getAsString().equals("xpbd") || value.getAsString().equals("xpbd_body")
                            || value.getAsString().equals("magica") || value.getAsString().equals("verlet"))) {
                        throw new IOException(OVERRIDE_FILE
                            + ": cloth_solver must be \"xpbd\", \"xpbd_body\", \"magica\" or \"verlet\"");
                    }
                    source.clothMagica = value.getAsString().equals("magica");
                    source.clothIsland = value.getAsString().equals("xpbd") || source.clothMagica;
                    source.clothBody = value.getAsString().equals("xpbd_body");
                    continue;
                }
                case "skirt_weight" -> {
                    var value = entry.getValue();
                    var weight = value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                        ? switch (value.getAsString()) {
                            case "auto" -> HumanoidSource.SkirtWeight.AUTO;
                            case "light" -> HumanoidSource.SkirtWeight.LIGHT;
                            case "heavy" -> HumanoidSource.SkirtWeight.HEAVY;
                            default -> null;
                        } : null;
                    if (weight == null) {
                        throw new IOException(OVERRIDE_FILE + ": skirt_weight must be \"auto\", \"light\" or \"heavy\"");
                    }
                    source.skirtWeight = weight;
                    continue;
                }
                case "skirt_links" -> {
                    var value = entry.getValue();
                    var mode = !value.isJsonPrimitive() ? null
                        : value.getAsJsonPrimitive().isBoolean()
                            ? value.getAsBoolean() ? SkirtLinks.Mode.LINKS : SkirtLinks.Mode.OFF
                        : value.getAsJsonPrimitive().isString() && value.getAsString().equals("cone")
                            ? SkirtLinks.Mode.CONE : null;
                    if (mode == null) {
                        throw new IOException(OVERRIDE_FILE + ": skirt_links must be true, false or \"cone\"");
                    }
                    source.skirtLinks = mode;
                    continue;
                }
                case "material_alpha" -> {
                    var value = entry.getValue();
                    if (!value.isJsonObject()) {
                        throw new IOException(OVERRIDE_FILE + ": material_alpha must map material names to 0..1");
                    }
                    var alphas = new java.util.TreeMap<String, Float>();
                    for (var material : value.getAsJsonObject().entrySet()) {
                        alphas.put(material.getKey(),
                            number(material.getValue(), "material_alpha." + material.getKey(), "a share", 0f, 1f));
                    }
                    source.materialAlpha = java.util.Map.copyOf(alphas);
                    continue;
                }
                case "stockings" -> {
                    var value = entry.getValue();
                    if (!value.isJsonArray()) {
                        throw new IOException(OVERRIDE_FILE + ": stockings must be a list of material names");
                    }
                    var names = new java.util.TreeSet<String>();
                    for (var element : value.getAsJsonArray()) {
                        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
                            throw new IOException(OVERRIDE_FILE + ": stockings must be a list of material names");
                        }
                        names.add(element.getAsString());
                    }
                    source.stockings = java.util.Set.copyOf(names);
                    continue;
                }
                case "woven_materials" -> {
                    var value = entry.getValue();
                    if (!value.isJsonArray()) {
                        throw new IOException(OVERRIDE_FILE + ": woven_materials must be a list of material names");
                    }
                    var names = new java.util.TreeSet<String>();
                    for (var element : value.getAsJsonArray()) {
                        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
                            throw new IOException(OVERRIDE_FILE + ": woven_materials must be a list of material names");
                        }
                        names.add(element.getAsString());
                    }
                    source.wovenMaterials = java.util.Set.copyOf(names);
                    continue;
                }
                case "woven_vertex_ranges" -> {
                    var value = entry.getValue();
                    var message = OVERRIDE_FILE + ": woven_vertex_ranges must be a list of [start, end) vertex pairs";
                    if (!value.isJsonArray()) {
                        throw new IOException(message);
                    }
                    var vertices = new java.util.BitSet();
                    for (var element : value.getAsJsonArray()) {
                        if (!element.isJsonArray() || element.getAsJsonArray().size() != 2) {
                            throw new IOException(message);
                        }
                        var start = (int) number(element.getAsJsonArray().get(0), "woven_vertex_ranges", "a vertex index",
                            0, Integer.MAX_VALUE);
                        var end = (int) number(element.getAsJsonArray().get(1), "woven_vertex_ranges", "a vertex index",
                            start, Integer.MAX_VALUE);
                        vertices.set(start, end);
                    }
                    source.wovenVertices = vertices;
                    continue;
                }
                case "anti_clip_hem_chains", "baked_spring_preview_bones", "back_keep_bones", "back_keep_exclude" -> {
                    var value = entry.getValue();
                    if (!value.isJsonArray()) {
                        throw new IOException(OVERRIDE_FILE + ": " + entry.getKey() + " must be a list of bone names");
                    }
                    var bones = new java.util.TreeSet<String>();
                    for (var element : value.getAsJsonArray()) {
                        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()
                            || !source.nodeNames.contains(element.getAsString())) {
                            throw new IOException(OVERRIDE_FILE + ": " + entry.getKey() + ": bone '" + element
                                + "' not found");
                        }
                        bones.add(element.getAsString());
                    }
                    var listed = java.util.Set.copyOf(bones);
                    switch (entry.getKey()) {
                        case "baked_spring_preview_bones" -> source.bakedSpringPreviewBones = listed;
                        case "back_keep_bones" -> source.backKeepBones = listed;
                        case "back_keep_exclude" -> source.backKeepExclude = listed;
                        default -> source.antiClipHemChains = listed;
                    }
                    continue;
                }
                default -> {
                }
            }
            if (entry.getKey().equals("outline") || entry.getKey().equals("cloth_colliders")
                || entry.getKey().equals("cloth_follow") || entry.getKey().equals("loco_transitions")
                || entry.getKey().equals("tac_reference") || entry.getKey().equals("prone_gun_style")
                || entry.getKey().equals("hip_cloth_contacts") || entry.getKey().equals("mmd_mutual_colliders")
                || entry.getKey().equals("gacha_springs") || entry.getKey().equals("skirt_rings")
                || entry.getKey().equals("island_hem_links") || entry.getKey().equals("endfield_mc2")
                || entry.getKey().equals("hair_look") || entry.getKey().equals("idle_breeze")
                || entry.getKey().startsWith("anti_clip")) {
                var value = entry.getValue();
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
                    throw new IOException(OVERRIDE_FILE + ": " + entry.getKey() + " must be true or false");
                }
                var on = value.getAsBoolean();
                switch (entry.getKey()) {
                    case "outline" -> source.outline = on;
                    case "cloth_colliders" -> source.clothColliders = on;
                    case "cloth_follow" -> source.clothFollow = on;
                    case "hip_cloth_contacts" -> source.hipClothContacts = on;
                    case "mmd_mutual_colliders" -> source.mmdMutualColliders = on;
                    case "gacha_springs" -> source.gachaSprings = on;
                    case "skirt_rings" -> source.skirtRings = on;
                    case "island_hem_links" -> source.islandHemLinks = on;
                    case "endfield_mc2" -> source.endfieldMc2 = on;
                    case "hair_look" -> source.hairLook = on;
                    case "anti_clip" -> source.antiClip = on;
                    case "anti_clip_colliders" -> source.antiClipColliders = on;
                    case "anti_clip_backstop" -> source.antiClipBackstop = on;
                    case "anti_clip_push" -> source.antiClipPush = on;
                    case "anti_clip_hem_colliders" -> source.antiClipHemColliders = on;
                    case "anti_clip_hem_links" -> source.antiClipHemLinks = on;
                    case "anti_clip_hem_link_collision" -> source.antiClipHemLinkCollision = on;
                    case "anti_clip_hem_sync" -> source.antiClipHemSync = on;
                    case "anti_clip_push_smooth" -> source.antiClipPushSmooth = on;
                    case "anti_clip_push_skin" -> source.antiClipPushSkin = on;
                    case "anti_clip_inertia" -> source.antiClipInertia = on;
                    case "loco_transitions" -> source.locoTransitions = on;
                    case "tac_reference" -> source.tacReference = on;
                    case "prone_gun_style" -> source.proneGunStyle = on;
                    case "idle_breeze" -> source.idleBreeze = on;
                    default -> throw new IOException(OVERRIDE_FILE + ": unknown key '" + entry.getKey() + "'");
                }
                continue;
            }
            if (!isKnownBone(entry.getKey())) {
                throw new IOException(OVERRIDE_FILE + ": unknown humanoid bone '" + entry.getKey() + "'");
            }
            var value = entry.getValue();
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new IOException(OVERRIDE_FILE + ": " + entry.getKey() + " must be a bone name string");
            }
            var node = source.nodeNames.indexOf(value.getAsString());
            if (node < 0) {
                throw new IOException(
                    OVERRIDE_FILE + ": bone '" + value.getAsString() + "' for " + entry.getKey() + " not found");
            }
            source.humanoid.put(entry.getKey(), node);
        }
    }

    private static float number(com.google.gson.JsonElement value, String key, String kind, float min, float max)
        throws IOException {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            var number = value.getAsFloat();
            if (number >= min && number <= max) {
                return number;
            }
        }
        throw new IOException(OVERRIDE_FILE + ": " + key + " must be " + kind + " from " + min + " to " + max);
    }

    /** A finite [x, y, z]; error otherwise. */
    private static org.joml.Vector3f point(com.google.gson.JsonElement value, String error) throws IOException {
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() != 3) {
            throw new IOException(error);
        }
        var xyz = new float[3];
        for (var k = 0; k < 3; k++) {
            var element = value.getAsJsonArray().get(k);
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()
                || !Float.isFinite(element.getAsFloat())) {
                throw new IOException(error);
            }
            xyz[k] = element.getAsFloat();
        }
        return new org.joml.Vector3f(xyz[0], xyz[1], xyz[2]);
    }

    /**
     * Derives hips as the closest common ancestor of the spine and the legs when it is missing or not such an ancestor,
     * and the pelvis bone (lowerBody) as the child of hips that carries both legs but not the spine.
     */
    static void complete(HumanoidSource source) throws IOException {
        var humanoid = source.humanoid;
        var spine = humanoid.get("spine");
        var leftLeg = humanoid.get("leftUpperLeg");
        var rightLeg = humanoid.get("rightUpperLeg");
        if (spine == null || leftLeg == null || rightLeg == null) {
            return;
        }
        var hips = humanoid.get("hips");
        if (hips == null || !isAncestor(source, hips, spine) || !isAncestor(source, hips, leftLeg)
            || !isAncestor(source, hips, rightLeg)) {
            var lower = humanoid.getOrDefault("lowerBody", leftLeg);
            hips = commonAncestor(source, spine, lower);
            if (hips < 0) {
                throw new IOException("The spine and legs share no ancestor bone to serve as hips");
            }
            humanoid.put("hips", hips);
        }
        if (humanoid.get("lowerBody") != null && humanoid.get("lowerBody").intValue() == hips) {
            humanoid.remove("lowerBody");
        }
        if (humanoid.get("lowerBody") == null) {
            // Walk up from the left thigh to the child of hips; a bone there other than the thigh is the pelvis.
            var current = leftLeg.intValue();
            for (var steps = 0;
                current >= 0 && source.skeletonParents.getInt(current) != hips && steps <= source.nodeCount();
                steps++) {
                current = source.skeletonParents.getInt(current);
            }
            if (current >= 0 && current != leftLeg && source.skeletonParents.getInt(current) == hips
                && isAncestor(source, current, rightLeg) && !isAncestor(source, current, spine)) {
                humanoid.put("lowerBody", current);
            }
        }
        if (spine.intValue() == hips) {
            throw new IOException("The spine bone is also the root of the legs");
        }
        guessFingers(source, "left");
        guessFingers(source, "right");
    }

    static final List<String> FINGERS = List.of("Thumb", "Index", "Middle", "Ring", "Little");
    private static final java.util.regex.Pattern FINGER_KEY = java.util.regex.Pattern
        .compile("(left|right)(Thumb|Index|Middle|Ring|Little)(Metacarpal|Proximal|Intermediate|Distal|[1-4])");
    private static final Set<String> FINGER_EXCLUDED =
        Set.of("end", "nub", "tip", "ik", "ctrl", "control", "target", "twist", "helper", "dummy", "null");

    /** Humanoid bone names accepted in humanoid.json. */
    static boolean isKnownBone(String key) {
        return HumanoidImport.REQUIRED_HUMANOID.contains(key) || OPTIONAL.contains(key)
            || FINGER_KEY.matcher(key).matches();
    }

    /**
     * When a hand has no mapped finger bones, finds them below it by name: thumb / index / middle / ring / pinky or
     * little, or numbered fingers (3ds Max Biped "Finger0" counts from the thumb, XNALara "finger 1" from 1). Segments
     * are keyed side + finger + 1..4 in hierarchy order.
     */
    private static void guessFingers(HumanoidSource source, String side) {
        var hand = source.humanoid.get(side + "Hand");
        if (hand == null || source.humanoid.keySet().stream()
            .anyMatch(key -> FINGER_KEY.matcher(key).matches() && key.startsWith(side))) {
            return;
        }
        var candidates = new HashMap<Integer, List<String>>();
        var zeroBased = false;
        for (var node = 0; node < source.nodeCount(); node++) {
            if (!isAncestor(source, hand, node)) {
                continue;
            }
            var tokens = tokens(source.nodeNames.get(node));
            if (tokens.stream().anyMatch(FINGER_EXCLUDED::contains)) {
                continue;
            }
            candidates.put(node, tokens);
            var digit = fingerDigit(tokens);
            zeroBased |= digit == 0;
        }
        var segments = new HashMap<String, List<Integer>>();
        for (var entry : candidates.entrySet()) {
            var finger = fingerOf(entry.getValue(), zeroBased);
            if (finger != null) {
                segments.computeIfAbsent(finger, ignored -> new ArrayList<>()).add(entry.getKey());
            }
        }
        for (var entry : segments.entrySet()) {
            var nodes = entry.getValue();
            nodes.sort(java.util.Comparator.comparingInt(node -> depth(source, node)));
            for (var i = 0; i < Math.min(nodes.size(), 4); i++) {
                source.humanoid.put(side + entry.getKey() + (i + 1), nodes.get(i));
            }
        }
    }

    private static String fingerOf(List<String> tokens, boolean zeroBased) {
        if (tokens.contains("thumb")) {
            return "Thumb";
        }
        if (tokens.contains("index") || tokens.contains("pointer")) {
            return "Index";
        }
        if (tokens.contains("middle")) {
            return "Middle";
        }
        if (tokens.contains("ring")) {
            return "Ring";
        }
        if (tokens.contains("pinky") || tokens.contains("little")) {
            return "Little";
        }
        var digit = fingerDigit(tokens);
        if (digit >= 0) {
            var index = digit - (zeroBased ? 0 : 1);
            return index >= 0 && index < FINGERS.size() ? FINGERS.get(index) : null;
        }
        return null;
    }

    /** First digit of the number following "finger" ("Finger12" gives 1), or -1. */
    private static int fingerDigit(List<String> tokens) {
        var at = tokens.indexOf("finger");
        if (at < 0 || at + 1 >= tokens.size()) {
            return -1;
        }
        var next = tokens.get(at + 1);
        return Character.isDigit(next.charAt(0)) ? next.charAt(0) - '0' : -1;
    }

    /** Throws listing every missing or out-of-chain humanoid bone. */
    static void validate(HumanoidSource source) throws IOException {
        var problems = new ArrayList<String>();
        for (var required : HumanoidImport.REQUIRED_HUMANOID) {
            var node = source.humanoid.get(required);
            if (node == null || node < 0 || node >= source.nodeCount()) {
                problems.add(required + " missing");
            }
        }
        if (problems.isEmpty()) {
            for (var side : List.of("left", "right")) {
                chain(source, problems, side + "UpperArm", side + "LowerArm");
                chain(source, problems, side + "LowerArm", side + "Hand");
                chain(source, problems, side + "UpperLeg", side + "LowerLeg");
                chain(source, problems, side + "LowerLeg", side + "Foot");
            }
        }
        if (!problems.isEmpty()) {
            throw new IOException("Cannot map humanoid bones (" + String.join(", ", problems) + "); add "
                + OVERRIDE_FILE + " next to the model mapping humanoid bone names to bone names");
        }
    }

    private static void chain(HumanoidSource source, List<String> problems, String upper, String lower) {
        if (!isAncestor(source, source.humanoid.get(upper), source.humanoid.get(lower))) {
            problems.add(lower + " is not below " + upper);
        }
    }

    static boolean isAncestor(HumanoidSource source, int ancestor, int node) {
        var steps = 0;
        for (var current = source.skeletonParents.getInt(node); current >= 0 && steps++ <= source.nodeCount();
            current = source.skeletonParents.getInt(current)) {
            if (current == ancestor) {
                return true;
            }
        }
        return false;
    }

    private static int commonAncestor(HumanoidSource source, int a, int b) {
        var ancestors = new HashSet<Integer>();
        for (var current = source.skeletonParents.getInt(a); current >= 0 && ancestors.add(current);
            current = source.skeletonParents.getInt(current)) {
        }
        var steps = 0;
        for (var current = source.skeletonParents.getInt(b); current >= 0 && steps++ <= source.nodeCount();
            current = source.skeletonParents.getInt(current)) {
            if (ancestors.contains(current)) {
                return current;
            }
        }
        return -1;
    }
}
