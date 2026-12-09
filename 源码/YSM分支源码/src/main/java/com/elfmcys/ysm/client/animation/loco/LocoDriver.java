package com.elfmcys.ysm.client.animation.loco;

import com.elfmcys.ysm.client.animation.AnimationRegister;
import com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate;
import com.elfmcys.ysm.client.animation.stage.StagePlayback;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.builder.LoopType;
import com.elfmcys.ysm.geckolib3.core.controller.CodedAnimationController;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import net.minecraft.world.entity.LivingEntity;
import org.jetbrains.annotations.Nullable;

/**
 * A main-predicate branch for models with walk and run starts and stops: feeds {@link LocoStateMachine} and plays its
 * answer on the main controller (one driver per predicate and clip set, so per player). The main set plays the clips
 * the default branch would (idle, walk, run, loco:*); the gun set plays TACZ's main channel (tac:idle, tac:walk,
 * tac:run, tac:loco:*). Models without a set's clips never get past {@link #available}, and play exactly as before.
 *
 * <p>
 * As a {@link CodedAnimationController.LocoFollower} the gun set's driver keeps TACZ's sprint hold clips (tac:run:*,
 * played by the hold_mainhand controller) on the phase of the legs' loop: the same timeline, scaled to the clip's
 * length.
 */
public final class LocoDriver implements LocoStateMachine.Model, CodedAnimationController.LocoFollower {
    /** How the branch plays a state the machine passes on (and idle): as it would without starts and stops. */
    public interface Passthrough {
        PlayState play(AnimationEvent<?> event, String animationName, LoopType loopType);
    }

    private final LocoStateMachine machine;
    private final Passthrough passthrough;
    private final LocoStateMachine.Tick tick = new LocoStateMachine.Tick();
    private CodedAnimationController<?> controller;
    private int model;
    private boolean available;

    /** The default branch's set. */
    public LocoDriver() {
        this("", IAnimationPredicate::playAnimation);
    }

    /** The set of clips named prefix + the main set's names, passing other states on through passthrough. */
    public LocoDriver(String prefix, Passthrough passthrough) {
        this.machine = new LocoStateMachine(prefix);
        this.passthrough = passthrough;
    }

    /** Whether the playing model has the set's clips (read once per model and animation source). */
    public boolean available(AnimationEvent<?> event) {
        var current = event.getCodedController();
        if (current == null) {
            return false;
        }
        if (current != controller || current.locoModel() != model) {
            controller = current;
            model = current.locoModel();
            available = machine.attach(this);
            var rejection = machine.rejection();
            if (rejection != null) {
                var entity = event.getAnimatableEntity();
                var who = entity.getModelId() + " (" + entity.getEntity().getName().getString() + ")";
                com.elfmcys.ysm.YesSteveModel.LOGGER.warn(
                    "Model {}: walk/run starts and stops off, plain walk and run instead; clip lengths {}", who,
                    rejection);
            }
        }
        return available;
    }

    /** The sample the predicate fills with the entity's latest tick before {@link #play}. */
    public LocoStateMachine.Tick tick() {
        return tick;
    }

    /**
     * Fills {@link #tick} with the entity's latest tick: horizontal and vertical displacement, ground and sprint flags,
     * and for the local player (local) its movement input and footstep counter; other bodies (remote players, maids)
     * are known only by their (interpolated) positions.
     */
    public void sample(int entityTick, LivingEntity entity, boolean local) {
        tick.tick = entityTick;
        var dx = entity.getX() - entity.xo;
        var dz = entity.getZ() - entity.zo;
        tick.dx = dx;
        tick.dy = entity.position().y - entity.yo;
        tick.dz = dz;
        // AnimationRegister's walk_back test: against the body's facing by more than ~107 degrees.
        var squared = dx * dx + dz * dz;
        var yaw = Math.toRadians(entity.yBodyRot);
        tick.backward = squared >= 1e-8
            && (-Math.sin(yaw) * dx + Math.cos(yaw) * dz) / Math.sqrt(squared) < -0.3;
        tick.onGround = entity.onGround();
        tick.sprinting = entity.isSprinting();
        tick.intent = !local ? -1 : entity.zza != 0 || entity.xxa != 0 ? 1 : 0;
        // The footstep counter: a step sounds as it passes each whole number (others' does not advance here).
        tick.steps = local ? entity.moveDist : Double.NaN;
    }

    /**
     * Plays what the state machine wants for the predicate's matched state (name and loop type as registered). A model
     * with airborne stage clips ({@link StagePlayback#gait}) keeps its ground gait while in the air, the machine seeing
     * it on the ground then, and the jump is laid over it by the air controllers.
     */
    public PlayState play(AnimationEvent<?> event, String animationName, LoopType loopType) {
        var sprintIntent =
            tick.sprinting && (tick.intent == 1 || tick.intent < 0 && Math.hypot(tick.dx, tick.dz) > 0.02);
        var routed = StagePlayback.gait(event, animationName, sprintIntent);
        var onGround = tick.onGround;
        if (!routed.equals(animationName)) {
            tick.onGround = true;
            animationName = routed;
        }
        var family = switch (animationName) {
            case AnimationRegister.IDLE -> LocoStateMachine.STAND;
            case "walk", "run" -> LocoStateMachine.GAIT;
            case "jump" -> LocoStateMachine.AIRBORNE;
            default -> LocoStateMachine.OTHER;
        };
        var out = machine.frame(family, tick, event.renderTicks, event.getPartialTick());
        tick.onGround = onGround;
        if (out.kind == LocoStateMachine.LOCO) {
            if (controller.setLocoAnimation(out.clip, out.origin, out.start, out.rate, out.loop, out.blend, out.serial,
                out.handOffLoop, out.buckets, out.layer)) {
                return PlayState.CONTINUE;
            }
            machine.reset();
        } else if (out.kind == LocoStateMachine.IDLE) {
            return passthrough.play(event, AnimationRegister.IDLE, LoopType.LOOP);
        }
        return passthrough.play(event, animationName, loopType);
    }

    /** Whether the run loop plays as of the entity's tick (the gun sprint's hold clips follow it then). */
    public boolean runLooping(int entityTick) {
        return available && machine.looping(LocoStateMachine.RUN, entityTick);
    }

    /** A sprint hold clip (tac:run:<class>, tac:run$<gun>) on the legs' loop timeline, its length for the cycle. */
    @Override
    public boolean follow(CodedAnimationController<?> hold, String animationName, @Nullable LoopType loopType) {
        if (!animationName.startsWith("tac:run")) {
            return false;
        }
        var clip = hold.resolveLoco(animationName);
        if (clip == null || clip.animationLength <= 0) {
            return false;
        }
        return hold.setLocoAnimation(animationName, machine.loopOrigin(), machine.loopPhase0() * clip.animationLength,
            clip.animationLength * machine.loopPhaseRate(), true, LocoStateMachine.BLEND_TICKS, machine.serial(), null,
            0, null);
    }

    @Override
    public float seconds(String clip) {
        var animation = controller.resolveLoco(clip);
        return animation == null ? -1f : animation.animationLength / 20f;
    }

    @Override
    public int handOff(String start) {
        return controller.locoHandOff(start);
    }

    @Override
    public float layerShare() {
        return controller.locoLayerShare();
    }
}
