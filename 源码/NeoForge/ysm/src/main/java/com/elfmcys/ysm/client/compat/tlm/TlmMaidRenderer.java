package com.elfmcys.ysm.client.compat.tlm;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.GeoLayerRenderer;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntity;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntityRenderer;
import com.github.tartaricacid.touhoulittlemaid.init.InitEntities;

import java.util.List;
import java.util.Set;

import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.geckolib3.geo.GeoReplacedEntityRenderer;
import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;

/**
 * TLM 女仆的 YSM 渲染适配器：TLM 的 {@code EntityMaidRenderer} 在 {@code maid.isYsmModel()} 时把整帧渲染交给本类，
 * 本类再把渲染转交给 YSM 的 {@link GeoReplacedEntityRenderer} 管线。移植自 lhx28 的 ysm3_fix_1.21.1。
 *
 * <p>
 * 关键点：
 * <ul>
 * <li>{@link #getGeoEntity}：TLM 每帧调用一次（随后 {@code setYsmModel/updateRoamingVars}），返回附件里的
 * {@link TlmMaidEntity}；TLM 会直接解引用返回值。</li>
 * <li>{@link #addGeoLayerRenderer}：TLM 在自己的 {@code EntityMaidRenderer} 构造时把 5 个 GeckoLayer 的 copy 交进来
 * （持有物/头盔/背包/背挂/旗帜），在 {@link #renderLayer} 里按 TLM 的 10 参签名回调。</li>
 * <li>{@link #setupRotations}：TLM 的 YSM 分支不会走 TLM 自己的 {@code EntityMaidRenderer.setupRotations}（抱起/坐姿
 * 偏移），所以偏移在这里补（数值取自 2.6.5）。</li>
 * <li>{@link #getTextureLocation}：基类抽象方法，只用作兜底（渲染链用 {@code GeoRenderData.texture}）。</li>
 * </ul>
 */
@SuppressWarnings({ "rawtypes", "unchecked" })
public final class TlmMaidRenderer extends GeoReplacedEntityRenderer<EntityMaid, TlmMaidEntity>
    implements IGeoEntityRenderer<EntityMaid> {
    /**
     * 女仆骑乘这些“身体型”载具时需要整体下移 0.5（2.6.5 常量：MINECART/BOAT/BROOM）。BROOM 的 EntityType 来自
     * TLM 的 DeferredRegister，此时已绑定；仍做兜底避免类初始化期硬崩。
     */
    private static final Set<EntityType<?>> TLM_BODY_TYPES = tlmBodyTypes();

    private static Set<EntityType<?>> tlmBodyTypes() {
        try {
            return Set.of(EntityType.MINECART, EntityType.BOAT, InitEntities.BROOM.get());
        } catch (RuntimeException unavailable) {
            return Set.of(EntityType.MINECART, EntityType.BOAT);
        }
    }

    /** TLM 复制过来的 GeckoLayer（顺序与 TLM 的 GeckoEntityMaidRenderer 一致）。 */
    private final List<GeoLayerRenderer<?, ?>> tlmLayers = new ObjectArrayList<>();

    public TlmMaidRenderer(EntityRendererProvider.Context context) {
        // 不加 YSM 自己的玩家 layer：女仆的手持物/头饰/背包全部由 TLM 的 GeoLayer 负责，见 renderLayer。
        super(context);
    }

    @Override
    public IGeoEntity getGeoEntity(EntityMaid maid) {
        return TlmMaidEntity.of(maid);
    }

    @Override
    public void addGeoLayerRenderer(GeoLayerRenderer<?, ?> layerRenderer) {
        if (layerRenderer != null) {
            tlmLayers.add(layerRenderer);
        }
    }

    @Override
    public void geoRender(EntityMaid maid, float entityYaw, float partialTick, PoseStack poseStack,
        MultiBufferSource bufferSource, int packedLight) {
        var animatable = TlmMaidEntity.of(maid);
        if (animatable == null || animatable.isRetired()) {
            return;
        }
        animatable.noteRendered();
        if (animatable.isWorldTwinCopy()) {
            // HUD 预览副本（世界里有同 UUID 的女仆本体）：不装模型也不画，见 TlmMaidEntity#worldTwinCopy。
            return;
        }
        // 同玩家渲染入口：先登记“本帧要画”（模型获取按可见优先），update() 内部会合并异步更新并安装就绪的模型。
        animatable.noteDrawRequested();
        renderAnimatableEntity(animatable, entityYaw, partialTick, poseStack, bufferSource, packedLight);
    }

    @Override
    protected void setupRotations(EntityMaid maid, PoseStack poseStack, float ageInTicks, float rotationYaw,
        float partialTicks, float scale) {
        super.setupRotations(maid, poseStack, ageInTicks, rotationYaw, partialTicks, scale);
        var vehicle = maid.getVehicle();
        if (maid.isMaidInSittingPose()) {
            poseStack.translate(0, -0.5, 0);
        } else if (vehicle instanceof Player) {
            // 玩家抱起女仆：TLM 原生渲染器在 setupRotations 里用这组偏移，YSM 分支必须复刻。
            poseStack.translate(-0.05, 0.19, 0.24);
        } else if (vehicle != null && TLM_BODY_TYPES.contains(vehicle.getType())) {
            poseStack.translate(0, -0.5, 0);
        }
    }

    @Override
    protected void renderLayer(PoseStack poseStack, MultiBufferSource buffer, TlmMaidEntity animatable,
        GeoRenderData renderData, int packedLight, int overlay) {
        super.renderLayer(poseStack, buffer, animatable, renderData, packedLight, overlay);
        if (tlmLayers.isEmpty() || renderData.animationData == null) {
            return;
        }
        var animation = renderData.animationData;
        for (var layer : tlmLayers) {
            // TLM 的 GeoLayerRenderer<T, R> 被 copy(this) 绑到 IGeoEntityRenderer<Mob>；按擦除签名
            // render(..., Entity, ...) 传 EntityMaid 是安全的（EntityMaid extends Mob）。
            ((GeoLayerRenderer)layer).render(poseStack, buffer, packedLight, animatable.getEntity(),
                animation.limbSwing, animation.limbSwingAmount, renderData.partialTicks, animation.lerpedAge,
                animation.netHeadYaw, animation.headPitch);
        }
    }

    @Override
    public ResourceLocation getTextureLocation(EntityMaid maid) {
        var animatable = TlmMaidEntity.of(maid);
        if (animatable != null) {
            try {
                if (animatable.hasInstalledModel()) {
                    return animatable.getTextureLocation();
                }
            } catch (RuntimeException ignored) {
                // 生命周期边界（安装窗口/已 retire）：回退到 missing 贴图，避免渲染链 NPE。
            }
        }
        return MissingTextureAtlasSprite.getLocation();
    }
}
