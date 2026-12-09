package com.elfmcys.ysm.client.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.compat.PlayerAnimatorCompat;
import com.elfmcys.ysm.client.compat.conquest.ConquestCompat;
import com.elfmcys.ysm.client.compat.realcamera.RealCameraCompat;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.util.PersonView;
import com.elfmcys.ysm.util.RenderUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Player;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.client.event.RenderPlayerEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;

@EventBusSubscriber(value = Dist.CLIENT)
public class ReplacePlayerRenderEvent {
    @SubscribeEvent
    public static void onRender(RenderPlayerEvent.Pre event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        Player playerRender = event.getEntity();
        LocalPlayer playerSelf = Minecraft.getInstance().player;
        if (playerRender.equals(playerSelf) && ClientConfig.DISABLE_SELF_MODEL.get()) {
            return;
        }
        if (!playerRender.equals(playerSelf) && ClientConfig.DISABLE_OTHER_MODEL.get()) {
            return;
        }
        if (event.getEntity().isSpectator()) {
            return;
        }
        PlayerAnimatableCapabilityProvider.find(playerRender).ifPresent(cap -> {
            if (cap.skipRetiredRender()) {
                event.setCanceled(true);
                return;
            }
            var ctx = RenderUtil.extractRenderContext();
            if (cap.isPresentationAllowed()) {
                // A first-person PlayerAnimator pose hides the model, except while YSM itself poses conquest's downed
                // or revive state (conquest's own PlayerAnimator layer may still ask for the third-person model).
                if (!PersonView.isFirstPersonView(cap, ctx) || RealCameraCompat.isActive()
                    || (ClientConfig.DISABLE_EXTERNAL_FIRST_PERSON_ANIM.get()
                        || !PlayerAnimatorCompat.hasThirdPersonModelAnim(playerSelf)
                        || ConquestCompat.ownsActivePose(playerSelf))) {
                    RegisterEntityRenderersEvent.getPlayerRenderer().renderReplacement(cap, event.getEntity().getYRot(),
                        event.getPartialTick(), event.getPoseStack(), event.getMultiBufferSource(),
                        event.getPackedLight(), () -> event.setCanceled(true));
                }
            }
        });
    }
}
