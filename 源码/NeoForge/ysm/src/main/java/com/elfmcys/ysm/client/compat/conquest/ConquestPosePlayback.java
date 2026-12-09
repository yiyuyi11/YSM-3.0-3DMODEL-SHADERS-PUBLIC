package com.elfmcys.ysm.client.compat.conquest;

import com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate;
import com.elfmcys.ysm.client.entity.CustomPlayerEntity;
import com.elfmcys.ysm.client.entity.IPreviewEntity;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.controller.HybridAnimationController;
import com.elfmcys.ysm.geckolib3.core.controller.IAnimationController;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import java.util.function.BiFunction;

/**
 * The controller ({@value #CONTROLLER}, after every other pose controller) that plays conquest's downed and revive
 * poses with the model's clips made by the importer (MotionRulesConquest): falling down when downed, lying while downed
 * (the clip eases being revived, calling for help and the bleed-out from the ysm.conquest_* inputs), getting up when
 * revived; kneeling down, pressing and standing up for the reviver (getting and standing up end early once the player
 * walks off). A player already downed or reviving when first seen lies or presses at once; one that dies while lying
 * stays lying. Players whose model lacks the clips, previews, and everyone with the ConquestPoses toggle off play
 * nothing here and stay conquest's ({@link ConquestCompat}).
 */
public final class ConquestPosePlayback {
    public static final String CONTROLLER = "ysm_conquest";
    /** Seconds the controller blends into a clip from the pose before it. */
    private static final float TRANSITION = 0.2f;
    /** A horizontal move in a tick (squared blocks) that ends getting or standing up: walking off. */
    private static final double WALKING = 0.05 * 0.05;

    private ConquestPosePlayback() {}

    private enum Phase {
        NONE(null), FALL("stage:downed_in"), DOWN("stage:downed"), GET_UP("stage:downed_out"),
        KNEEL("stage:reviving_in"), PRESS("stage:reviving"), RISE("stage:reviving_out");

        final String clip;

        Phase(String clip) {
            this.clip = clip;
        }
    }

    public static BiFunction<String, CustomPlayerEntity, IAnimationController<CustomPlayerEntity>> factory() {
        return (name, entity) -> new HybridAnimationController<>(entity, name, TRANSITION, new Poses());
    }

    /** One player's pose state (its controller's predicate). */
    private static final class Poses implements IAnimationPredicate<CustomPlayerEntity> {
        private Phase phase = Phase.NONE;
        /** Evaluations in the phase: its clip's finish counts from the second (the first frame set it). */
        private int frames;
        /** The controller's model generation the clip check below was made for. */
        private int model = Integer.MIN_VALUE;
        private boolean clips;
        private int lastTick = -1000;

        @Override
        public PlayState test(AnimationEvent<CustomPlayerEntity> event) {
            var entity = event.getAnimatableEntity();
            var controller = event.getCodedController();
            if (model != controller.locoModel()) {
                model = controller.locoModel();
                clips = true;
                for (var phase : Phase.values()) {
                    clips &= phase.clip == null || entity.getAnimation(phase.clip) != null;
                }
            }
            var player = entity.getEntity();
            if (entity instanceof IPreviewEntity) {
                return PlayState.STOP;
            }
            ConquestCompat.observe(player.getUUID(), clips);
            var now = event.getEntityTickCount();
            var watched = now - lastTick <= 2;
            lastTick = now;
            var dx = player.getX() - player.xo;
            var dz = player.getZ() - player.zo;
            var next = clips && ClientConfig.ENABLE_CONQUEST_POSES.get()
                ? next(ConquestCompat.pose(player.getUUID()), player.isDeadOrDying(), watched,
                    frames > 1 && controller.isAnimFinished(), dx * dx + dz * dz > WALKING)
                : Phase.NONE;
            if (next != phase) {
                phase = next;
                frames = 0;
            }
            frames++;
            if (phase == Phase.NONE) {
                return PlayState.STOP;
            }
            controller.setAnimation(phase.clip);
            return PlayState.CONTINUE;
        }

        /**
         * watched: evaluated the tick before, so a change is seen happen; finished: the phase's clip has played;
         * walking: moving off, which ends getting or standing up early.
         */
        private Phase next(ConquestCompat.Pose pose, boolean dead, boolean watched, boolean finished,
            boolean walking) {
            var downed = pose != null && pose.has(ConquestCompat.DOWNED);
            var reviving = !downed && pose != null && pose.has(ConquestCompat.REVIVING);
            if (downed || dead && (phase == Phase.FALL || phase == Phase.DOWN)) {
                return switch (phase) {
                    case FALL -> finished ? Phase.DOWN : Phase.FALL;
                    case DOWN -> Phase.DOWN;
                    default -> watched ? Phase.FALL : Phase.DOWN;
                };
            }
            if (dead) {
                return Phase.NONE;
            }
            if (reviving) {
                return switch (phase) {
                    case KNEEL -> finished ? Phase.PRESS : Phase.KNEEL;
                    case PRESS -> Phase.PRESS;
                    default -> watched ? Phase.KNEEL : Phase.PRESS;
                };
            }
            return switch (phase) {
                case FALL, DOWN -> Phase.GET_UP;
                case KNEEL, PRESS -> Phase.RISE;
                case GET_UP, RISE -> finished || walking ? Phase.NONE : phase;
                default -> Phase.NONE;
            };
        }
    }
}
