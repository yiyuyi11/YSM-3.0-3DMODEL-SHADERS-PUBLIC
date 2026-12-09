package com.elfmcys.ysm.geckolib3.core.keyframe.bone;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import org.joml.Vector3f;

/**
 * The segment before a clip's first key. When both values are literals they are folded into this object's floats and
 * the value objects are dropped (see {@link LinearKeyFrame}).
 */
public class TransitionKeyFrame extends BoneKeyFrame {
    private final Vector3v postPoint;
    private final boolean literal;
    private final float firstX, firstY, firstZ;
    private final float postX, postY, postZ;

    public TransitionKeyFrame(float firstStartTick, Vector3v firstPoint, Vector3v postPoint) {
        super(0, firstStartTick, literal(firstPoint, postPoint) ? null : firstPoint);
        this.literal = literal(firstPoint, postPoint);
        this.postPoint = literal ? null : postPoint;
        this.firstX = literal ? firstPoint.literalX() : 0;
        this.firstY = literal ? firstPoint.literalY() : 0;
        this.firstZ = literal ? firstPoint.literalZ() : 0;
        this.postX = literal ? postPoint.literalX() : 0;
        this.postY = literal ? postPoint.literalY() : 0;
        this.postZ = literal ? postPoint.literalZ() : 0;
    }

    private static boolean literal(Vector3v first, Vector3v post) {
        return Vector3v.isLiteral(first) && Vector3v.isLiteral(post);
    }

    @Override
    public Vector3f getLerpPoint(EntityExpressionRuntime.Evaluation evaluation, float percentCompleted, Vector3f dest) {
        if (!isEnd(percentCompleted)) {
            return getTransitionDst(evaluation, dest);
        } else if (literal) {
            return dest.set(postX, postY, postZ);
        } else {
            return postPoint.eval(evaluation, dest);
        }
    }

    /** The clip's first value, into {@code dest}. */
    public Vector3f getTransitionDst(EntityExpressionRuntime.Evaluation evaluation, Vector3f dest) {
        return literal ? dest.set(firstX, firstY, firstZ) : this.beginPoint.eval(evaluation, dest);
    }
}
