package com.elfmcys.ysm.geckolib3.core.keyframe;

import com.elfmcys.ysm.geckolib3.core.util.MathUtil;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

public class AnimationVec3 extends Vector3f {
    public float endingTransitionPercentProgress = 1f;
    /**
     * A relative bone layer's turn of the pose before ({@code CodedAnimationController.LAYER_RELATIVE}), which
     * {@link #applyRotation} applies instead of this rotation; set by that layer's poll, cleared before every rotation
     * poll by the pose writer and by {@link #reset}.
     */
    @Nullable
    public RelativeRotation relative;

    public AnimationVec3() {}

    public AnimationVec3(Vector3f point) {
        super(point);
    }

    public void reset(float value) {
        set(value);
        endingTransitionPercentProgress = 1f;
        relative = null;
    }

    public void setEndingTransitionPercentProgressIfLess(float endingTransitionPercentProgress) {
        if (endingTransitionPercentProgress < this.endingTransitionPercentProgress) {
            this.endingTransitionPercentProgress = endingTransitionPercentProgress;
        }
    }

    public void apply(Vector3f dst) {
        var endingTransitionPercentProgress = this.endingTransitionPercentProgress;
        if (endingTransitionPercentProgress == 0) {
            dst.set(this);
        } else {
            MathUtil.lerpValues(endingTransitionPercentProgress, this, dst, dst);
        }
    }

    public void applyRotation(Vector3f dst, Vector3f initRot) {
        if (relative != null) {
            relative.applyRotation(dst, initRot);
            return;
        }
        var endingTransitionPercentProgress = this.endingTransitionPercentProgress;
        if (endingTransitionPercentProgress == 0) {
            dst.set(this);
        } else {
            MathUtil.lerpRotationValues(endingTransitionPercentProgress, this, dst, initRot, dst);
        }
    }
}
