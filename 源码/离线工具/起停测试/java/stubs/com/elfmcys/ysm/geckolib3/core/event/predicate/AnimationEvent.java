package com.elfmcys.ysm.geckolib3.core.event.predicate;

import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.geckolib3.core.controller.CodedAnimationController;

/** Harness stand-in (tools/loco; never shipped): v18's AnimationEvent members the controllers and predicates use. */
public class AnimationEvent<T extends AnimatableEntity<?>> {
    private final T animatable;
    private final int entityTickCount;
    private final float partialTick;
    public float renderTicks;
    protected CodedAnimationController<T> codedController;

    public AnimationEvent(T animatable, int entityTickCount, float partialTick) {
        this.animatable = animatable;
        this.entityTickCount = entityTickCount;
        this.partialTick = partialTick;
        this.renderTicks = entityTickCount + partialTick;
    }

    public float getRenderTicks() {
        return renderTicks;
    }

    public T getAnimatableEntity() {
        return animatable;
    }

    public int getEntityTickCount() {
        return entityTickCount;
    }

    public float getRequestedPartialTick() {
        return partialTick;
    }

    public float getPartialTick() {
        return partialTick;
    }

    public CodedAnimationController<T> getCodedController() {
        return codedController;
    }

    public void setCodedAnimationController(CodedAnimationController<T> controller) {
        this.codedController = controller;
    }
}
