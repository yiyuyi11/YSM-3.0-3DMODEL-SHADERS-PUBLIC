package com.elfmcys.ysm.geckolib3.core.keyframe;

import com.elfmcys.ysm.geckolib3.core.util.MathUtil;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * A rotation point that turns the pose the controllers before it left, instead of replacing it: by a share of a clip's
 * turn from one of its values to another (both offsets from the bone's rest, Euler ZYX radians), in the parent's frame,
 * at most cap radians; with a level direction (the bone's bind direction to its child joint) the turn never lifts that
 * direction above the level of the parent's frame nor swings it behind its frontal plane (+Z, the model's back), nor
 * beyond the pose's own height or depth when that already is. Its ending progress blends the turned pose back to the
 * pose before it. The vector itself holds the clip's value.
 */
public final class RelativeRotation extends AnimationVec3 {
    private final float axisX;
    private final float axisY;
    private final float axisZ;
    private final float angle;
    @Nullable
    private final Vector3f level;

    /** The turn from from to to; rest is the bone's rest rotation. */
    public RelativeRotation(Vector3f from, Vector3f to, Vector3f rest, float scale, float cap,
        @Nullable Vector3f level) {
        super(to);
        var turn = zyx(new Vector3f(to).add(rest)).mul(zyx(new Vector3f(from).add(rest)).conjugate());
        if (turn.w < 0) {
            turn.set(-turn.x, -turn.y, -turn.z, -turn.w);
        }
        float half = (float)Math.sqrt(turn.x * turn.x + turn.y * turn.y + turn.z * turn.z);
        float full = 2 * (float)Math.atan2(half, turn.w);
        if (half < 1e-6f) {
            this.axisX = 1;
            this.axisY = 0;
            this.axisZ = 0;
            this.angle = 0;
        } else {
            this.axisX = turn.x / half;
            this.axisY = turn.y / half;
            this.axisZ = turn.z / half;
            this.angle = Math.min(full * scale, cap);
        }
        this.level = level;
    }

    @Override
    public void applyRotation(Vector3f dst, Vector3f initRot) {
        var base = zyx(new Vector3f(dst).add(initRot));
        float share = 1;
        if (level != null && angle > 0) {
            var held = base.transform(new Vector3f(level));
            float top = Math.max(0, held.y);
            float back = Math.max(0, held.z);
            if (!within(1, base, top, back)) {
                float low = 0;
                for (int i = 0; i < 12; i++) {
                    float mid = (low + share) / 2;
                    if (within(mid, base, top, back)) {
                        low = mid;
                    } else {
                        share = mid;
                    }
                }
                share = low;
            }
        }
        var turned = turn(share).mul(base);
        if (endingTransitionPercentProgress != 0) {
            turned.nlerp(base, endingTransitionPercentProgress);
        }
        MathUtil.getEulerAnglesZYX(turned, dst).sub(initRot);
    }

    private Quaternionf turn(float share) {
        return new Quaternionf().rotationAxis(angle * share, axisX, axisY, axisZ);
    }

    /** The rotation of Euler angles applied Z, then Y, then X (the bone convention). */
    private static Quaternionf zyx(Vector3f euler) {
        return new Quaternionf().rotateZYX(euler.z, euler.y, euler.x);
    }

    /** Whether the level direction after share of the turn on base stays at most top high and back deep. */
    private boolean within(float share, Quaternionf base, float top, float back) {
        var direction = turn(share).mul(base).transform(new Vector3f(level));
        return direction.y <= top && direction.z <= back;
    }
}
