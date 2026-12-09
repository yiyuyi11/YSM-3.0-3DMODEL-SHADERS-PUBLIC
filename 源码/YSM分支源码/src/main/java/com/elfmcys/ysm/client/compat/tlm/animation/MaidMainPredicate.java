package com.elfmcys.ysm.client.compat.tlm.animation;

import com.elfmcys.ysm.client.animation.Priority;
import com.elfmcys.ysm.client.animation.loco.LocoDriver;
import com.elfmcys.ysm.client.animation.loco.LocoFollow;
import com.elfmcys.ysm.client.animation.loco.WalkPace;
import com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate;
import com.elfmcys.ysm.client.compat.slashblade.SlashBladeCompat;
import com.elfmcys.ysm.client.compat.swarfare.SWarfareCompat;
import com.elfmcys.ysm.client.compat.tacz.TACZCompat;
import com.elfmcys.ysm.client.entity.CustomHumanoidEntity;
import com.elfmcys.ysm.client.entity.IPreviewEntity;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.builder.LoopType;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.github.tartaricacid.touhoulittlemaid.api.client.render.MaidRenderState;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;

import java.util.function.BiPredicate;

import static com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate.playAnimation;

/**
 * 女仆主状态 controller（{@code player.main}）的谓词：2.6.5 类
 * {@code oOoO0oOo0OoooOOoO0oO0O00} 与 {@code OOOOOo0o0Oo00Ooo0OO0O0Oo} 的合成。
 * 移植自 lhx28 的 ysm3_fix_1.21.1；起停与走路步频（{@link LocoDriver}、{@link WalkPace}）为本分支所加。
 *
 * <p>
 * 2.6.5 的女仆集合与玩家集合共用同一份 controller 骨架，但 {@code main} 用的是<b>女仆专属</b>主谓词：读取
 * {@link EntityMaid}、{@link MaidRenderState}，并维护一套按优先级排列的 maid 动画状态表（death/sleep/swim/
 * ladder/sit/swim_stand/attacked/jump/run/walk/idle）。3.0 的 {@code PlayerMainPredicate} 绑定了
 * {@code CustomPlayerEntity} 且带 BFM/ParCool/Create 等玩家专用逻辑，不能直接复用；因此这里按 3.0 的
 * {@code AnimationState} 形态重建 maid 版（状态谓词逐条对应 2.6.5），而 controller 骨架与 hold/swing/use/passenger/
 * armor 等用的是与玩家相同的谓词（{@link TlmMaidControllerCollection}），起停用与玩家相同的 {@link LocoDriver}。
 *
 * <p>
 * 分流顺序（与 3.0 {@code PlayerMainPredicate} 相同，去掉玩家专属的 BFM/ParCool/Create）：
 * <ol>
 * <li>非 {@link EntityMaid}、预览实体、{@link MaidRenderState} 非 {@code ENTITY}、骑乘存活载具 → {@code STOP}
 * （雕像/手办交给 {@code maid.statue}，骑乘交给 {@code player.vehicle}）；</li>
 * <li>按优先级从高到低匹配 maid 状态表；命中后先走拔刀剑/枪械兼容（{@link SlashBladeCompat}、{@link TACZCompat}、
 * {@link SWarfareCompat}，三者签名都是 {@code LivingEntity} 泛型，2.6.5 女仆 main 同样有 TACZ/SWEM 兼容），</li>
 * <li>否则与玩家相同：模型带起停片段（loco:*）时 idle/walk/run/jump 交给 {@link LocoDriver}（按女仆的位移检测起步、
 * 停步，步频随地速），持枪时 TACZ 的 tac:* 一套同样处理；其余按状态表里的动画名 + loop 播放（2.6.5 的兜底路径）。
 * 走路片段（walk、tac:walk 等，由 YSM 自己的播放器播放时）按女仆地速与原版走路速度之比放慢或加快（{@link WalkPace}）。</li>
 * </ol>
 *
 * <p>
 * 状态表与 2.6.5 的差异（记录在实现报告的动画名映射里，均为 3.0 补充）：额外注册 3.0 玩家版的 {@code sneak}/
 * {@code sneaking}（任务要求“sneak”动作）；不注册玩家专属的 {@code walk_back}/{@code fly}/{@code elytra_fly}/
 * {@code riptide}/{@code bfm:*}，2.6.5 女仆也没有。
 */
public final class MaidMainPredicate implements IAnimationPredicate<CustomHumanoidEntity<?>> {
    private static final float MIN_SPEED = 0.05f;

    @SuppressWarnings("unchecked")
    private static final ReferenceArrayList<State>[] STATES = new ReferenceArrayList[Priority.LOWEST + 1];

    static {
        for (int i = 0; i < STATES.length; i++) {
            STATES[i] = new ReferenceArrayList<>(6);
        }
        registerStates();
    }

    /** Walk and run starts and stops, as the player's main predicate has them; one per controller, so per maid. */
    private final LocoDriver loco = new LocoDriver();
    /** The same with a TACZ gun in the main hand (tac:idle, tac:walk, tac:run, tac:loco:*). */
    private final LocoDriver gunLoco = new LocoDriver("tac:", TACZCompat::playGunMain);
    /** The pace of walking clips YSM's own player plays. */
    private final WalkPace walkPace = new WalkPace();

    /**
     * 2.6.5 {@code OOOOOo0o0Oo00Ooo0OO0O0Oo#oOo0OO0O0o000OO0O000oo0o} 的 13 条状态 + 3.0 的 sneak 两条。
     * 优先级/loop 与 2.6.5 逐条一致（death/attacked 为 PLAY_ONCE，其余 LOOP）。
     */
    private static void registerStates() {
        register("death", LoopType.PLAY_ONCE, Priority.HIGHEST, (maid, event) -> maid.isDeadOrDying());
        register("sleep", Priority.HIGHEST, (maid, event) -> maid.getPose() == Pose.SLEEPING);
        register("swim", Priority.HIGHEST, (maid, event) -> maid.isSwimming());

        register("ladder_up", Priority.HIGHEST, (maid, event) -> maid.onClimbable() && verticalSpeed(maid) > 0);
        register("ladder_stillness", Priority.HIGHEST, (maid, event) -> maid.onClimbable() && verticalSpeed(maid) == 0);
        register("ladder_down", Priority.HIGHEST, (maid, event) -> maid.onClimbable() && verticalSpeed(maid) < 0);

        // 2.6.5：sit 状态优先级 HIGH（1），只在“没有载具的坐姿”出现；
        // 骑在 EntitySit/EntityChair 上时 main 已因 vehicle != null 提前 STOP，交给 player.vehicle。
        register("sit", Priority.HIGH, (maid, event) -> maid.isMaidInSittingPose());

        register("swim_stand", Priority.NORMAL, (maid, event) -> maid.isInWater() && !maid.onGround());
        register("attacked", LoopType.PLAY_ONCE, Priority.NORMAL, (maid, event) -> maid.hurtTime > 0);
        register("jump", Priority.NORMAL, (maid, event) -> !maid.onGround() && !maid.isInWater());
        // 3.0 补充（2.6.5 女仆状态表没有）：模型有 sneak/sneaking 时随潜行姿态播放。
        register("sneak", Priority.NORMAL, (maid, event) -> maid.onGround() && maid.getPose() == Pose.CROUCHING
            && Math.abs(event.getLimbSwingAmount()) > MIN_SPEED);
        register("sneaking", Priority.NORMAL, (maid, event) -> maid.onGround() && maid.getPose() == Pose.CROUCHING);

        register("run", Priority.LOW, (maid, event) -> maid.onGround() && maid.isSprinting());
        register("walk", Priority.LOW,
            (maid, event) -> maid.onGround() && event.getLimbSwingAmount() > MIN_SPEED);

        register("idle", Priority.LOWEST, (maid, event) -> true);
    }

    private static void register(String animationName, int priority,
        BiPredicate<EntityMaid, AnimationEvent<CustomHumanoidEntity<?>>> predicate) {
        register(animationName, LoopType.LOOP, priority, predicate);
    }

    private static void register(String animationName, LoopType loopType, int priority,
        BiPredicate<EntityMaid, AnimationEvent<CustomHumanoidEntity<?>>> predicate) {
        STATES[priority].add(new State(animationName, loopType, priority, predicate));
    }

    /** 20 tick 的垂直速度（格/秒的近似），与 2.6.5 的 ladder 判定一致。 */
    private static float verticalSpeed(EntityMaid maid) {
        return 20.0f * (float)(maid.position().y - maid.yo);
    }

    @Override
    public PlayState test(AnimationEvent<CustomHumanoidEntity<?>> event) {
        var animatable = event.getAnimatableEntity();
        if (!(animatable.getEntity() instanceof EntityMaid maid) || animatable instanceof IPreviewEntity) {
            return PlayState.STOP;
        }
        // 雕像/手办：2.6.5 主谓词直接 STOP，姿势由 maid.statue 控制。
        if (maid.renderState != MaidRenderState.ENTITY) {
            return PlayState.STOP;
        }
        // 载具动画由 player.vehicle 负责（2.6.5 同）。
        Entity vehicle = maid.getVehicle();
        if (vehicle != null && vehicle.isAlive()) {
            return PlayState.STOP;
        }

        event.getCodedController().setWalkPace(walkPace.of(maid, event.getEntityTickCount()));
        for (int i = Priority.HIGHEST; i <= Priority.LOWEST; i++) {
            for (State state : STATES[i]) {
                if (!state.predicate().test(maid, event)) {
                    continue;
                }
                String animationName = state.animationName();
                LoopType loopType = state.loopType();
                // 拔刀剑：起手动作优先于普通状态动画（3.0 玩家 main 的第一分支）。
                PlayState slashBlade = SlashBladeCompat.playMainAnimation(maid, event, animationName, loopType);
                if (slashBlade != null) {
                    return slashBlade;
                }
                // TACZ：持枪时用 tac:<state> 频道（2.6.5 女仆 main 的第二个兼容分支）；模型带 tac:loco:* 时与玩家相同交给起停。
                if (TACZCompat.gunMain(maid)) {
                    if (gunLoco.available(event)) {
                        gunLoco.sample(event.getEntityTickCount(), maid, false);
                        gunLoco.tick().aiming = TACZCompat.isAiming(maid);
                        // TACZ's sprint hold clip (hold_mainhand, after this controller) follows the legs' loop.
                        LocoFollow.set(animatable, gunLoco);
                        return gunLoco.play(event, animationName, loopType);
                    }
                    PlayState gun = TACZCompat.playGunMainAnimation(maid, event, animationName, loopType);
                    if (gun != null) {
                        return gun;
                    }
                }
                // 卓越前线（3.0 玩家 main 的第三个兼容分支，签名同为 LivingEntity 泛型）。
                PlayState warfare = SWarfareCompat.playGunMainAnimation(maid, event, animationName, loopType);
                if (warfare != null) {
                    return warfare;
                }
                if (loco.available(event)) {
                    loco.sample(event.getEntityTickCount(), maid, false);
                    return loco.play(event, animationName, loopType);
                }
                return playAnimation(event, animationName, loopType);
            }
        }
        return PlayState.STOP;
    }

    private record State(String animationName, LoopType loopType, int priority,
        BiPredicate<EntityMaid, AnimationEvent<CustomHumanoidEntity<?>>> predicate) {}
}
