package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.expression.host.AnimationExecutionState;
import com.elfmcys.ysm.expression.host.ControllerExecutionState;
import com.elfmcys.ysm.geckolib3.core.PlayState;

/**
 * Harness stand-in (tools/loco; never shipped): the members YSM's animation player and coded controller call on an
 * evaluation, with numeric keyframe values only (Literal, Scaled). Same binary names and descriptors as v18's, so the
 * real AnimationPlayer / CodedAnimationController / keyframe classes link against it offline.
 */
public final class EntityExpressionRuntime {
    private EntityExpressionRuntime() {}

    public static final class Evaluation {
        public void setControllerContext(ControllerExecutionState value) {}

        public void setAnimationContext(AnimationExecutionState value) {}

        public void endAnimationContext() {}

        public float evaluate(FloatExpression expression) {
            if (expression instanceof FloatExpression.Literal literal) {
                return literal.value();
            }
            if (expression instanceof FloatExpression.Scaled scaled) {
                return evaluate(scaled.source()) * scaled.factor();
            }
            throw new UnsupportedOperationException("Molang in a harness clip");
        }

        public PlayState codedController(FloatExpression.Program program) {
            throw new UnsupportedOperationException("Molang controller predicate in the harness");
        }
    }
}
