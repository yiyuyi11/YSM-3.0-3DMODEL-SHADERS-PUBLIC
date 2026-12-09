package com.elfmcys.ysm.client.renderer;

import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.client.entity.FirstPersonArmBinding;
import com.elfmcys.ysm.client.entity.FirstPersonPart;
import com.elfmcys.ysm.event.api.SpecialPlayerRenderEvent;
import com.elfmcys.ysm.geckolib3.core.util.Color;
import com.elfmcys.ysm.geckolib3.geo.CustomTranslucentRenderType;
import com.elfmcys.ysm.geckolib3.geo.ToonRenderTypes;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.client.compat.tacz.TACZCompat;
import com.elfmcys.ysm.client.compat.tacz.TaczGrips;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.HumanoidArm;
import net.neoforged.neoforge.common.NeoForge;

public class CustomFirstPersonArmRenderer {
    private final FirstPersonArmBinding binding;

    public CustomFirstPersonArmRenderer(FirstPersonArmBinding binding) {
        this.binding = binding;
    }

    public boolean render(LocalPlayer player, PlayerAnimatableCapability cap, HumanoidArm arm, PoseStack poseStack,
        MultiBufferSource bufferSource, int packedLight, float partialTick) {
        return render(player, cap, FirstPersonPart.forArm(arm), poseStack, bufferSource, packedLight,
            OverlayTexture.NO_OVERLAY, partialTick);
    }

    public boolean render(LocalPlayer player, PlayerAnimatableCapability cap, FirstPersonPart part, PoseStack poseStack,
        MultiBufferSource bufferSource, int packedLight, int overlay, float partialTick) {
        var owner = binding.pairedArm(player, cap);
        if (owner == null)
            return false;
        var prepared = owner.preparePart(part, partialTick);
        if (prepared == null)
            return false;
        poseStack.pushPose();
        try {
            // An imported humanoid's arm shades like its body: the toon shader, or the pack's lighting with its tint.
            var mesh = part != FirstPersonPart.BACKGROUND && prepared.model().hasMesh();
            if (mesh) {
                placeOnGun(player, part == FirstPersonPart.LEFT_ARM, prepared.model(), poseStack);
            }
            if (part != FirstPersonPart.BACKGROUND) {
                poseStack.translate(part == FirstPersonPart.LEFT_ARM ? 0.25 : -0.25, 1.8, 0);
                poseStack.scale(-1, -1, 1);
            }
            var consumed = owner.renderPart(prepared, () -> {
                var renderEvent = new SpecialPlayerRenderEvent(player, cap, owner.getInstalledModelId());
                if (NeoForge.EVENT_BUS.post(renderEvent).isCanceled())
                    return null;
                if (owner != binding.pairedArm(player, cap) || !owner.canConsume(prepared))
                    return null;
                var texture = renderEvent.getTextureLocationOverride() == null ? owner.getTextureLocation()
                    : renderEvent.getTextureLocationOverride();
                var toon = mesh ? ToonRenderTypes.toon(texture) : null;
                return bufferSource.getBuffer(toon != null ? toon : CustomTranslucentRenderType.create(texture));
            }, poseStack.last(), packedLight, overlay, (mesh ? ToonRenderTypes.tint() : Color.WHITE).getColor());
            if (consumed && part != FirstPersonPart.BACKGROUND) {
                owner.countRender();
            }
            return consumed;
        } finally {
            poseStack.popPose();
        }
    }

    /**
     * On a TACZ gun with a fitted grip, moves an imported humanoid's arm from the block arm's placement onto the gun
     * ({@link TaczGrips#place}); the arm animation turns the wrist to match.
     */
    private static void placeOnGun(LocalPlayer player, boolean left, GeoModel model, PoseStack poseStack) {
        var grip = TACZCompat.heldGrip(player);
        if (grip == null) {
            return;
        }
        var side = left ? "Left" : "Right";
        GeoBone wrist = null;
        GeoBone palm = null;
        for (var bone : model.sortedBones()) {
            if (bone.name().equals(side + "Hand")) {
                wrist = bone;
            } else if (bone.name().equals(side + "HandLocator")) {
                palm = bone;
            }
        }
        if (wrist != null && palm != null) {
            TaczGrips.place(poseStack, grip.hand(left), left, wrist.pivot(), palm.pivot());
        }
    }
}
