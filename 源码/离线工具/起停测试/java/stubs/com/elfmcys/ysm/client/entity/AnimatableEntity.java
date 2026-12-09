package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.geckolib3.core.AnimationState;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.model.resource.client.AnimationStore;

/**
 * Harness stand-in (tools/loco; never shipped) with the members the animation player, the coded controller and its
 * animation cache call: animations by name (resolved like a model's own complete store: cacheable when present).
 */
public abstract class AnimatableEntity<TEntity> {
    public abstract Animation getAnimation(String name);

    public final AnimationStore animationResolutionSource() {
        return null;
    }

    public final AnimationStore.Resolution resolveAnimation(String name) {
        var animation = getAnimation(name);
        return new AnimationStore.Resolution(animation, false, animation != null);
    }

    public void setCodedAnimationStates(String controllerName, AnimationState state) {}
}
