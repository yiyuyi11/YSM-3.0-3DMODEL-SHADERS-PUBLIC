package com.elfmcys.ysm.client.animation.stage;

import com.elfmcys.ysm.client.compat.bfm.BfmCompat;
import com.elfmcys.ysm.client.compat.tacz.TACZCompat;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.entity.CustomPlayerEntity;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.controller.CodedAnimationController;
import com.elfmcys.ysm.geckolib3.core.controller.CodedAnimationController.BoneLayers;
import com.elfmcys.ysm.geckolib3.core.controller.HybridAnimationController;
import com.elfmcys.ysm.geckolib3.core.controller.IAnimationController;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneTopLevelSnapshot;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.BiFunction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BrushItem;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.FlintAndSteelItem;
import net.minecraft.world.item.FoodOnAStickItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ProjectileWeaponItem;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.TieredItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.UseAnim;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

/**
 * Optional third-person "stage:" clips, chosen by the observed state of a player (times in game ticks). Every branch
 * starts by asking whether the model has {@code stage:fall}: models without it play exactly as without this class.
 *
 * <p>
 * Airborne: {@link #gait} (from {@link com.elfmcys.ysm.client.animation.loco.LocoDriver#play}) keeps the main
 * controller on the ground gait while the player is in the air, so the gait's Root and DownBody go on under the jump;
 * the controllers {@value #AIR_LEGS} (before post_main: {@code stage:jump_up} while rising in the first 12 ticks, then
 * {@code stage:fall}, or {@code stage:plain_jump_body} for a jump off the ground with empty hands or tools) and
 * {@value #AIR_ARMS} (before post_hold: {@code stage:jump_arms} / {@code stage:fall_arms} / {@code
 * stage:plain_jump_arms} with empty hands or tools, else {@code stage:held_air_up} / {@code stage:held_air_fall}, a
 * torso under the held items' arms) lay the jump over it. Each takeoff alternates the side the jump leads with: every
 * other jump plays the clips' mirror images ({@code <clip>_r}) where the model has them, so two jumps in a row never
 * look the same. A tool or sword keeps its hold: that arm's chain above the hand turns with the clip over the hold
 * pose, the hand keeps the hold's grip ({@link #heldLayers}). A TACZ gun's hold keys the chest and head it aims with:
 * the torso clip only sways them a little over that hold and never as its mirror image ({@link #gunLayers}), so the
 * gun stays on its aim while the legs jump. The clips come with the model's overlay or, for every imported humanoid
 * without its own, from the importer's default motion clips (ImportMotionDefaults).
 *
 * <p>
 * Other states ({@link #route}, at the start of
 * {@link com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate}'s playAnimation): a model's own stage clips
 * for slow walking backwards, sword variants, deaths, hurts, swimming directions, slides, rolls, seats, Carry On and
 * bow phases, fishing reels; {@link #finish} plays the matching ending (bow release, carry out, seat out) on the use,
 * Carry On and vehicle controllers as they stop.
 */
public final class StagePlayback {
    /** Controller names (player.&lt;name&gt;) PlayerControllerCollection registers. */
    public static final String AIR_LEGS = "ysm_air_legs";
    public static final String AIR_ARMS = "ysm_air_arms";
    /** {@link #finish} channels: the use, Carry On and vehicle controllers. */
    public static final int USE = 0;
    public static final int CARRY_ON = 1;
    public static final int VEHICLE = 2;
    private static final String PREFIX = "stage:";
    private static final String GATE = PREFIX + "fall";
    private static final Map<AnimatableEntity<?>, State> STATES = new WeakHashMap<>();
    private static final TagKey<Item> MC_TOOLS =
        TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath("minecraft", "tools"));
    // NeoForge 1.21's conventional tools tag (Forge 1.20's forge:tools)
    private static final TagKey<Item> MOD_TOOLS =
        TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath("c", "tools"));
    /** {@link #heldLayers}: the share of the air clip's arm turns a holding arm takes, and the cap per bone (degrees). */
    private static final float HELD_SHARE = 0.45f;
    private static final float HELD_CAP = 45f;
    /**
     * {@link #gunLayers}: the share of the air torso clip's turn a TACZ gun's hold takes over its own chest and head, and
     * the cap per bone (degrees), so the gun leaves its aim by a few degrees at most.
     */
    private static final float GUN_SHARE = 0.15f;
    private static final float GUN_CAP = 3f;
    /** Share of the speed Minecraft's ground (friction 0.6) keeps each tick: a push p settles at p / (1 - it). */
    private static final double GROUND_KEEPS = 0.546;

    private StagePlayback() {}

    private static final class State {
        int tick = -1000, hookStart = -1000, reelUntil = -1000, air = -1000, lastAir = -1000;
        int hurt = -1000, hurtVersion, seat = -1000, lastSeat = -1000, lastCarry = -1000, carry = -1000,
            carryOut = -1000;
        int bow = -1000, lastBow = -1000, release = -1000, seatOut = -1000;
        boolean hook, leftBow, plainJump, mirrorJump;
        /**
         * {@link #heldLayers} per hand set (right, left, both) and {@link #gunLayers} (3), made for the controller's model
         * {@link #layersModel}.
         */
        final BoneLayers[] layers = new BoneLayers[4];
        int layersModel = -1;
        int swordVariant, lastSwordTick = -1000, lastSwingPhase = -1;
        String seatSize = "medium", groundGait = "idle";
        /** Walking backwards ({@link #slowBack}): the tick last seen, its speed (b/s), the steady slow ticks. */
        int backTick = -1000, backSteady;
        double backSpeed;
        boolean slowBack;
        /** The horizontal displacement of the latest tick observed, and of the tick before (NaN when unseen). */
        double moveX, moveZ, lastMoveX = Double.NaN, lastMoveZ = Double.NaN;

        /**
         * Whether walking backwards plays the slow clip, sampled once per tick: it starts only after the speed has
         * stayed slow and steady (0.8 to 1.25 times the tick before) for 4 ticks, so never while speeding up into or
         * slowing down out of walk_back, and then stays while the speed is slow, to the end of the state. A slow push
         * (slowPush: the local player walking slowly, the slow-walk mod or an item in use) starts it at once, so
         * turning or setting off at a slow walk never shows the walk_back clip, which is the jog's.
         */
        boolean slowBack(Player p, int now, double speed, boolean slow, boolean slowPush) {
            if (now != backTick) {
                boolean continued = now - backTick <= 3;
                boolean steady = continued && speed > .01 && speed >= backSpeed * .8 && speed <= backSpeed * 1.25;
                backSteady = steady && slow ? backSteady + 1 : 0;
                slowBack = p.onGround() && slow && (continued && slowBack || backSteady >= 4 || slowPush);
                backSpeed = speed;
                backTick = now;
            }
            return slowBack;
        }

        /**
         * Blocks a second the latest tick's push settles at on the ground (its displacement less the share of the tick
         * before's that Minecraft's ground keeps, 0.6 x 0.91), NaN when the tick before went unseen.
         */
        double settledSpeed() {
            double x = moveX - GROUND_KEEPS * lastMoveX, z = moveZ - GROUND_KEEPS * lastMoveZ;
            return Math.sqrt(x * x + z * z) * 20 / (1 - GROUND_KEEPS);
        }

        void observe(Player p, int now) {
            if (tick == now) {
                return;
            }
            lastMoveX = now - tick == 1 ? moveX : Double.NaN;
            lastMoveZ = now - tick == 1 ? moveZ : Double.NaN;
            moveX = p.getX() - p.xo;
            moveZ = p.getZ() - p.zo;
            boolean active = p.fishing != null;
            if (active && !hook) {
                hookStart = now;
            }
            if (!active && hook && now - hookStart >= 3) {
                reelUntil = now + 4;
            }
            if (now - tick > 4) {
                reelUntil = -1000;
            }
            tick = now;
            hook = active;
        }
    }

    private static String direction(Player p) {
        double x = p.getX() - p.xo, z = p.getZ() - p.zo, y = p.getY() - p.yo;
        double h = Math.hypot(x, z);
        if (Math.abs(y) > Math.max(.025, h * 1.4)) {
            return y > 0 ? "up" : "down";
        }
        if (h < .008) {
            return "forward";
        }
        double yaw = Math.toRadians(p.getYRot());
        int sector = Math.floorMod((int)Math.round(Math.atan2(-x * Math.cos(yaw) - z * Math.sin(yaw),
            -x * Math.sin(yaw) + z * Math.cos(yaw)) / (Math.PI / 4)), 8);
        return new String[] {"forward", "forwardright", "right", "backwardright", "backward", "backwardleft", "left",
            "forwardleft"}[sector];
    }

    private static boolean play(AnimationEvent<?> e, String id) {
        if (id == null || e.getAnimatableEntity().getAnimation(PREFIX + id) == null) {
            return false;
        }
        e.getCodedController().setAnimation(PREFIX + id);
        return true;
    }

    private static State state(AnimationEvent<?> e, Player p) {
        State s = STATES.computeIfAbsent(e.getAnimatableEntity(), k -> new State());
        s.observe(p, e.getEntityTickCount());
        return s;
    }

    /**
     * The main controller's state for LocoDriver: while airborne ("jump") the ground gait it last had (the air
     * controllers lay the jump over it), run again on landing within two ticks of the air while sprinting; and the
     * airborne bookkeeping (takeoff tick, whether it is a plain jump: upward off the ground with empty hands or tools).
     */
    public static String gait(AnimationEvent<?> e, String name, boolean sprintIntent) {
        if (!(e.getAnimatableEntity().getEntity() instanceof Player p) || e.getAnimatableEntity().getAnimation(GATE)
            == null) {
            return name;
        }
        State s = state(e, p);
        int now = e.getEntityTickCount();
        boolean grounded = p.onGround();
        boolean movingState = name.equals("walk") || name.equals("idle") || name.equals("jump");
        boolean running = name.equals("run") || (movingState && sprintIntent);
        boolean resumeRun = grounded && now - s.lastAir <= 2 && running;
        if (resumeRun) {
            name = "run";
        }
        if (grounded && name.equals("jump")) {
            name = "idle";
        }
        if (name.equals("jump")) {
            if (now - s.lastAir > 2) {
                s.air = now;
                s.plainJump = p.getY() > p.yo && airHands(p);
                s.mirrorJump = !s.mirrorJump;
            }
            if (!airHands(p)) {
                s.plainJump = false;
            }
            s.lastAir = now;
            return s.groundGait;
        }
        if (p.onGround()) {
            s.groundGait = (name.equals("walk") || name.equals("run")) ? name : "idle";
        }
        if (!name.equals("idle") && !name.equals("walk") && !name.equals("run")) {
            s.lastAir = -1000;
        }
        return name;
    }

    /** The {@value #AIR_LEGS} controller: legs and torso in the air. */
    public static BiFunction<String, CustomPlayerEntity, IAnimationController<CustomPlayerEntity>> airFactory() {
        return (name, entity) -> new HybridAnimationController<>(entity, name, .12f, e -> {
            Player p = entity.getEntity();
            if (entity.getAnimation(GATE) == null) {
                return PlayState.STOP;
            }
            State s = state(e, p);
            int now = e.getEntityTickCount();
            String id = null;
            if (!p.onGround() && now == s.lastAir) {
                id = p.getY() - p.yo > .015 && now - s.air < 12 ? "jump_up" : "fall";
            }
            if (id != null && s.plainJump && entity.getAnimation(PREFIX + "plain_jump_body") != null) {
                id = "plain_jump_body";
            }
            return play(e, side(entity, s, id)) ? PlayState.CONTINUE : PlayState.STOP;
        });
    }

    /** The airborne clip for this jump's side: its mirror image every other jump, where the model has one. */
    @Nullable
    private static String side(AnimatableEntity<?> entity, State s, @Nullable String id) {
        if (id == null || !s.mirrorJump) {
            return id;
        }
        String[] image = MIRRORED.get(id);
        return image != null && entity.getAnimation(image[1]) != null ? image[0] : id;
    }

    /** The airborne clips' mirror images: id -> {image id, its clip name}. */
    private static final Map<String, String[]> MIRRORED = mirrored("jump_up", "fall", "plain_jump_body", "held_air_up",
        "held_air_fall", "jump_arms", "fall_arms", "plain_jump_arms");

    private static Map<String, String[]> mirrored(String... ids) {
        var result = new HashMap<String, String[]>();
        for (var id : ids) {
            result.put(id, new String[] {id + "_r", PREFIX + id + "_r"});
        }
        return result;
    }

    /**
     * The {@value #AIR_ARMS} controller: arms in the air over the hold controllers (a tool's arm turning over its hold,
     * {@link #heldLayers}), or a torso under other held items (under a TACZ gun's hold a sway of its own torso,
     * {@link #gunLayers}).
     */
    public static BiFunction<String, CustomPlayerEntity, IAnimationController<CustomPlayerEntity>> armFactory() {
        return (name, entity) -> new HybridAnimationController<>(entity, name, .12f, e -> {
            Player p = entity.getEntity();
            if (p.onGround() || entity.getAnimation(PREFIX + "jump_arms") == null) {
                return PlayState.STOP;
            }
            State s = state(e, p);
            int now = e.getEntityTickCount();
            if (now != s.lastAir) {
                return PlayState.STOP;
            }
            var controller = e.getCodedController();
            if (!airHands(p)) {
                String torso = p.getY() - p.yo > .015 && now - s.air < 12 ? "held_air_up" : "held_air_fall";
                if (TACZCompat.gunMain(p)) {
                    layer(controller, gunLayers(s, controller));
                    return play(e, torso) ? PlayState.CONTINUE : PlayState.STOP;
                }
                layer(controller, null);
                return play(e, side(entity, s, torso)) ? PlayState.CONTINUE : PlayState.STOP;
            }
            String clip = p.getY() - p.yo > .015 && now - s.air < 12 ? "jump_arms" : "fall_arms";
            if (s.plainJump && entity.getAnimation(PREFIX + "plain_jump_arms") != null) {
                clip = "plain_jump_arms";
            }
            layer(controller, heldLayers(s, controller, tool(p.getMainHandItem()), tool(p.getOffhandItem())));
            return play(e, side(entity, s, clip)) ? PlayState.CONTINUE : PlayState.STOP;
        });
    }

    /** Sets the controller's bone layers; a change starts its clip again (a beginning transition from the pose now). */
    private static void layer(CodedAnimationController<?> controller, @Nullable BoneLayers layers) {
        if (controller.boneLayers() != layers) {
            controller.setBoneLayers(layers);
            controller.indicateReload();
        }
    }

    /**
     * The {@value #AIR_ARMS} bone layers for tools in the hands (mainhand: the right arm, offhand: the left, as the hold
     * clips), null without one: on a holding side the hand and the bones below it keep the hold clip's pose (the grip
     * and the item's angle in the hand); the arm chain above the hand up to the bone both hands hang from (clavicle,
     * upper arm, forearm) turns over the hold pose by {@value #HELD_SHARE} of the clip's turn, at most {@value
     * #HELD_CAP} degrees per bone, the upper arm never above shoulder level nor behind the body (nor beyond the hold's
     * own), so the item stays in front and low; the torso and a free arm play the clip.
     */
    @Nullable
    private static BoneLayers heldLayers(State s, CodedAnimationController<?> controller, boolean right, boolean left) {
        if (!right && !left) {
            return null;
        }
        int set = (right ? 1 : 0) + (left ? 2 : 0) - 1;
        if (fresh(s, controller).layers[set] == null) {
            s.layers[set] = layers(controller.modelBones(), right, left);
        }
        return s.layers[set];
    }

    /**
     * The {@value #AIR_ARMS} bone layers under a TACZ gun's hold: every bone turns over the hold pose by {@value
     * #GUN_SHARE} of the torso clip's turn since its first key, at most {@value #GUN_CAP} degrees, so the hold's chest
     * twist and head (the gun's aim) stay and the jump only sways them.
     */
    private static BoneLayers gunLayers(State s, CodedAnimationController<?> controller) {
        if (fresh(s, controller).layers[3] == null) {
            int count = 0;
            for (var bone : controller.modelBones()) {
                if (bone != null) {
                    count = Math.max(count, bone.bone.getBoneIndex() + 1);
                }
            }
            var layers = new BoneLayers(new byte[count], new Vector3f[count], GUN_SHARE,
                (float)Math.toRadians(GUN_CAP));
            Arrays.fill(layers.layer(), CodedAnimationController.LAYER_RELATIVE);
            s.layers[3] = layers;
        }
        return s.layers[3];
    }

    /** The entity's state with its cached bone layers dropped when the controller's model changed since they were made. */
    private static State fresh(State s, CodedAnimationController<?> controller) {
        if (s.layersModel != controller.locoModel()) {
            s.layersModel = controller.locoModel();
            Arrays.fill(s.layers, null);
        }
        return s;
    }

    private static BoneLayers layers(List<BoneTopLevelSnapshot> bones, boolean right, boolean left) {
        var byName = new HashMap<String, AnimatedGeoBone>();
        int count = 0;
        for (var bone : bones) {
            if (bone != null) {
                byName.put(bone.bone.getName(), bone.bone);
                count = Math.max(count, bone.bone.getBoneIndex() + 1);
            }
        }
        var layers = new BoneLayers(new byte[count], new Vector3f[count], HELD_SHARE,
            (float)Math.toRadians(HELD_CAP));
        var rightHand = byName.get("RightHand");
        var leftHand = byName.get("LeftHand");
        if (rightHand != null && leftHand != null) {
            if (right) {
                mark(layers, bones, byName, rightHand, leftHand, byName.get("RightForeArm"));
            }
            if (left) {
                mark(layers, bones, byName, leftHand, rightHand, byName.get("LeftForeArm"));
            }
        }
        return layers;
    }

    private static void mark(BoneLayers layers, List<BoneTopLevelSnapshot> bones, Map<String, AnimatedGeoBone> byName,
        AnimatedGeoBone hand, AnimatedGeoBone other, @Nullable AnimatedGeoBone elbow) {
        var shared = new HashSet<AnimatedGeoBone>();
        for (var bone = other; bone != null; bone = byName.get(bone.getBoneData().parent())) {
            shared.add(bone);
        }
        for (var snapshot : bones) {
            if (snapshot == null) {
                continue;
            }
            for (var bone = snapshot.bone; bone != null; bone = byName.get(bone.getBoneData().parent())) {
                if (bone == hand) {
                    layers.layer()[snapshot.bone.getBoneIndex()] = CodedAnimationController.LAYER_KEEP;
                    break;
                }
            }
        }
        boolean aboveElbow = false;
        for (var bone = byName.get(hand.getBoneData().parent()); bone != null && !shared.contains(bone);
            bone = byName.get(bone.getBoneData().parent())) {
            layers.layer()[bone.getBoneIndex()] = CodedAnimationController.LAYER_RELATIVE;
            if (aboveElbow) {
                // Upper arm and clavicle: their direction to the elbow is kept from rising or swinging back.
                var direction = new Vector3f(elbow.getPivot()).sub(bone.getPivot());
                if (direction.lengthSquared() > 1e-6f) {
                    layers.level()[bone.getBoneIndex()] = direction.normalize();
                }
            }
            aboveElbow |= bone == elbow;
        }
    }

    private static boolean ordinary(ItemStack stack) {
        if (stack.isEmpty()) {
            return true;
        }
        Item item = stack.getItem();
        return !(item instanceof TieredItem || item instanceof FishingRodItem || item instanceof ProjectileWeaponItem
            || item instanceof TridentItem || item instanceof ShieldItem || item instanceof ShearsItem
            || item instanceof FlintAndSteelItem || item instanceof BrushItem || item instanceof FoodOnAStickItem
            || stack.is(MC_TOOLS) || stack.is(MOD_TOOLS) || TACZCompat.getGunId(stack) != null);
    }

    /** Hands that take the empty-hand air clips: each empty (passive) or a tool or sword, no use or swing. */
    private static boolean airHands(Player p) {
        return !p.isUsingItem() && !p.swinging && (passive(p.getMainHandItem()) || tool(p.getMainHandItem()))
            && (passive(p.getOffhandItem()) || tool(p.getOffhandItem()));
    }

    /** A tool or sword (tiered or in minecraft:tools), not a gun: its hold stays through the air clips. */
    private static boolean tool(ItemStack stack) {
        return !stack.isEmpty() && (stack.getItem() instanceof TieredItem || stack.is(MC_TOOLS))
            && TACZCompat.getGunId(stack) == null;
    }

    private static boolean passive(ItemStack item) {
        return item.isEmpty() || (ordinary(item) && item.getUseAnimation() == UseAnim.NONE
            && !item.isDamageableItem());
    }

    /** A model's own stage clip in place of the named one; true when one plays. */
    public static boolean route(AnimationEvent<?> e, String n) {
        if (n == null || n.startsWith(PREFIX) || !(e.getAnimatableEntity().getEntity() instanceof Player p)) {
            return false;
        }
        if (e.getAnimatableEntity().getAnimation(GATE) == null) {
            return false;
        }
        State s = state(e, p);
        int now = e.getEntityTickCount();
        String clip = null;
        switch (n) {
            case "walk_back", "tac:walk_back" -> {
                double speed = Math.hypot(p.getX() - p.xo, p.getZ() - p.zo) * 20;
                boolean gun = TACZCompat.gunMain(p);
                boolean slowPush = p instanceof net.minecraft.client.player.LocalPlayer && (p.xxa != 0 || p.zza != 0)
                    && s.settledSpeed() < 4;
                if (s.slowBack(p, now, speed, speed < 4 || gun && TACZCompat.isAiming(p), slowPush)) {
                    clip = gun ? "slow_back_legs" : "slow_back";
                }
            }
            case "swing:sword" -> {
                if (BfmCompat.isCrawling(p) || BfmCompat.isProne(p)) {
                    break;
                }
                int phase = p.swingTime;
                if (s.lastSwordTick != now && (now - s.lastSwordTick > 1 || phase < s.lastSwingPhase || phase == 0)) {
                    s.swordVariant = s.swordVariant % 4 + 1;
                }
                s.lastSwordTick = now;
                s.lastSwingPhase = phase;
                if (s.swordVariant != 3) {
                    clip = "sword_" + Math.max(1, s.swordVariant);
                }
            }
            case "death" -> clip = "death" + (1 + Math.floorMod(p.getId(), 5));
            case "attacked" -> {
                if (now - s.hurt > 2) {
                    s.hurtVersion = 1 + s.hurtVersion % 5;
                }
                s.hurt = now;
                clip = "hurt" + Math.max(1, s.hurtVersion);
            }
            case "swim" -> clip = "swim_" + direction(p);
            case "swim_stand" -> clip = "swim_idle";
            case "bfm:slide", "bfm:slide_crouch" -> clip = "slide";
            case "parcool:roll_front" -> clip = "roll";
            case "sit" -> {
                if (now - s.lastSeat > 2) {
                    s.seat = now;
                    Entity v = p.getVehicle();
                    double height = v == null ? .65 : p.getY() - v.getY();
                    s.seatSize = height < .42 ? "low" : height > .88 ? "high" : "medium";
                }
                s.lastSeat = now;
                clip = "seat_" + s.seatSize + (now - s.seat < 13 ? "_in" : "_loop");
            }
            case "carryon:block", "carryon:entity", "carryon:player" -> {
                if (now - s.lastCarry > 2) {
                    s.carry = now;
                }
                s.lastCarry = now;
                clip = now - s.carry < 22 ? "carry_in" : "carry";
            }
            case "use_mainhand:bow", "use_offhand:bow" -> {
                boolean left = n.contains("offhand");
                if (now - s.lastBow > 2 || left != s.leftBow) {
                    s.bow = now;
                }
                s.lastBow = now;
                s.leftBow = left;
                clip = (now - s.bow < 16 ? "bow_load" : "bow_hold") + (left ? "" : "_left");
            }
            case "swing:fishing_rod", "swing_offhand:fishing_rod" -> {
                if (now <= s.reelUntil || (s.hook && now - s.hookStart >= 3)) {
                    clip = "reel" + (n.contains("offhand") ? "_left" : "");
                }
            }
            default -> {
            }
        }
        return play(e, clip);
    }

    /**
     * A controller's result as it stops, or the model's ending clip on the same controller (channel {@link #USE}: bow
     * release, {@link #CARRY_ON}: carry out, {@link #VEHICLE}: seat out), so dropping a box never replaces the walking
     * legs.
     */
    public static PlayState finish(PlayState result, AnimationEvent<?> e, int channel) {
        if (result != PlayState.STOP || !(e.getAnimatableEntity().getEntity() instanceof Player p)) {
            return result;
        }
        if (e.getAnimatableEntity().getAnimation(GATE) == null) {
            return result;
        }
        State s = state(e, p);
        int now = e.getEntityTickCount();
        String id = null;
        if (channel == USE) {
            if (now - s.lastBow <= 2) {
                s.release = now + 14;
                s.lastBow = -1000;
            }
            if (now < s.release) {
                id = "bow_release" + (s.leftBow ? "" : "_left");
            }
        } else if (channel == CARRY_ON) {
            if (now - s.lastCarry <= 2) {
                s.carryOut = now + 22;
                s.lastCarry = -1000;
            }
            if (now < s.carryOut) {
                id = "carry_out";
            }
        } else {
            if (now - s.lastSeat <= 2) {
                s.seatOut = now + 15;
                s.lastSeat = -1000;
            }
            if (now < s.seatOut) {
                id = "seat_" + s.seatSize + "_out";
            }
        }
        return play(e, id) ? PlayState.CONTINUE : result;
    }
}
