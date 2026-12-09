package com.elfmcys.ysm.client.compat.tlm.animation;

import com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate;
import com.elfmcys.ysm.client.entity.CustomHumanoidEntity;
import com.elfmcys.ysm.client.entity.IPreviewEntity;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.github.tartaricacid.touhoulittlemaid.api.client.render.MaidRenderState;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;

import static com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate.playAnimation;

/**
 * 2.6.5 女仆 controller 集合里 {@code maid.statue} 的谓词（类 {@code ooooo0000OO00O00o0OOO000}）：
 * 按 {@link EntityMaid#renderState} 让雕像/手办形态播静态姿势。
 * 移植自 lhx28 的 ysm3_fix_1.21.1（原样）。
 *
 * <p>
 * 映射（逐字对应 2.6.5）：{@link MaidRenderState#STATUE} → {@code statue}，
 * {@link MaidRenderState#GARAGE_KIT} → {@code garage_kit}，其它（{@link MaidRenderState#ENTITY}）→
 * {@link PlayState#STOP}。静态姿势不做时间推进由“不播动画”自然成立（模型停在绑定姿势）。
 */
public final class MaidStatuePredicate implements IAnimationPredicate<CustomHumanoidEntity<?>> {
    /** 与 2.6.5 的 {@code String[] {"statue","garage_kit"}} 完全一致（controller 发现用）。 */
    public static final String[] ANIMATIONS = { "statue", "garage_kit" };

    public static final MaidStatuePredicate INSTANCE = new MaidStatuePredicate();

    private MaidStatuePredicate() {}

    @Override
    public PlayState test(AnimationEvent<CustomHumanoidEntity<?>> event) {
        var animatable = event.getAnimatableEntity();
        if (!(animatable.getEntity() instanceof EntityMaid maid) || animatable instanceof IPreviewEntity) {
            return PlayState.STOP;
        }
        return switch (maid.renderState) {
            case STATUE -> playAnimation(event, "statue");
            case GARAGE_KIT -> playAnimation(event, "garage_kit");
            default -> PlayState.STOP;
        };
    }
}
