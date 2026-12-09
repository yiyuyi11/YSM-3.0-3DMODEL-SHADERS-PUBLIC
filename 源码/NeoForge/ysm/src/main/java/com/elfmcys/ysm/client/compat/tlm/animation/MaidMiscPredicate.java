package com.elfmcys.ysm.client.compat.tlm.animation;

import com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate;
import com.elfmcys.ysm.client.entity.CustomHumanoidEntity;
import com.elfmcys.ysm.client.entity.IPreviewEntity;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.github.tartaricacid.touhoulittlemaid.entity.item.EntitySit;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.MaidGameRecordManager;

import static com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate.playAnimation;

/**
 * 2.6.5 女仆 controller 集合里 {@code maid.misc} 的谓词（类 {@code O00O0oo00o0o0ooO0ooOOo0o}）：
 * 下棋/游戏胜负与乞讨。
 * 移植自 lhx28 的 ysm3_fix_1.21.1（原样）。
 *
 * <p>
 * 2.6.5 的三段判断与播放顺序（逐字对应）：
 * <ol>
 * <li>骑在 {@link EntitySit} 上（TLM 的椅子/下棋/看电脑/弹琴等坐具）时读取
 * {@link MaidGameRecordManager#isWin()}/{@link MaidGameRecordManager#isLost()}，分别播 {@code game_win}/{@code game_lost}；</li>
 * <li>否则 {@link EntityMaid#isBegging()} 为真播 {@code beg}；</li>
 * <li>都不满足返回 {@link PlayState#STOP}（不接管该帧）。</li>
 * </ol>
 * 动画名来自 {@code animations/tlm.animation.json}（2.6.5 顺序：{@code {"game_win","game_lost","beg"}}）。
 */
public final class MaidMiscPredicate implements IAnimationPredicate<CustomHumanoidEntity<?>> {
    /** 与 2.6.5 的 {@code String[] {"game_win","game_lost","beg"}} 完全一致（controller 发现用）。 */
    public static final String[] ANIMATIONS = { "game_win", "game_lost", "beg" };

    public static final MaidMiscPredicate INSTANCE = new MaidMiscPredicate();

    private MaidMiscPredicate() {}

    @Override
    public PlayState test(AnimationEvent<CustomHumanoidEntity<?>> event) {
        var animatable = event.getAnimatableEntity();
        if (!(animatable.getEntity() instanceof EntityMaid maid) || animatable instanceof IPreviewEntity) {
            return PlayState.STOP;
        }
        if (maid.getVehicle() instanceof EntitySit) {
            var record = maid.getGameRecordManager();
            if (record.isWin()) {
                return playAnimation(event, "game_win");
            }
            if (record.isLost()) {
                return playAnimation(event, "game_lost");
            }
        }
        return maid.isBegging() ? playAnimation(event, "beg") : PlayState.STOP;
    }
}
