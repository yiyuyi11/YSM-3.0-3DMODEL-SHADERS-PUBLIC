package com.elfmcys.ysm.client.compat.tlm.animation;

import com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate;
import com.elfmcys.ysm.client.compat.swem.SwemCompat;
import com.elfmcys.ysm.client.entity.CustomHumanoidEntity;
import com.elfmcys.ysm.client.entity.IPreviewEntity;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.builder.LoopType;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.github.tartaricacid.touhoulittlemaid.entity.favorability.Type;
import com.github.tartaricacid.touhoulittlemaid.entity.item.EntityBroom;
import com.github.tartaricacid.touhoulittlemaid.entity.item.EntityChair;
import com.github.tartaricacid.touhoulittlemaid.entity.item.EntitySit;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Saddleable;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.Boat;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

import static com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate.playAnimation;

/**
 * 2.6.5 女仆 controller 集合里 {@code player.vehicle} 的谓词（类 {@code oOo00o0Ooo0oo0oooOO0O000}）：
 * 在 3.0 玩家 {@code VehiclePredicate} 的通用载具判定之后，追加 TLM 坐具/椅子的专属动画名。
 * 移植自 lhx28 的 ysm3_fix_1.21.1（原样）。
 *
 * <p>
 * 顺序与 2.6.5 一致（每个分支都返回，不再落到后面的分支）：
 * <ol>
 * <li>SWEM 骑乘动画（{@link SwemCompat#getAnimation}）；</li>
 * <li>模型自带的车辆条件（3.0 {@code ConditionManager#getVehicle}，对应模型 JSON 的 {@code vehicle$*}）；</li>
 * <li>原版兼容：猪 → {@code ride_pig}、可骑乘 → {@code ride}、船 → {@code boat}；</li>
 * <li>被玩家抱起（载具是玩家）→ {@code carryon:princess}（2.6.5 的 {@code var13}）；</li>
 * <li>TLM 专属：{@link EntitySit#getJoyType()} → {@code gomoku}/{@code bookshelf}/{@code computer}/
 * {@code keyboard}/{@code picnic}；{@link EntityChair} → {@code chair}；{@link EntityBroom} → {@code broom}；</li>
 * <li>兜底 {@code sit}。</li>
 * </ol>
 * 动画名来自 {@code animations/tlm.animation.json}。注意 2.6.5 把 TLM 专属分支放在兜底 {@code sit} 之前，
 * 因此 {@code EntitySit/Chair/Broom} 不会误播 {@code sit}。
 */
public final class MaidVehiclePredicate implements IAnimationPredicate<CustomHumanoidEntity<?>> {
    public static final MaidVehiclePredicate INSTANCE = new MaidVehiclePredicate();

    private MaidVehiclePredicate() {}

    @Override
    public PlayState test(AnimationEvent<CustomHumanoidEntity<?>> event) {
        return Objects.requireNonNullElse(vehicleAnimation(event), PlayState.STOP);
    }

    private @Nullable PlayState vehicleAnimation(AnimationEvent<CustomHumanoidEntity<?>> event) {
        var animatable = event.getAnimatableEntity();
        if (!(animatable.getEntity() instanceof EntityMaid maid) || animatable instanceof IPreviewEntity) {
            return null;
        }
        Entity vehicle = maid.getVehicle();
        if (vehicle == null || !vehicle.isAlive()) {
            return null;
        }

        String swemAnimation = SwemCompat.getAnimation(maid);
        if (StringUtils.isNoneBlank(swemAnimation)) {
            return playAnimation(event, swemAnimation, LoopType.LOOP);
        }

        var conditionManager = animatable.getConditionManager();
        if (conditionManager != null && conditionManager.getVehicle() != null) {
            String name = conditionManager.getVehicle().doTest(maid);
            if (StringUtils.isNoneBlank(name)) {
                return playAnimation(event, name, LoopType.LOOP);
            }
        }

        if (vehicle instanceof Pig) {
            return playAnimation(event, "ride_pig", LoopType.LOOP);
        }
        if (vehicle instanceof Saddleable) {
            return playAnimation(event, "ride", LoopType.LOOP);
        }
        if (vehicle instanceof Boat) {
            return playAnimation(event, "boat", LoopType.LOOP);
        }
        // 玩家抱起女仆（TLM 的 princess carry）：2.6.5 用 TLM 桥的 isCarried(entity) && vehicle instanceof Player。
        if (vehicle instanceof Player) {
            return playAnimation(event, "carryon:princess", LoopType.LOOP);
        }

        PlayState tlm = tlmVehicleAnimation(event, vehicle);
        return tlm != null ? tlm : playAnimation(event, "sit", LoopType.LOOP);
    }

    /** TLM 坐具/椅子/扫帚的专属映射（2.6.5 类 {@code OOOooooOOoO0OoooOO0OoOO0} 逐条对应）。 */
    private @Nullable PlayState tlmVehicleAnimation(AnimationEvent<CustomHumanoidEntity<?>> event, Entity vehicle) {
        if (vehicle instanceof EntitySit sit) {
            String joyType = sit.getJoyType();
            if (Type.GOMOKU.getTypeName().equals(joyType)) {
                return playAnimation(event, "gomoku", LoopType.LOOP);
            }
            if (Type.BOOKSHELF.getTypeName().equals(joyType)) {
                return playAnimation(event, "bookshelf", LoopType.LOOP);
            }
            if (Type.COMPUTER.getTypeName().equals(joyType)) {
                return playAnimation(event, "computer", LoopType.LOOP);
            }
            if (Type.KEYBOARD.getTypeName().equals(joyType)) {
                return playAnimation(event, "keyboard", LoopType.LOOP);
            }
            if (Type.ON_HOME_MEAL.getTypeName().equals(joyType)) {
                return playAnimation(event, "picnic", LoopType.LOOP);
            }
        }
        if (vehicle instanceof EntityChair chair) {
            // TLM 原生 ConditionalChair（TLM 1.5.4 源码 client/animation/gecko/condition/ConditionalChair.java）：
            // 坐具 model_id 命中模型里的 chair$<model_id> 条件动画（如 tlm 槽的 chair$touhou_little_maid:moto）时优先，
            // 否则回落到通用 chair。2.6.5 的 YSM 女仆适配只播 chair（该条件只被 TLM 原生动画管理器消费），这里补齐。
            String chairModelId = chair.getModelId();
            if (StringUtils.isNotBlank(chairModelId)) {
                String conditional = "chair$" + chairModelId;
                if (event.getAnimatableEntity().getAnimation(conditional) != null) {
                    return playAnimation(event, conditional, LoopType.LOOP);
                }
            }
            return playAnimation(event, "chair", LoopType.LOOP);
        }
        if (vehicle instanceof EntityBroom) {
            return playAnimation(event, "broom", LoopType.LOOP);
        }
        return null;
    }
}
