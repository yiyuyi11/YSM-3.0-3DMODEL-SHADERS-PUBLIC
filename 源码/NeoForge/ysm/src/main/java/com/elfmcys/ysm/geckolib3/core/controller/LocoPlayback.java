package com.elfmcys.ysm.geckolib3.core.controller;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.geckolib3.core.keyframe.AnimationVec3;
import com.elfmcys.ysm.geckolib3.core.keyframe.BoneAnimation;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrame;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneTopLevelSnapshot;
import com.elfmcys.ysm.geckolib3.core.util.MathUtil;
import com.elfmcys.ysm.geckolib3.util.SegmentCursor;
import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

/**
 * The main controller's walk and run starts and stops ({@link CodedAnimationController#setLocoAnimation}): one clip on
 * its own timeline (clip time = start + (render time - origin) x rate, wrapped for loops, held at the ends otherwise),
 * written over the bones like YSM's own playback. A segment that does not continue the previous pose exactly starts
 * from that pose: the difference (previous output minus the new clip, per channel, rotations on the nearest turn) is
 * added to the clip and decays to nothing over the segment's blend time with a smootherstep, so poses and their
 * motion carry through without YSM's frozen-pose cross-fade. The previous output is this playback's own, or the
 * AnimationPlayer's last one (captured by the controller when loco takes over). A segment may carry a layer: a loop on
 * the clip's phase (clip time scaled to its length) cross-faded over it by the layer's blend_weight, smoothed over
 * {@link #SHARE_TICKS} (a walk's slow walk). A request with the segment's serial and a new timeline retimes it.
 */
final class LocoPlayback {
    private static final float TURN = (float)(2 * Math.PI);
    /** Position pixels weighed like radians (one pixel like 2.9 degrees) when matching poses. */
    private static final float PIXEL = 0.05f;
    /** Loco taking the bones back from the AnimationPlayer never cuts: at least this many ticks of decay. */
    private static final float TAKEOVER_TICKS = 4f;
    /** Ticks over which the layer's share follows its blend_weight. */
    private static final float SHARE_TICKS = 2f;

    private final AnimationPlayer player;
    private final ControllerAnimationCache cache;
    private final Int2ReferenceOpenHashMap<Bone> bones = new Int2ReferenceOpenHashMap<>();
    private ReferenceArrayList<Bone> active = new ReferenceArrayList<>();
    private ReferenceArrayList<Bone> previous = new ReferenceArrayList<>();
    /** Start clip -> the loop bucket its last frame matches. */
    private final Object2IntOpenHashMap<String> handOffs = new Object2IntOpenHashMap<>();

    /** Loco owns the controller's output. */
    private boolean playing;
    /** Asked for by the predicate this frame. */
    private boolean requested;
    /** The AnimationPlayer showed the last pose: the controller captures it before the first loco frame. */
    private boolean fromPlayer;

    private int requestSerial;
    private boolean pending;
    private Animation next;
    private String nextName;
    private float nextOrigin;
    private float nextStart;
    private float nextRate;
    private boolean nextLoop;
    private float nextBlend;
    @Nullable
    private Animation nextLayer;
    @Nullable
    private String handOffLoop;
    private int buckets;

    private Animation clip;
    private String clipName;
    private float origin;
    private float start;
    private float rate;
    private boolean loop;
    private float blendStart;
    private float blendLength;
    @Nullable
    private Animation layer;
    /** The layer's cross-fade share (smoothed) and the render time it was last set at. */
    private float share;
    private float shareTime;
    /** A bone's layer sample (Bone#value), reused by every bone and frame. */
    private final Vector3f layerSample = new Vector3f();
    /** The poll output and sample buffers of {@link #capture}, reused by every bone. */
    private final AnimationVec3 captureValue = new AnimationVec3();
    private final Vector3f captureSample = new Vector3f();

    LocoPlayback(AnimationPlayer player, ControllerAnimationCache cache) {
        this.player = player;
        this.cache = cache;
        handOffs.defaultReturnValue(-1);
    }

    /**
     * Asks for a segment (the same serial every frame it lasts; a new origin, start or rate retimes it); false when the
     * model lacks the clip.
     */
    boolean request(String name, float origin, float start, float rate, boolean loop, float blend, int serial,
        @Nullable String handOffLoop, int buckets, @Nullable String layer) {
        if (!playing || serial != requestSerial) {
            var animation = cache.resolve(name).animation();
            if (animation == null) {
                return false;
            }
            next = animation;
            nextName = name;
            nextOrigin = origin;
            nextStart = start;
            nextRate = rate;
            nextLoop = loop;
            nextBlend = playing ? blend : Math.max(blend, TAKEOVER_TICKS);
            nextLayer = layer == null ? null : cache.resolve(layer).animation();
            this.handOffLoop = handOffLoop;
            this.buckets = buckets;
            requestSerial = serial;
            pending = true;
            if (!playing) {
                playing = true;
                fromPlayer = true;
            }
        } else if (pending) {
            nextOrigin = origin;
            nextStart = start;
            nextRate = rate;
        } else {
            this.origin = origin;
            this.start = start;
            this.rate = rate;
        }
        requested = true;
        return true;
    }

    /** The layer's cross-fade share, 0 without a layer. */
    float share() {
        return layer == null ? 0f : share;
    }

    boolean playing() {
        return playing;
    }

    boolean requested() {
        return requested;
    }

    void clearRequest() {
        requested = false;
    }

    boolean fromPlayer() {
        return fromPlayer;
    }

    String clipName() {
        return pending ? nextName : clipName;
    }

    int handOff(String start) {
        return handOffs.getInt(start);
    }

    /**
     * The AnimationPlayer's last output of a bone (polled from source before the player resets): the first blend starts
     * there.
     */
    void capture(IBoneAnimationQueue source, EntityExpressionRuntime.Evaluation evaluation) {
        var snapshot = source.getSnapshot();
        var bone = bone(snapshot.bone.getPooledName());
        if (bone == null) {
            return;
        }
        if (!bone.listed) {
            bone.listed = true;
            active.add(bone);
        }
        var value = captureValue;
        value.relative = null;
        if (source.pollRotationPoint(evaluation, value, captureSample)) {
            // An ending transition fades the clip's value towards the bone's rest.
            var progress = value.endingTransitionPercentProgress;
            if (progress > 0) {
                MathUtil.lerpRotationValues(progress, value, MathUtil.ZERO, snapshot.bone.getInitialRotation(),
                    bone.rotation);
            } else {
                bone.rotation.set(value);
            }
            bone.hasRotation = true;
        }
        if (source.pollPositionPoint(evaluation, value, captureSample)) {
            MathUtil.lerpValues(Math.max(value.endingTransitionPercentProgress, 0), value, MathUtil.ZERO, bone.position);
            bone.hasPosition = true;
        }
        if (source.pollScalePoint(evaluation, value, captureSample)) {
            MathUtil.lerpValues(Math.max(value.endingTransitionPercentProgress, 0), value, MathUtil.ONE, bone.scale);
            bone.hasScale = true;
        }
    }

    /** Ends loco: the controller's AnimationPlayer (reset when loco began) takes the bones again. */
    void stop() {
        for (var bone : active) {
            bone.clear();
        }
        active.clear();
        playing = false;
        requested = false;
        pending = false;
        fromPlayer = false;
        clip = null;
        clipName = null;
        layer = null;
        blendLength = 0;
    }

    /** A new model: forget its bones and matches. */
    void clear() {
        stop();
        bones.clear();
        handOffs.clear();
    }

    void process(float now, EntityExpressionRuntime.Evaluation evaluation) {
        fromPlayer = false;
        if (pending) {
            begin(now, evaluation);
        }
        var time = clipTime(now);
        var decay = decay(now);
        var weight = clip.blendWeight != null ? Math.max(evaluation.evaluate(clip.blendWeight), 0f) : 1f;
        var layerTime = 0f;
        if (layer != null) {
            var target = shareOf(layer, evaluation);
            share += (target - share) * (1f - (float)Math.exp(-Math.max(now - shareTime, 0f) / SHARE_TICKS));
            shareTime = now;
            layerTime = layerTime(time);
        }
        var dropped = false;
        for (var bone : active) {
            bone.update(time, layerTime, layer == null ? 0f : share, decay, weight, evaluation, layerSample);
            dropped |= !bone.inClip && !bone.decaying();
        }
        if (dropped) {
            // Bones only the previous clip moved, their offsets gone.
            active.removeIf(bone -> {
                if (bone.inClip || bone.decaying()) {
                    return false;
                }
                bone.clear();
                return true;
            });
        }
    }

    void visit(Consumer<IBoneAnimationQueue> visitor) {
        for (var bone : active) {
            visitor.accept(bone);
        }
    }

    private void begin(float now, EntityExpressionRuntime.Evaluation evaluation) {
        pending = false;
        var swap = previous;
        previous = active;
        active = swap;
        active.clear();
        for (var bone : previous) {
            bone.leave();
        }
        clip = next;
        clipName = nextName;
        origin = nextOrigin;
        start = nextStart;
        rate = nextRate;
        loop = nextLoop;
        if (nextLayer == null) {
            layer = null;
        } else {
            // A new layer starts at its current share; a layer going on keeps its smoothed one.
            if (layer != nextLayer) {
                share = shareOf(nextLayer, evaluation);
            }
            layer = nextLayer;
            shareTime = now;
        }
        for (var animation : clip.boneAnimations) {
            var bone = bone(animation.bonePooledName);
            if (bone != null && !bone.inClip) {
                bone.enter(animation, evaluation);
                bone.listed = true;
                active.add(bone);
            }
        }
        for (var animation : layer == null ? List.<BoneAnimation>of() : layer.boneAnimations) {
            var bone = bone(animation.bonePooledName);
            if (bone != null) {
                if (!bone.inClip) {
                    bone.inClip = true;
                    bone.listed = true;
                    active.add(bone);
                }
                bone.enterLayer(animation, evaluation);
            }
        }
        var blend = nextBlend > 0;
        for (var bone : previous) {
            if (!bone.inClip) {
                if (blend || bone.decaying()) {
                    active.add(bone);
                } else {
                    bone.clear();
                }
            }
        }
        previous.clear();
        if (blend) {
            var time = clipTime(now);
            var weight = clip.blendWeight != null ? Math.max(evaluation.evaluate(clip.blendWeight), 0f) : 1f;
            var layerTime = layer == null ? 0f : layerTime(time);
            for (var bone : active) {
                bone.offset(time, layerTime, layer == null ? 0f : share, weight, evaluation, layerSample);
            }
            blendStart = now;
            blendLength = nextBlend;
        }
        if (handOffLoop != null && !handOffs.containsKey(clipName)) {
            handOffs.put(clipName, match(clip, handOffLoop, buckets, evaluation));
        }
    }

    private float clipTime(float now) {
        var length = clip.animationLength;
        var time = start + (now - origin) * rate;
        if (loop) {
            if (length <= 0) {
                return 0;
            }
            time %= length;
            return time < 0 ? time + length : time;
        }
        return Math.max(0, Math.min(time, length));
    }

    /** The layer's time on the clip's phase. */
    private float layerTime(float time) {
        var length = clip.animationLength;
        return length <= 0 ? 0 : time / length * layer.animationLength;
    }

    /** A layer's share by its blend_weight (all of it without one). */
    private static float shareOf(Animation layer, EntityExpressionRuntime.Evaluation evaluation) {
        return layer.blendWeight == null ? 1f : Math.max(0f, Math.min(1f, evaluation.evaluate(layer.blendWeight)));
    }

    /** The share of the offsets still applied: 1 at the blend's start, 0 from its end on. */
    private float decay(float now) {
        if (blendLength <= 0) {
            return 0;
        }
        var x = (now - blendStart) / blendLength;
        if (x >= 1) {
            blendLength = 0;
            return 0;
        }
        x = Math.max(x, 0);
        return 1 - x * x * x * (x * (x * 6 - 15) + 10);
    }

    @Nullable
    private Bone bone(int pooledName) {
        var bone = bones.get(pooledName);
        if (bone == null) {
            var queue = player.getAllBoneAnimQueues().get(pooledName);
            if (queue == null) {
                return null;
            }
            bone = new Bone(queue.topLevelSnapshot);
            bones.put(pooledName, bone);
        }
        return bone;
    }

    /** The loop bucket (of buckets) whose pose is nearest the start clip's last frame. */
    private int match(Animation startClip, String loopName, int buckets, EntityExpressionRuntime.Evaluation evaluation) {
        var loopClip = cache.resolve(loopName).animation();
        if (loopClip == null || buckets <= 0) {
            return -1;
        }
        var errors = new double[buckets];
        for (var a : startClip.boneAnimations) {
            for (var b : loopClip.boneAnimations) {
                if (a.bonePooledName == b.bonePooledName) {
                    accumulate(errors, a.rotationCursor(evaluation), b.rotationCursor(evaluation), 1f, true,
                        startClip, loopClip, evaluation);
                    accumulate(errors, a.positionCursor(evaluation), b.positionCursor(evaluation), PIXEL, false,
                        startClip, loopClip, evaluation);
                    break;
                }
            }
        }
        var best = 0;
        for (var k = 1; k < buckets; k++) {
            if (errors[k] < errors[best]) {
                best = k;
            }
        }
        return best;
    }

    private static void accumulate(double[] errors, @Nullable SegmentCursor<BoneKeyFrame> a,
        @Nullable SegmentCursor<BoneKeyFrame> b, float unit, boolean rotation, Animation startClip, Animation loopClip,
        EntityExpressionRuntime.Evaluation evaluation) {
        if (a == null || b == null) {
            return;
        }
        var last = sample(a, startClip.animationLength, evaluation, new Vector3f());
        var frames = b;
        var value = new Vector3f();
        for (var k = 0; k < errors.length; k++) {
            sample(frames, k * loopClip.animationLength / errors.length, evaluation, value);
            var dx = last.x - value.x;
            var dy = last.y - value.y;
            var dz = last.z - value.z;
            if (rotation) {
                dx = wrap(dx);
                dy = wrap(dy);
                dz = wrap(dz);
            }
            errors[k] += (dx * dx + dy * dy + dz * dz) * unit * unit;
        }
    }

    /** A channel's value at a clip time, as YSM's KeyFramePoint computes it, into dst. */
    private static Vector3f sample(SegmentCursor<BoneKeyFrame> frames, float tick,
        EntityExpressionRuntime.Evaluation evaluation, Vector3f dst) {
        var frame = frames.search(tick);
        var total = frame.getTotalTick();
        frame.getLerpPoint(evaluation, total == 0 ? 1 : (tick - frame.getStartTick()) / total, dst);
        return dst;
    }

    private static float wrap(float radians) {
        return radians - TURN * Math.round(radians / TURN);
    }

    /** One bone's channels: the clip's and the layer's keys, this frame's output and the decaying offsets. */
    private static final class Bone implements IBoneAnimationQueue {
        private static final int ROTATION = 0;
        private static final int POSITION = 1;
        private static final int SCALE = 2;
        final BoneTopLevelSnapshot snapshot;
        @Nullable
        SegmentCursor<BoneKeyFrame> rotationFrames;
        @Nullable
        SegmentCursor<BoneKeyFrame> positionFrames;
        @Nullable
        SegmentCursor<BoneKeyFrame> scaleFrames;
        @Nullable
        SegmentCursor<BoneKeyFrame> layerRotation;
        @Nullable
        SegmentCursor<BoneKeyFrame> layerPosition;
        @Nullable
        SegmentCursor<BoneKeyFrame> layerScale;
        /** Moved by the current clip or its layer. */
        boolean inClip;
        /** In the active list. */
        boolean listed;

        final AnimationVec3 rotation = new AnimationVec3();
        final AnimationVec3 position = new AnimationVec3();
        final AnimationVec3 scale = new AnimationVec3();
        boolean hasRotation;
        boolean hasPosition;
        boolean hasScale;

        final Vector3f rotationOffset = new Vector3f();
        final Vector3f positionOffset = new Vector3f();
        final Vector3f scaleOffset = new Vector3f();
        boolean rotationDecay;
        boolean positionDecay;
        boolean scaleDecay;

        Bone(BoneTopLevelSnapshot snapshot) {
            this.snapshot = snapshot;
            scale.set(1);
        }

        void enter(BoneAnimation animation, EntityExpressionRuntime.Evaluation evaluation) {
            rotationFrames = animation.rotationCursor(evaluation);
            positionFrames = animation.positionCursor(evaluation);
            scaleFrames = animation.scaleCursor(evaluation);
            inClip = true;
        }

        void enterLayer(BoneAnimation animation, EntityExpressionRuntime.Evaluation evaluation) {
            layerRotation = animation.rotationCursor(evaluation);
            layerPosition = animation.positionCursor(evaluation);
            layerScale = animation.scaleCursor(evaluation);
        }

        void leave() {
            rotationFrames = null;
            positionFrames = null;
            scaleFrames = null;
            layerRotation = null;
            layerPosition = null;
            layerScale = null;
            inClip = false;
        }

        void clear() {
            leave();
            listed = false;
            hasRotation = false;
            hasPosition = false;
            hasScale = false;
            rotationDecay = false;
            positionDecay = false;
            scaleDecay = false;
        }

        boolean decaying() {
            return rotationDecay || positionDecay || scaleDecay;
        }

        /**
         * The clip's value of a channel at time (times weight; scale toward 1), pulled toward the layer's at layerTime
         * by share (rotations on the nearest turn); the clip is not sampled once the layer has all of it. layerSample:
         * scratch for the layer's value.
         */
        private static void value(@Nullable SegmentCursor<BoneKeyFrame> frames,
            @Nullable SegmentCursor<BoneKeyFrame> layer, float time, float layerTime, float share, float weight,
            int kind, EntityExpressionRuntime.Evaluation evaluation, Vector3f out, Vector3f layerSample) {
            var mixed = layer != null && share > 0f;
            if (frames == null || mixed && share >= 1f) {
                out.set(kind == SCALE ? 1f : 0f);
            } else if (kind == SCALE) {
                MathUtil.computeWeightedScale(sample(frames, time, evaluation, out), weight, out);
            } else {
                sample(frames, time, evaluation, out).mul(weight);
            }
            if (mixed) {
                var target = sample(layer, layerTime, evaluation, layerSample);
                var dx = target.x - out.x;
                var dy = target.y - out.y;
                var dz = target.z - out.z;
                if (kind == ROTATION) {
                    dx = wrap(dx);
                    dy = wrap(dy);
                    dz = wrap(dz);
                }
                out.add(dx * share, dy * share, dz * share);
            }
        }

        /** Offsets from the pose this bone last showed (its own output, else its committed pose) to the clip at time. */
        void offset(float time, float layerTime, float share, float weight,
            EntityExpressionRuntime.Evaluation evaluation, Vector3f layerSample) {
            value(rotationFrames, layerRotation, time, layerTime, share, weight, ROTATION, evaluation, rotationOffset,
                layerSample);
            rotationOffset.sub(hasRotation ? rotation : snapshot.rotation).negate();
            rotationOffset.set(wrap(rotationOffset.x), wrap(rotationOffset.y), wrap(rotationOffset.z));
            rotationDecay = rotationOffset.lengthSquared() > 0;

            value(positionFrames, layerPosition, time, layerTime, share, weight, POSITION, evaluation, positionOffset,
                layerSample);
            positionOffset.sub(hasPosition ? position : snapshot.position).negate();
            positionDecay = positionOffset.lengthSquared() > 0;

            value(scaleFrames, layerScale, time, layerTime, share, weight, SCALE, evaluation, scaleOffset, layerSample);
            scaleOffset.sub(hasScale ? scale : snapshot.scale).negate();
            scaleDecay = scaleOffset.lengthSquared() > 0;
        }

        void update(float time, float layerTime, float share, float decay, float weight,
            EntityExpressionRuntime.Evaluation evaluation, Vector3f layerSample) {
            if (decay == 0) {
                rotationDecay = false;
                positionDecay = false;
                scaleDecay = false;
            }
            hasRotation = rotationFrames != null || layerRotation != null || rotationDecay;
            if (hasRotation) {
                value(rotationFrames, layerRotation, time, layerTime, share, weight, ROTATION, evaluation, rotation,
                    layerSample);
                if (rotationDecay) {
                    rotation.fma(decay, rotationOffset);
                }
                rotation.endingTransitionPercentProgress = 0;
            }
            hasPosition = positionFrames != null || layerPosition != null || positionDecay;
            if (hasPosition) {
                value(positionFrames, layerPosition, time, layerTime, share, weight, POSITION, evaluation, position,
                    layerSample);
                if (positionDecay) {
                    position.fma(decay, positionOffset);
                }
                position.endingTransitionPercentProgress = 0;
            }
            hasScale = scaleFrames != null || layerScale != null || scaleDecay;
            if (hasScale) {
                value(scaleFrames, layerScale, time, layerTime, share, weight, SCALE, evaluation, scale, layerSample);
                if (scaleDecay) {
                    scale.fma(decay, scaleOffset);
                }
                scale.endingTransitionPercentProgress = 0;
            }
        }

        @Override
        public BoneTopLevelSnapshot getSnapshot() {
            return snapshot;
        }

        @Override
        public boolean pollRotationPoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target,
            Vector3f sample) {
            return hasRotation && copy(rotation, target);
        }

        @Override
        public boolean pollPositionPoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target,
            Vector3f sample) {
            return hasPosition && copy(position, target);
        }

        @Override
        public boolean pollScalePoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target,
            Vector3f sample) {
            return hasScale && copy(scale, target);
        }

        private static boolean copy(AnimationVec3 value, AnimationVec3 target) {
            target.set(value);
            target.endingTransitionPercentProgress = value.endingTransitionPercentProgress;
            return true;
        }
    }
}
