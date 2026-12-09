package com.elfmcys.ysm.geckolib3.core.keyframe.bone;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.FloatExpression;
import org.joml.Vector3f;

/**
 * A keyframe value. Components are evaluated in x, y, z order, exactly as many times as they are sampled; a keyframe
 * whose values are all literals folds them into its own fields instead ({@link #isLiteral}).
 */
public class Vector3v {
    private final FloatExpression x;
    private final FloatExpression y;
    private final FloatExpression z;

    public Vector3v(FloatExpression x, FloatExpression y, FloatExpression z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public Vector3f eval(EntityExpressionRuntime.Evaluation evaluation, Vector3f dest) {
        return dest.set(evaluation.evaluate(x), evaluation.evaluate(y), evaluation.evaluate(z));
    }

    /** Whether every component is a literal (its value then is {@link #literalX} etc.). */
    static boolean isLiteral(Vector3v value) {
        return value != null && value.x instanceof FloatExpression.Literal && value.y instanceof FloatExpression.Literal
            && value.z instanceof FloatExpression.Literal;
    }

    float literalX() {
        return ((FloatExpression.Literal)x).value();
    }

    float literalY() {
        return ((FloatExpression.Literal)y).value();
    }

    float literalZ() {
        return ((FloatExpression.Literal)z).value();
    }
}
