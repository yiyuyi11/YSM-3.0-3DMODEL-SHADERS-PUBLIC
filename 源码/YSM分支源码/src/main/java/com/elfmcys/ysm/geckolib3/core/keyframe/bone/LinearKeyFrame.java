package com.elfmcys.ysm.geckolib3.core.keyframe.bone;

import com.elfmcys.ysm.geckolib3.core.util.MathUtil;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import org.joml.Vector3f;

/**
 * A linear segment. When every value is a literal they are folded into this object's floats and the value objects
 * are dropped: sampling reads one object, and the values' expression objects are not kept alive by it.
 */
public class LinearKeyFrame extends BoneKeyFrame {
    private final Vector3v endPoint;
    private final Vector3v postPoint;
    private final boolean literal;
    private final float beginX, beginY, beginZ;
    private final float endX, endY, endZ;
    private final float postX, postY, postZ;

    public LinearKeyFrame(float startTick, float totalTick, Vector3v beginPoint, Vector3v endPoint,
        Vector3v postPoint) {
        super(startTick, totalTick, literal(beginPoint, endPoint, postPoint) ? null : beginPoint);
        this.literal = literal(beginPoint, endPoint, postPoint);
        this.endPoint = literal ? null : endPoint;
        this.postPoint = literal ? null : postPoint;
        this.beginX = literal ? beginPoint.literalX() : 0;
        this.beginY = literal ? beginPoint.literalY() : 0;
        this.beginZ = literal ? beginPoint.literalZ() : 0;
        this.endX = literal ? endPoint.literalX() : 0;
        this.endY = literal ? endPoint.literalY() : 0;
        this.endZ = literal ? endPoint.literalZ() : 0;
        this.postX = literal ? postPoint.literalX() : 0;
        this.postY = literal ? postPoint.literalY() : 0;
        this.postZ = literal ? postPoint.literalZ() : 0;
    }

    private static boolean literal(Vector3v begin, Vector3v end, Vector3v post) {
        return Vector3v.isLiteral(begin) && Vector3v.isLiteral(end) && Vector3v.isLiteral(post);
    }

    @Override
    public Vector3f getLerpPoint(EntityExpressionRuntime.Evaluation evaluation, float percentCompleted, Vector3f dest) {
        if (literal) {
            if (isBegin(percentCompleted)) {
                return dest.set(beginX, beginY, beginZ);
            }
            if (isEnd(percentCompleted)) {
                return dest.set(postX, postY, postZ);
            }
            return dest.set(MathUtil.lerpValues(percentCompleted, beginX, endX),
                MathUtil.lerpValues(percentCompleted, beginY, endY),
                MathUtil.lerpValues(percentCompleted, beginZ, endZ));
        }
        if (isBegin(percentCompleted)) {
            return beginPoint.eval(evaluation, dest);
        }
        if (isEnd(percentCompleted)) {
            return postPoint.eval(evaluation, dest);
        }
        beginPoint.eval(evaluation, dest);
        float beginX = dest.x, beginY = dest.y, beginZ = dest.z;
        endPoint.eval(evaluation, dest);
        return dest.set(MathUtil.lerpValues(percentCompleted, beginX, dest.x),
            MathUtil.lerpValues(percentCompleted, beginY, dest.y),
            MathUtil.lerpValues(percentCompleted, beginZ, dest.z));
    }
}
