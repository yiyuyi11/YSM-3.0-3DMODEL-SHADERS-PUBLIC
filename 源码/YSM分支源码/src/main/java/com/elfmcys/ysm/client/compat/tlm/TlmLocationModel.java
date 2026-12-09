package com.elfmcys.ysm.client.compat.tlm;

import com.github.tartaricacid.touhoulittlemaid.geckolib3.core.processor.ILocationBone;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.animated.ILocationModel;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import com.elfmcys.ysm.client.model.locator.PlayerLocator;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoLocator;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.util.StringPool;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

/**
 * 3.0 玩家模型的 locator 组（{@link PlayerLocator}：Head/LeftHandLocator/RightHandLocator/LeftWaistLocator/
 * RightWaistLocator/BackpackLocator/PistolLocator/RifleLocator）→ TLM {@link ILocationModel} 适配。
 * 移植自 lhx28 的 ysm3_fix_1.21.1（原样）。
 *
 * <p>
 * TLM 的 5 个 GeoLayer 通过 {@code IGeoEntity.getGeoModel()} 拿到本对象，再用
 * {@code RenderUtils.prepMatrixForLocator} 沿着 locator 层级摆放手持物、头饰、背包、旗帜等。
 * <b>绝不能返回 null</b>（部分 layer 对 null 防护不一致）；模型未装/未加载时所有槽位返回空表即可。
 *
 * <p>
 * 返回的是<b>从根到 locator 的完整父链</b>（与 TLM 自己 {@code AnimatedGeoModel.getLocatorHierarchy} 同义）：
 * {@code prepMatrixForLocator} 只对 {@code list[size-1]} 拿 pivot 当挂点，对前面的每个元素逐个应用
 * {@code prepMatrixForBone}（父级 position/pivot/rotation/scale）。3.0 的 native 骨骼姿态把祖先累积在 locator 的
 * 矩阵里，但 TLM 拿到的是<b>局部</b>旋转/位移/缩放（{@link TlmLocationBone} 直接转发 3.0 的约定：旋转弧度且 x/y
 * 取负、pivot 1/16 格且 x 取负，与 TLM {@code GeoBuilder} 完全一致），因此必须自己把父链补全；只传 locator 单骨会让
 * 父级变换全部丢失，手持物/头饰不跟手（物品停在模型根部、姿态不随手臂旋转）。
 *
 * <p>
 * 缓存：链里的 {@code AnimatedGeoBone} 在同一个 {@code AnimatedGeoModel} 内身份稳定，因此按
 * {@link GeoLocator} 缓存 {@link TlmLocationBone} 包装列表；换模型（{@code AnimatedGeoModel} 实例变化）时整体失效。
 * {@code extraLeftHandBones/extraRightHandBones}（多手模型）3.0 的 locator 组没有分组信息（同类型 locator 全在一个
 * 组里），保持接口默认的空表，避免把同一物品重复挂到多只手上。
 */
public final class TlmLocationModel implements ILocationModel {
    private final TlmMaidEntity entity;
    private final Map<GeoLocator, List<TlmLocationBone>> cache = new IdentityHashMap<>();
    private AnimatedGeoModel cachedModel;

    public TlmLocationModel(TlmMaidEntity entity) {
        this.entity = entity;
    }

    @Override
    public List<? extends ILocationBone> headBones() {
        return bones(PlayerLocator.get().head);
    }

    @Override
    public List<? extends ILocationBone> leftHandBones() {
        return bones(PlayerLocator.get().leftHand);
    }

    @Override
    public List<? extends ILocationBone> rightHandBones() {
        return bones(PlayerLocator.get().rightHand);
    }

    @Override
    public List<? extends ILocationBone> leftWaistBones() {
        return bones(PlayerLocator.get().leftWaist);
    }

    @Override
    public List<? extends ILocationBone> rightWaistBones() {
        return bones(PlayerLocator.get().rightWaist);
    }

    @Override
    public List<? extends ILocationBone> backpackBones() {
        return bones(PlayerLocator.get().backpack);
    }

    @Override
    public List<? extends ILocationBone> tacPistolBones() {
        return bones(PlayerLocator.get().pistol);
    }

    @Override
    public List<? extends ILocationBone> tacRifleBones() {
        return bones(PlayerLocator.get().rifle);
    }

    private List<TlmLocationBone> bones(GeoLocator locator) {
        AnimatedGeoModel model;
        try {
            model = entity.getLoadedGeoModel();
        } catch (RuntimeException notInstalled) {
            // 安装窗口/生命周期边界：当作“当前无模型”，layer 会因空表提前返回。
            return List.of();
        }
        if (model == null) {
            return List.of();
        }
        if (model != cachedModel) {
            cachedModel = model;
            cache.clear();
        }
        return cache.computeIfAbsent(locator, key -> wrap(model, key));
    }

    private static List<TlmLocationBone> wrap(AnimatedGeoModel model, GeoLocator locator) {
        try {
            // locatorGroup 在 locator 类型不匹配（例如把非玩家模型塞给女仆）时会抛 IllegalArgumentException。
            if (model.getModel().locatorType() != locator.type()) {
                return List.of();
            }
            var group = model.locatorGroup(locator);
            if (group.isEmpty()) {
                return List.of();
            }
            // 每个 locator 槽位给一条 根→locator 的父链（TLM 的 prepMatrixForLocator 就是这么用的）；同一 locator
            // 名字重复出现时取第一个，避免把同一件物品重复挂到多只手上。
            return hierarchy(model, group.get(0));
        } catch (RuntimeException incompatibleModel) {
            return List.of();
        }
    }

    /** The root-to-{@code locator} bone chain, in the order TLM's {@code prepMatrixForLocator} walks it. */
    private static List<TlmLocationBone> hierarchy(AnimatedGeoModel model, AnimatedGeoBone locator) {
        var hierarchy = new ObjectArrayList<TlmLocationBone>();
        var boneMap = model.getBoneMap();
        AnimatedGeoBone bone = locator;
        // 属性数组与地图同源；guard 防止损坏的父链成环。
        for (var guard = boneMap.size(); bone != null && guard-- > 0;) {
            hierarchy.add(new TlmLocationBone(bone));
            var parentName = bone.getBoneData().parent();
            if (parentName == null || parentName.isEmpty()) {
                break;
            }
            bone = boneMap.get(StringPool.computeIfAbsent(parentName));
        }
        Collections.reverse(hierarchy);
        return hierarchy;
    }
}
