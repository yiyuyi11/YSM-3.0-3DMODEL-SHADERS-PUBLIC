package com.elfmcys.ysm.geckolib3.core.keyframe.bone;

import com.elfmcys.ysm.geckolib3.core.util.MathUtil;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import org.joml.Vector3f;

/**
 * A Catmull-Rom segment. When every value is a literal they are folded into this object's floats and the value objects
 * are dropped (see {@link LinearKeyFrame}).
 */
public class CatmullRomKeyFrame extends BoneKeyFrame {
    private final Vector3v leftPoint;
    private final Vector3v endPoint;
    private final Vector3v rightPoint;
    private final Vector3v postPoint;
    private final boolean literal;
    private final float leftX, leftY, leftZ;
    private final float beginX, beginY, beginZ;
    private final float endX, endY, endZ;
    private final float rightX, rightY, rightZ;
    private final float postX, postY, postZ;

    public CatmullRomKeyFrame(float startTick, float totalTick, Vector3v leftPoint, Vector3v current, Vector3v endPoint,
        Vector3v postRight, Vector3v postPoint) {
        super(startTick, totalTick, literal(leftPoint, current, endPoint, postRight, postPoint) ? null : current);
        this.literal = literal(leftPoint, current, endPoint, postRight, postPoint);
        this.leftPoint = literal ? null : leftPoint;
        this.endPoint = literal ? null : endPoint;
        this.rightPoint = literal ? null : postRight;
        this.postPoint = literal ? null : postPoint;
        this.leftX = literal ? leftPoint.literalX() : 0;
        this.leftY = literal ? leftPoint.literalY() : 0;
        this.leftZ = literal ? leftPoint.literalZ() : 0;
        this.beginX = literal ? current.literalX() : 0;
        this.beginY = literal ? current.literalY() : 0;
        this.beginZ = literal ? current.literalZ() : 0;
        this.endX = literal ? endPoint.literalX() : 0;
        this.endY = literal ? endPoint.literalY() : 0;
        this.endZ = literal ? endPoint.literalZ() : 0;
        this.rightX = literal ? postRight.literalX() : 0;
        this.rightY = literal ? postRight.literalY() : 0;
        this.rightZ = literal ? postRight.literalZ() : 0;
        this.postX = literal ? postPoint.literalX() : 0;
        this.postY = literal ? postPoint.literalY() : 0;
        this.postZ = literal ? postPoint.literalZ() : 0;
    }

    private static boolean literal(Vector3v left, Vector3v begin, Vector3v end, Vector3v right, Vector3v post) {
        return Vector3v.isLiteral(left) && Vector3v.isLiteral(begin) && Vector3v.isLiteral(end)
            && Vector3v.isLiteral(right) && Vector3v.isLiteral(post);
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
            return dest.set(MathUtil.catmullRom(percentCompleted, leftX, beginX, endX, rightX),
                MathUtil.catmullRom(percentCompleted, leftY, beginY, endY, rightY),
                MathUtil.catmullRom(percentCompleted, leftZ, beginZ, endZ, rightZ));
        }
        if (isBegin(percentCompleted)) {
            return beginPoint.eval(evaluation, dest);
        }
        if (isEnd(percentCompleted)) {
            return postPoint.eval(evaluation, dest);
        }
        // A control point's expressions must finish before evaluating the next point.
        leftPoint.eval(evaluation, dest);
        float leftX = dest.x, leftY = dest.y, leftZ = dest.z;
        beginPoint.eval(evaluation, dest);
        float beginX = dest.x, beginY = dest.y, beginZ = dest.z;
        endPoint.eval(evaluation, dest);
        float endX = dest.x, endY = dest.y, endZ = dest.z;
        rightPoint.eval(evaluation, dest);
        return dest.set(MathUtil.catmullRom(percentCompleted, leftX, beginX, endX, dest.x),
            MathUtil.catmullRom(percentCompleted, leftY, beginY, endY, dest.y),
            MathUtil.catmullRom(percentCompleted, leftZ, beginZ, endZ, dest.z));
    }
}
