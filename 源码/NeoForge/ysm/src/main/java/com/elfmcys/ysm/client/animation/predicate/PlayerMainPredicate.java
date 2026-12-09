package com.elfmcys.ysm.client.animation.predicate;

import com.elfmcys.ysm.client.animation.AnimationRegister;
import com.elfmcys.ysm.client.animation.AnimationState;
import com.elfmcys.ysm.client.animation.Priority;
import com.elfmcys.ysm.client.animation.loco.LocoDriver;
import com.elfmcys.ysm.client.animation.loco.LocoFollow;
import com.elfmcys.ysm.client.animation.loco.WalkPace;
import com.elfmcys.ysm.client.compat.create.CreateCompat;
import com.elfmcys.ysm.client.compat.parcool.ParCoolCompat;
import com.elfmcys.ysm.client.compat.slashblade.SlashBladeCompat;
import com.elfmcys.ysm.client.compat.swarfare.SWarfareCompat;
import com.elfmcys.ysm.client.compat.tacz.TACZCompat;
import com.elfmcys.ysm.client.entity.CustomPlayerEntity;
import com.elfmcys.ysm.client.entity.IPreviewEntity;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.builder.LoopType;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

import static com.elfmcys.ysm.client.animation.predicate.IAnimationPredicate.playAnimation;

/**
 * YSM's main predicate
 * whose final default branch hands idle, walk, run and jump to {@link LocoDriver} for models with walk and run starts
 * and stops; everything before it (vehicles, ParCool, Create, SlashBlade, TACZ, SuperbWarfare) and every other model
 * play exactly as before, except that walking clips step at the body's pace ({@link WalkPace}).
 */
public class PlayerMainPredicate implements IAnimationPredicate<CustomPlayerEntity> {
    @SuppressWarnings("unchecked")
    private static final ReferenceArrayList<AnimationState<Player, CustomPlayerEntity>>[] DATA =
        new ReferenceArrayList[Priority.LOWEST + 1];

    static {
        for (int i = 0; i < DATA.length; i++) {
            DATA[i] = new ReferenceArrayList<>(6);
        }
    }

    public static void register(AnimationState<Player, CustomPlayerEntity> state) {
        DATA[state.getPriority()].add(state);
    }

    /** Walk and run starts and stops; one per controller, so per player. */
    private final LocoDriver loco = new LocoDriver();
    /** The same with a TACZ gun in the main hand: TACZ's main channel (tac:idle, tac:walk, tac:run, tac:loco:*). */
    private final LocoDriver gunLoco = new LocoDriver("tac:", TACZCompat::playGunMain);
    /** The pace of walking clips YSM's own player plays (a model's own walk, and walks loco passes on). */
    private final WalkPace walkPace = new WalkPace();

    /**
     * The local player's backward stop (the NeoForge port's fix, user-tested): the tick S was last held while walk_back
     * played on the ground, and the player it was. S released, walk_back / walk route to idle for up to 7 ticks, so the
     * model's reverse-leg-to-idle blend starts on the key release.
     */
    private int lastReverseInputTick = Integer.MIN_VALUE;
    private int lastReverseEntity = -1;

    @Override
    public PlayState test(AnimationEvent<CustomPlayerEntity> event) {
        Player player = event.getAnimatableEntity().getEntity();
        if (player == null) {
            return PlayState.STOP;
        }
        if (event.getAnimatableEntity() instanceof IPreviewEntity) {
            return PlayState.STOP;
        }
        // 跑酷模组兼容
        boolean parcool = ParCoolCompat.hasAnimation(player);
        if (parcool) {
            return PlayState.STOP;
        }
        // 载具动画单独检查
        Entity vehicle = player.getVehicle();
        if (vehicle != null && vehicle.isAlive()) {
            return PlayState.STOP;
        }
        // 机械动力悬链动画
        if (CreateCompat.isHangingSkyhook(player)) {
            // 复用跑酷悬链动画
            return playAnimation(event, "parcool:ride_zipline");
        }

        event.getCodedController().setWalkPace(walkPace.of(player, event.getEntityTickCount()));
        for (int i = Priority.HIGHEST; i <= Priority.LOWEST; i++) {
            for (AnimationState<Player, CustomPlayerEntity> state : DATA[i]) {
                if (state.getPredicate().test(player, event)) {
                    String animationName = state.getAnimationName();
                    LoopType loopType = state.getLoopType();

                    if (player instanceof net.minecraft.client.player.LocalPlayer local) {
                        boolean groundWalk = animationName.equals("walk_back") || animationName.equals("walk")
                            || animationName.equals(AnimationRegister.IDLE);
                        if (lastReverseEntity != player.getId() || !groundWalk || !player.onGround()
                            || local.input.forwardImpulse > 0 || local.input.leftImpulse != 0) {
                            lastReverseInputTick = Integer.MIN_VALUE;
                        }
                        lastReverseEntity = player.getId();
                        if (groundWalk && local.input.forwardImpulse < 0 && animationName.equals("walk_back")) {
                            lastReverseInputTick = player.tickCount;
                        } else if (groundWalk && local.input.forwardImpulse == 0 && local.input.leftImpulse == 0
                            && lastReverseInputTick != Integer.MIN_VALUE && player.tickCount >= lastReverseInputTick
                            && player.tickCount - lastReverseInputTick <= 7) {
                            // Start the model's reverse-leg to idle blend on key release, even while
                            // walkAnimation and the interpolated displacement still report motion.
                            animationName = AnimationRegister.IDLE;
                        }
                    }

                    // 先判断拔刀剑动画
                    PlayState slashBladeAnimation =
                        SlashBladeCompat.playMainAnimation(player, event, animationName, loopType);
                    if (slashBladeAnimation != null) {
                        return slashBladeAnimation;
                    }

                    // 再判断 tacz 动画
                    if (TACZCompat.gunMain(player)) {
                        if (gunLoco.available(event)) {
                            gunLoco.sample(event.getEntityTickCount(), player,
                                event.getAnimatableEntity().isLocalPlayer());
                            gunLoco.tick().aiming = TACZCompat.isAiming(player);
                            // TACZ's sprint hold clip (hold_mainhand, after this controller) follows the legs' loop.
                            LocoFollow.set(event.getAnimatableEntity(), gunLoco);
                            return gunLoco.play(event, animationName, loopType);
                        }
                        return TACZCompat.playGunMainAnimation(player, event, animationName, loopType);
                    }
                    // 在判断卓越前线的动画
                    PlayState gunMainAnimation =
                        SWarfareCompat.playGunMainAnimation(player, event, animationName, loopType);
                    if (gunMainAnimation != null) {
                        return gunMainAnimation;
                    }
                    if (loco.available(event)) {
                        loco.sample(event.getEntityTickCount(), player, event.getAnimatableEntity().isLocalPlayer());
                        return loco.play(event, animationName, loopType);
                    }
                    return playAnimation(event, animationName, loopType);
                }
            }
        }
        return PlayState.STOP;
    }
}
