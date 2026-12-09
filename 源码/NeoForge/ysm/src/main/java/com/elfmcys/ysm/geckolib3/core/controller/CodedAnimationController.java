package com.elfmcys.ysm.geckolib3.core.controller;

import com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate;
import com.elfmcys.ysm.geckolib3.core.AnimationState;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.geckolib3.core.builder.LoopType;
import com.elfmcys.ysm.geckolib3.core.controller.transition.IBlendTransition;
import com.elfmcys.ysm.geckolib3.core.controller.transition.LinearBlendTransition;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.keyframe.AnimationVec3;
import com.elfmcys.ysm.geckolib3.core.keyframe.BoneAnimationQueue;
import com.elfmcys.ysm.geckolib3.core.keyframe.point.BeginningTransitionPoint;
import com.elfmcys.ysm.geckolib3.core.keyframe.RelativeRotation;
import com.elfmcys.ysm.geckolib3.core.keyframe.point.EndingTransitionPoint;
import com.elfmcys.ysm.expression.host.ControllerExecutionState;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.EventProgram;
import com.elfmcys.ysm.expression.aot.FloatExpression;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneTopLevelSnapshot;
import com.elfmcys.ysm.geckolib3.core.util.MathUtil;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import it.unimi.dsi.fastutil.objects.Object2ReferenceMap;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

import java.util.List;
import java.util.function.Consumer;

public class CodedAnimationController<T extends AnimatableEntity<?>> implements IAnimationController<T> {
    /** {@link BoneLayers}: the bone takes this controller's keys in place of the pose before it (the default). */
    public static final byte LAYER_REPLACE = 0;
    /** {@link BoneLayers}: the bone keeps the pose the controllers before this one left. */
    public static final byte LAYER_KEEP = 1;
    /**
     * {@link BoneLayers}: the clip's rotation change since its first key, shaped by the layers' scale, cap and level,
     * turns the pose before this one (in the parent's frame; {@link RelativeRotation}); its beginning transition
     * blends to that pose, its ending back to it; position and scale stay the pose's.
     */
    public static final byte LAYER_RELATIVE = 2;

    /**
     * How this controller's keyed bones go over the pose the controllers before it left ({@link #setBoneLayers}).
     *
     * @param layer per bone model index ({@code AnimatedGeoBone#getBoneIndex}): {@link #LAYER_REPLACE}, {@link
     *        #LAYER_KEEP} or {@link #LAYER_RELATIVE}
     * @param level per bone model index, for relative bones: null, or the bone's bind direction to its child joint,
     *        which the turn never lifts above the level of the parent's frame nor swings behind its frontal plane
     *        (nor beyond the pose's own height or depth)
     * @param scale the share of the clip's turn a relative bone takes
     * @param cap the largest turn (radians) of a relative bone
     */
    public record BoneLayers(byte[] layer, Vector3f[] level, float scale, float cap) {}

    private final ControllerAnimationCache animationCache;
    private final String name;
    private final IAnimationPredicate<T> animationPredicate;
    private final AnimationPlayer animationPlayer;
    private final boolean blendRotation;
    private final ControllerExecutionState ctx;
    private final float defaultTransitionTicks;
    @Nullable
    private FloatExpression.Program molangPredicate;
    private boolean pause;
    /** Walk and run starts and stops ({@link #setLocoAnimation}); null until the predicate first asks for one. */
    @Nullable
    private LocoPlayback loco;
    /** Changes whenever the model or its animation source changes, so the loco driver reads the clips again. */
    private int locoModel;
    /** While set (by a predicate, around its own requests): takes requested clips over onto a loco timeline. */
    @Nullable
    private LocoFollower locoFollower;
    /** How this controller's keys go over the pose before it; null: all replace. */
    @Nullable
    private BoneLayers boneLayers;
    /** The model's bones, as of the last {@link #updateModel}. */
    private List<BoneTopLevelSnapshot> modelBones = List.of();
    /** The view a {@link #LAYER_REPLACE} bone is visited by: one, pointed at each queue in turn (kept hot in cache). */
    private final SingleBoneAnimationQueue single = new SingleBoneAnimationQueue();
    /** This frame's walking pace ({@link #setWalkPace}); 1 unless the predicate set it. */
    private float walkPace = 1f;
    /** The clip the predicate last asked the player for, for the walking pace. */
    @Nullable
    private String requested;

    /** Plays a requested clip on another controller's loco timeline (the gun sprint's arms on the legs' loop). */
    public interface LocoFollower {
        /** Whether it took the request over (with {@link #setLocoAnimation} on controller). */
        boolean follow(CodedAnimationController<?> controller, String animationName, @Nullable LoopType loopType);
    }

    /**
     * 实例化硬编码动画控制器，每个控制器同一时间只能播放一个动画 <br>
     * 你可以为一个实体附加多个动画控制器 <br>
     * 比如一个控制器控制实体大小，另一个控制移动，攻击等等
     *
     * @param animatableEntity 实体
     * @param name 动画控制器名称
     * @param transitionLengthTicks 动画过渡时间（tick）
     */
    public CodedAnimationController(T animatableEntity, String name, float transitionLengthTicks,
        IAnimationPredicate<T> animationPredicate) {
        this(animatableEntity, name, transitionLengthTicks, animationPredicate, false);
    }

    @Deprecated
    public CodedAnimationController(T animatableEntity, String name, float transitionLengthTicks,
        IAnimationPredicate<T> animationPredicate, boolean blendRotation) {
        this.name = name;
        this.animationPredicate = animationPredicate;
        this.animationCache = new ControllerAnimationCache(animatableEntity);
        this.animationPlayer = new AnimationPlayer(animatableEntity, transitionLengthTicks, true, animationCache);
        this.defaultTransitionTicks = transitionLengthTicks;
        this.blendRotation = blendRotation;
        this.ctx = new ControllerExecutionState(false, this);
    }

    @Override
    public void process(AnimationEvent<T> event, EntityExpressionRuntime.Evaluation evaluation, boolean allowEmitting) {
        evaluation.setControllerContext(ctx);
        evaluation.setAnimationContext(this.animationPlayer.getAnimationContext());
        try {
            if (this.loco != null) {
                this.loco.clearRequest();
            }
            this.walkPace = 1f;
            event.setCodedAnimationController(this);
            PlayState playState = evalMolangPredicate(evaluation);
            if (playState == null) {
                playState = this.animationPredicate.test(event);
            }
            event.setCodedAnimationController(null);

            // Loco plays only while the predicate asks for it every frame; anything else hands back to the player.
            if (this.loco != null && this.loco.playing()) {
                if (playState == PlayState.CONTINUE && this.loco.requested()) {
                    processLoco(event, evaluation);
                    return;
                }
                this.loco.stop();
            }

            // A walking clip runs at the walking pace; every other clip, a stop and a pause at their own.
            this.animationPlayer.setRate(playState == PlayState.CONTINUE && walking(this.requested) ? this.walkPace : 1f);
            if (playState == PlayState.CONTINUE) {
                this.animationPlayer.process(event.renderTicks, evaluation, allowEmitting);
                this.pause = false;
            } else if (playState == PlayState.STOP) {
                var state = this.animationPlayer.getState();
                if (state == AnimationState.BEGINNING_TRANSITION || state == AnimationState.RUNNING) {
                    this.animationPlayer.stop(event.renderTicks);
                    this.animationPlayer.indicateReload();
                }
                if (state == AnimationState.ENDING_TRANSITION) {
                    this.animationPlayer.process(event.renderTicks, evaluation, allowEmitting);
                }
                this.pause = false;
            } else if (playState == PlayState.PAUSE) {
                this.animationPlayer.process(event.renderTicks, evaluation, false);
                this.animationPlayer.resetBoneAnimationQueues();
                this.pause = true;
            }

            // 最后给 MoLang 上下文设置当前动画状态
            event.getAnimatableEntity().setCodedAnimationStates(this.name, this.animationPlayer.getState());
        } finally {
            event.setCodedAnimationController(null);
            evaluation.endAnimationContext();
        }
    }

    /** A loco frame: the AnimationPlayer's last pose seeds the first blend, then the player rests until loco ends. */
    private void processLoco(AnimationEvent<T> event, EntityExpressionRuntime.Evaluation evaluation) {
        if (this.loco.fromPlayer()) {
            if (!this.pause) {
                for (var queue : this.animationPlayer.getActiveBoneAnimQueues()) {
                    this.loco.capture(this.single.of(queue), evaluation);
                }
            }
            this.animationPlayer.reset();
        }
        this.loco.process(event.renderTicks, evaluation);
        this.pause = false;
        event.getAnimatableEntity().setCodedAnimationStates(this.name, AnimationState.RUNNING);
    }

    @Nullable
    private PlayState evalMolangPredicate(EntityExpressionRuntime.Evaluation evaluation) {
        if (this.molangPredicate == null) {
            return null;
        }

        this.ctx.setAnyAnimationFinished(this.animationPlayer.currentAnimFinished());
        this.ctx.setAllAnimationsFinished(this.animationPlayer.currentAnimFinished());

        return evaluation.codedController(this.molangPredicate);
    }

    @Override
    public void updateModel(List<BoneTopLevelSnapshot> modelBones,
        Object2ReferenceMap<String, List<EventProgram>> eventHandlers, java.util.function.Function<String,
            com.elfmcys.ysm.geckolib3.core.builder.controller.AnimationControllerData> definitions) {
        if (this.loco != null) {
            this.loco.clear();
        }
        this.locoModel++;
        this.animationPlayer.updateModel(modelBones);
        this.modelBones = modelBones;
        this.boneLayers = null;
        this.animationCache.clear();
        this.animationPlayer.setBeginningTransition(new LinearBlendTransition(defaultTransitionTicks));
        prepareResourceBinding(eventHandlers, definitions).run();
    }

    @Override
    public Runnable prepareResourceBinding(Object2ReferenceMap<String, List<EventProgram>> eventHandlers,
        java.util.function.Function<String,
            com.elfmcys.ysm.geckolib3.core.builder.controller.AnimationControllerData> definitions) {
        FloatExpression.Program predicate = null;
        var predictEventName = this.name.replace(".", "_ctrl_");
        var handlers = eventHandlers.get(predictEventName);
        if (handlers != null && !handlers.isEmpty()) {
            var first = handlers.get(0);
            if (first instanceof FloatExpression.Program program) {
                predicate = program;
            }
        }
        var prepared = predicate;
        return () -> this.molangPredicate = prepared;
    }

    @Override
    public String getName() {
        return this.name;
    }

    @Override
    @SuppressWarnings("DataFlowIssue")
    public String getStateName() {
        // 硬编码控制器没有状态，返回自己名称+正在播放的动画
        if (this.loco != null && this.loco.playing()) {
            return "Coded -> " + this.loco.clipName();
        }
        if (animationPlayer.getState() == AnimationState.IDLE) {
            return "Coded";
        } else {
            return "Coded -> " + animationPlayer.getCurrentAnim().name;
        }
    }

    public void setAnimation(String animationName) {
        if (this.locoFollower != null && this.locoFollower.follow(this, animationName, null)) {
            return;
        }
        stopLoco();
        this.requested = animationName;
        this.animationPlayer.setAnimation(animationName, null);
    }

    public void setAnimation(String animationName, @Nullable LoopType loopType) {
        if (this.locoFollower != null && this.locoFollower.follow(this, animationName, loopType)) {
            return;
        }
        stopLoco();
        this.requested = animationName;
        this.animationPlayer.setAnimation(animationName, loopType);
    }

    /**
     * This frame's walking pace (the main predicate's, from the body's ground speed): a walking clip, walk or walk_back
     * or one of theirs under a prefix (tac:walk, slashblade:walk), runs at this many clip ticks per tick. A walk clip
     * lasts one cycle at Minecraft's walking speed (the generated walks are built so, and a model's own walk has always
     * played at its rate while walking), so the pace is the ground speed over that speed. Reset to 1 every frame.
     */
    public void setWalkPace(float pace) {
        this.walkPace = pace;
    }

    private static boolean walking(@Nullable String clip) {
        return clip != null && (clip.equals("walk") || clip.equals("walk_back") || clip.endsWith(":walk")
            || clip.endsWith(":walk_back"));
    }

    /** Sets or clears the follower of this controller's next requests (see {@link LocoFollower}). */
    public void setLocoFollower(@Nullable LocoFollower follower) {
        this.locoFollower = follower;
    }

    /**
     * Sets how this controller's keyed bones go over the pose the controllers before it left ({@link BoneLayers});
     * null (the default) replaces all. Kept until set again or the model changes.
     */
    public void setBoneLayers(@Nullable BoneLayers layers) {
        this.boneLayers = layers;
    }

    @Nullable
    public BoneLayers boneLayers() {
        return this.boneLayers;
    }

    /** The model's bones (as of the last model update; {@link #locoModel} changes with them). */
    public List<BoneTopLevelSnapshot> modelBones() {
        return this.modelBones;
    }

    private void stopLoco() {
        if (this.loco != null && this.loco.playing()) {
            this.loco.stop();
        }
    }

    /**
     * Plays a loco clip on its own timeline ({@link LocoPlayback}) in place of the AnimationPlayer: clip time = start +
     * (render ticks - origin) x rate, looping or held at the ends. The predicate calls this every frame of the segment
     * with the same serial; a new serial starts the next segment, the previous pose decaying into it over blend ticks
     * (0: it continues the previous clip exactly). A plain setAnimation, a predicate stop or pause, or a frame without
     * this call ends loco and the AnimationPlayer starts from the current pose. handOffLoop / buckets: for a start,
     * the loop whose grid bucket its last frame matches ({@link #locoHandOff}); layer: a loop cross-faded over the clip
     * on its phase by its blend_weight, or null. Returns false when the model lacks the clip.
     */
    public boolean setLocoAnimation(String clip, float origin, float start, float rate, boolean loop, float blend,
        int serial, @Nullable String handOffLoop, int buckets, @Nullable String layer) {
        if (this.loco == null) {
            this.loco = new LocoPlayback(this.animationPlayer, this.animationCache);
        }
        return this.loco.request(clip, origin, start, rate, loop, blend, serial, handOffLoop, buckets, layer);
    }

    /** The playing loco layer's cross-fade share, 0 without one. */
    public float locoLayerShare() {
        return this.loco == null || !this.loco.playing() ? 0f : this.loco.share();
    }

    /** The model's own animation of that name (defaults carry no loco clips), or null. */
    @Nullable
    public Animation resolveLoco(String name) {
        var resolution = this.animationCache.resolve(name);
        return resolution.fallback() ? null : resolution.animation();
    }

    public int locoModel() {
        return this.locoModel;
    }

    /** The loop bucket a start clip's last frame matches, once the start has played; else -1. */
    public int locoHandOff(String start) {
        return this.loco == null ? -1 : this.loco.handOff(start);
    }

    public void setBeginningTransitionLength(float sec) {
        if (this.animationPlayer.getBeginningTransitionLength() != sec) {
            this.animationPlayer.setBeginningTransition(new LinearBlendTransition(sec));
        }
    }

    public void setBeginningTransition(IBlendTransition blendTransition) {
        this.animationPlayer.setBeginningTransition(blendTransition);
    }

    @Override
    public void visitBoneAnimationQueues(Consumer<IBoneAnimationQueue> visitor) {
        if (this.loco != null && this.loco.playing()) {
            this.loco.visit(visitor);
            return;
        }
        if (!this.pause) {
            var layers = this.boneLayers;
            for (var queue : this.animationPlayer.getActiveBoneAnimQueues()) {
                var index = queue.topLevelSnapshot.bone.getBoneIndex();
                var layer = layers == null || index >= layers.layer().length ? LAYER_REPLACE : layers.layer()[index];
                if (layer == LAYER_RELATIVE) {
                    visitor.accept(new RelativeBoneAnimationQueue(queue, layers, index));
                } else if (layer != LAYER_KEEP) {
                    visitor.accept(this.single.of(queue));
                }
            }
        }
    }

    public void reset() {
        stopLoco();
        this.requested = null;
        this.animationPlayer.reset();
    }

    public void clear() {
        if (this.loco != null) {
            this.loco.clear();
        }
        this.locoModel++;
        this.animationCache.clear();
        this.animationPlayer.clear();
        this.requested = null;
        this.molangPredicate = null;
        this.modelBones = List.of();
        this.boneLayers = null;
    }

    @Override
    public void invalidateAnimationSource() {
        this.locoModel++;
        animationCache.clear();
        animationPlayer.invalidateAnimationSource();
    }

    public void indicateReload() {
        this.animationPlayer.indicateReload();
    }

    public void stop(float renderTicks) {
        this.animationPlayer.stop(renderTicks);
    }

    public boolean isAnimFinished() {
        return this.animationPlayer.currentAnimFinished();
    }

    public void stopPlayingSounds() {
        this.animationPlayer.stopPlayingSounds();
    }

    @Override
    @Deprecated
    public boolean blendRotation() {
        // TODO: 仅临时缓解，未完全修复过渡动画混合问题。
        return blendRotation && animationPlayer.getState() == AnimationState.RUNNING;
    }

    /** A {@link #LAYER_RELATIVE} bone: its rotation as a turn of the pose before this controller, no position or scale. */
    private record RelativeBoneAnimationQueue(BoneAnimationQueue queue, BoneLayers layers, int index)
        implements IBoneAnimationQueue {
        @Override
        public BoneTopLevelSnapshot getSnapshot() {
            return queue.topLevelSnapshot;
        }

        @Override
        public boolean pollRotationPoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target,
            Vector3f sample) {
            var point = this.queue.rotation;
            if (point == null || this.queue.rotationKeyFrames == null) {
                return false;
            }
            if (point instanceof BeginningTransitionPoint beginningPoint) {
                // From the pose the clip started from to the pose before this controller (the clip's turn is none yet).
                target.set(beginningPoint.getTransitionOffset());
                target.endingTransitionPercentProgress = beginningPoint.getTransitionPercentProgress();
                return true;
            }
            var weight = queue.getBlendWeight();
            // The clip's first key value: a TransitionKeyFrame (clip starting after 0) or the first Linear/CatmullRom key.
            var first = this.queue.rotationKeyFrames.search(0).getLerpPoint(evaluation, 0, new Vector3f()).mul(weight);
            var current = point.getLerpPoint(evaluation, new Vector3f()).mul(weight);
            var turn = new RelativeRotation(first, current, queue.topLevelSnapshot.bone.getInitialRotation(),
                layers.scale(), layers.cap(), index < layers.level().length ? layers.level()[index] : null);
            turn.setEndingTransitionPercentProgressIfLess(
                point instanceof EndingTransitionPoint endingPoint ? endingPoint.getPercentCompleted() : 0);
            target.set(turn);
            target.endingTransitionPercentProgress = turn.endingTransitionPercentProgress;
            target.relative = turn;
            return true;
        }

        @Override
        public boolean pollPositionPoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target,
            Vector3f sample) {
            return false;
        }

        @Override
        public boolean pollScalePoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target,
            Vector3f sample) {
            return false;
        }
    }

    /**
     * A {@link #LAYER_REPLACE} bone's view of the player's queue. The controller has one, pointed at each queue as it is
     * visited, so visiting allocates nothing; polls write into the caller's buffers.
     */
    private static final class SingleBoneAnimationQueue implements IBoneAnimationQueue {
        private BoneAnimationQueue queue;

        SingleBoneAnimationQueue of(BoneAnimationQueue queue) {
            this.queue = queue;
            return this;
        }

        @Override
        public BoneTopLevelSnapshot getSnapshot() {
            return queue.topLevelSnapshot;
        }

        @Override
        public boolean pollRotationPoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target,
            Vector3f sample) {
            var point = this.queue.rotation;

            if (point == null) {
                return false;
            }

            target.endingTransitionPercentProgress = 1f;
            if (point instanceof BeginningTransitionPoint beginningPoint) {
                beginningPoint.getTransitionDst(evaluation, target).mul(queue.getBlendWeight());
                MathUtil.lerpRotationValues(beginningPoint.getTransitionPercentProgress(),
                    beginningPoint.getTransitionOffset(), target, queue.topLevelSnapshot.bone.getInitialRotation(),
                    target);
                target.setEndingTransitionPercentProgressIfLess(0);
            } else {
                point.getLerpPoint(evaluation, target);
                float progress =
                    point instanceof EndingTransitionPoint endingPoint ? endingPoint.getPercentCompleted() : 0;
                target.setEndingTransitionPercentProgressIfLess(progress);
                var weight = queue.getBlendWeight();
                if (weight != 1) {
                    target.mul(weight);
                }
            }

            return true;
        }

        @Override
        public boolean pollPositionPoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target,
            Vector3f sample) {
            var point = this.queue.position;

            if (point == null) {
                return false;
            }

            point.getLerpPoint(evaluation, target);
            target.endingTransitionPercentProgress = 1f;
            var weight = queue.getBlendWeight();
            if (point instanceof EndingTransitionPoint endingPoint) {
                target.setEndingTransitionPercentProgressIfLess(endingPoint.getPercentCompleted());
            } else {
                if (point instanceof BeginningTransitionPoint beginningPoint) {
                    weight = MathUtil.lerpValues(beginningPoint.getTransitionPercentProgress(), 1, weight);
                }
                target.setEndingTransitionPercentProgressIfLess(0);
            }

            if (weight != 1) {
                target.mul(weight);
            }
            return true;
        }

        @Override
        public boolean pollScalePoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target,
            Vector3f sample) {
            var point = this.queue.scale;

            if (point == null) {
                return false;
            }

            point.getLerpPoint(evaluation, target);
            target.endingTransitionPercentProgress = 1f;
            var weight = queue.getBlendWeight();
            if (point instanceof EndingTransitionPoint endingPoint) {
                target.setEndingTransitionPercentProgressIfLess(endingPoint.getPercentCompleted());
            } else {
                if (point instanceof BeginningTransitionPoint beginningPoint) {
                    weight = MathUtil.lerpValues(beginningPoint.getTransitionPercentProgress(), 1, weight);
                }
                target.setEndingTransitionPercentProgressIfLess(0);
            }

            if (weight != 1) {
                MathUtil.computeWeightedScale(target, weight, target);
            }
            return true;
        }
    }
}
