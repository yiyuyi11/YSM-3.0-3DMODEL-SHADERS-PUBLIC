package com.elfmcys.ysm.client.compat.tlm;

import com.github.tartaricacid.touhoulittlemaid.api.entity.IMaid;
import com.github.tartaricacid.touhoulittlemaid.client.resource.pojo.MaidModelInfo;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntity;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.animated.ILocationModel;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import it.unimi.dsi.fastutil.objects.Object2FloatOpenHashMap;
import dev.semaweave.RoamingPayload;
import dev.semaweave.RoamingRole;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.compat.tlm.animation.TlmMaidControllerCollection;
import com.elfmcys.ysm.client.entity.CustomHumanoidEntity;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.geckolib3.core.manager.AnimationData;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.service.ClientModelService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.LivingEntity;
import org.jetbrains.annotations.Nullable;

/**
 * 女仆（{@link EntityMaid}）的 YSM 模型驱动实体：YSM 渲染管线的输入，同时实现 TLM 的 {@link IGeoEntity} 契约。
 * 移植自 lhx28 的 ysm3_fix_1.21.1（去掉了它独有的 legacy 变体兜底；生命周期按本分支的 world animatable 处理）。
 *
 * <p>
 * 数据流：TLM 的 {@code EntityMaidRenderer.render} 判定 {@code maid.isYsmModel()} 后每帧调用
 * {@link #setYsmModel(String, String)}（必须幂等）与 {@link #updateRoamingVars}，然后走
 * {@link TlmMaidRenderer#geoRender}；TLM 的 5 个 layer 通过 {@link #getGeoModel()} 拿到 {@link TlmLocationModel}
 * 摆放手持物/头饰/背包。
 *
 * <p>
 * 模型选择：{@code YsmModelId/YsmModelTexture} 是 TLM synched data 里的目录显示路径（远端服务器发布的模型在客户端
 * 目录同步后 {@link ClientModelService#resolvePath(String)} 才能解析）。{@code applied*} 缓存“已成功下发的请求”避免
 * 重复重装；解析失败时限流重试，等目录就绪后自动生效。
 *
 * <p>
 * 生命周期：与载具/投射物 animatable 相同，选模型前 {@code joinWorld()}；女仆离场或长时间不再以 YSM 渲染时由
 * {@link TlmEvents} retire。TLM 渲染的女仆副本（雕像、手办：不在世界实体表里）各有自己的适配器，不发粒子/音效，
 * 闲置后同样 retire（retire 之后再被渲染时换一份新的，见 {@link #of}）；世界里有同 UUID 女仆的副本（HUD 预览）
 * 不装模型也不画。
 */
public final class TlmMaidEntity extends CustomHumanoidEntity<EntityMaid> implements IGeoEntity {
    private static final AtomicBoolean OFF_THREAD_REPORTED = new AtomicBoolean();
    private static final AtomicBoolean PREVIEW_REPORTED = new AtomicBoolean();

    /**
     * 目录里暂时解析不到模型路径时（远端模型还没同步、初次扫描还没提交），{@link #setYsmModel} 会被 TLM 每帧调用；
     * 每次解析都会对整张 catalog 做一次查找。这里把重试限流到 2 次/秒。
     */
    private static final long RESOLVE_RETRY_INTERVAL_NANOS = 500_000_000L;

    private final TlmLocationModel geoModel = new TlmLocationModel(this);
    /** 女仆在不在世界实体表里（构造时判定一次：副本的 id 不会被世界登记）。 */
    private final boolean worldEntity;
    /**
     * 不在世界里、但世界里有同 UUID 女仆的副本（HUD 预览：TOP 之类每帧 new 一个）。它不装模型也不画：每帧一份新
     * animatable 只会白白排队安装；女仆本体照常渲染。
     */
    private final boolean worldTwinCopy;
    /** TLM layer 会无条件调用 {@code getMaidInfo().isShowCustomHead()/isShowBackpack()}，必须非 null。 */
    private MaidModelInfo maidInfo = new MaidModelInfo();

    private String pendingPath;
    private String pendingTexture;
    private String appliedPath;
    private String appliedTexture;
    private boolean unresolvedReported;
    /** {@link System#nanoTime()} before which an unresolved model path is not looked up in the catalog again. */
    private long nextResolveAttemptNanos;
    /** {@link System#nanoTime()} of the last {@link TlmMaidRenderer#geoRender}; {@link TlmEvents} retires idle ones. */
    private volatile long lastRenderNanos = System.nanoTime();
    private volatile boolean retired;

    /**
     * TLM 服务端同步来的 roaming 变量快照（{@code SyncYsmMaidDataPackage → UpdateRemoteStructEvent} 的同一份
     * {@code EntityMaid.roamingVars}）。TLM 每帧在渲染前把实体字段传进来，这里必须复制：那个 map 是实体可变字段。
     */
    private Object2FloatOpenHashMap<String> tlmRoamingVars = new Object2FloatOpenHashMap<>();
    private boolean tlmRoamingDirty;
    private boolean tlmRoamingReported;

    TlmMaidEntity(EntityMaid maid) {
        super(maid, true);
        this.worldEntity = maid.level().getEntity(maid.getId()) == maid;
        this.worldTwinCopy = !worldEntity && hasWorldTwin(maid);
        TlmEvents.track(this);
    }

    private static boolean hasWorldTwin(EntityMaid maid) {
        if (!(maid.level() instanceof ClientLevel level)) {
            return false;
        }
        var uuid = maid.getUUID();
        for (var entity : level.entitiesForRendering()) {
            if (entity != maid && entity instanceof EntityMaid && uuid.equals(entity.getUUID())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 取（或懒构造）女仆的适配器。只允许客户端主线程：animatable 会把构造线程记成生命周期主线程。已 retire 的
     * （TLM 缓存的副本闲置后又被渲染）换一份新的。不是客户端世界的女仆（没有 capability）时返回 {@code null}。
     */
    public static @Nullable TlmMaidEntity of(EntityMaid maid) {
        if (!Minecraft.getInstance().isSameThread()) {
            if (OFF_THREAD_REPORTED.compareAndSet(false, true)) {
                YesSteveModel.LOGGER.warn(
                    "[YSM/TLM] TlmMaidEntity requested from thread '{}' instead of the client main thread; "
                        + "returning null without creating the lazy capability instance. The first occurrence carries "
                        + "a stack trace.",
                    Thread.currentThread().getName(),
                    new IllegalStateException("TLM maid animatable accessed off the main thread"));
            }
            return null;
        }
        if (!TlmMaidCapability.isRegistered()) {
            return null;
        }
        var animatable = TlmMaidCapability.get(maid);
        if (animatable == null) {
            return null;
        }
        return animatable.retired && !maid.isRemoved() ? TlmMaidCapability.replace(maid) : animatable;
    }

    // ============================================================================
    // IGeoEntity：TLM 女仆渲染契约
    // ============================================================================

    @Override
    public IMaid getMaid() {
        return getEntity();
    }

    @Override
    public MaidModelInfo getMaidInfo() {
        return maidInfo;
    }

    @Override
    public void setMaidInfo(MaidModelInfo info) {
        if (info != null) {
            this.maidInfo = info;
        }
    }

    @Override
    public ILocationModel getGeoModel() {
        // 不能返回 null：TLM 的 GeckoLayerMaidHeld/Backpack/BipedHead 等 layer 对 null 的防护不一致。
        return geoModel;
    }

    @Override
    public void setYsmModel(String modelId, String texture) {
        if (retired || worldTwinCopy) {
            return;
        }
        String path = modelId == null ? "" : modelId;
        String tex = texture == null ? "" : texture;
        if (Objects.equals(path, appliedPath) && Objects.equals(tex, appliedTexture)) {
            return;
        }
        if (!Objects.equals(path, pendingPath) || !Objects.equals(tex, pendingTexture)) {
            pendingPath = path;
            pendingTexture = tex;
            unresolvedReported = false;
            nextResolveAttemptNanos = 0L;
            if (worldEntity) {
                YesSteveModel.LOGGER.debug("[YSM/TLM] maid {} requests YSM model path='{}' texture='{}'",
                    getEntity().getId(), path, tex);
            } else if (PREVIEW_REPORTED.compareAndSet(false, true)) {
                YesSteveModel.LOGGER.debug("[YSM/TLM] maid copy uuid={} (statue/garage kit/HUD preview, not in the "
                    + "level) requests a YSM model; further copies are not logged", getEntity().getUUID());
            }
        }
        try {
            joinWorld();
            if (path.isEmpty()) {
                // TLM 侧 YsmModelId 为空（例如 NBT 只写了 IsYsmModel）：退回 YSM 内置默认模型。
                requestBuiltinDefault();
                appliedPath = path;
                appliedTexture = tex;
                return;
            }
            long now = System.nanoTime();
            if (now < nextResolveAttemptNanos) {
                return;
            }
            var resolved = ClientModelService.instance().resolvePath(path);
            if (resolved.isEmpty()) {
                nextResolveAttemptNanos = now + RESOLVE_RETRY_INTERVAL_NANOS;
                if (!unresolvedReported) {
                    unresolvedReported = true;
                    YesSteveModel.LOGGER.warn("[YSM/TLM] maid {} model path '{}' is not resolvable in the client "
                        + "catalog (yet); will retry until it appears", getEntity().getId(), path);
                }
                return;
            }
            nextResolveAttemptNanos = 0L;
            updatePublishedModelAndTexture(resolved.get(), tex);
            appliedPath = path;
            appliedTexture = tex;
        } catch (RuntimeException e) {
            YesSteveModel.LOGGER.warn("[YSM/TLM] failed to apply YSM model path='{}' texture='{}' to maid {}", path,
                tex, getEntity().getId(), e);
        }
    }

    /**
     * TLM 的 roaming 变量（String→float）。YSM 的 roaming 通道由模型元数据声明字段名（{@code roaming_fields}），这里把
     * TLM 同步来的“名字→值”映射到本模型声明的字段 id 上，再灌进 expression host：模型已安装时立即应用，否则只记脏标记，
     * 等下一次安装提交时（{@link #prepareRoleInstallation}）初始化。女仆的 roaming 角色恒为 CONSUMER。
     */
    @Override
    public void updateRoamingVars(Object2FloatOpenHashMap<String> roamingVars) {
        if (roamingVars == null || retired) {
            return;
        }
        // 每帧调用：只在内容变化时复制/应用（fastutil 的 equals 是内容比较）。
        if (roamingVars.equals(this.tlmRoamingVars)) {
            return;
        }
        this.tlmRoamingVars = new Object2FloatOpenHashMap<>(roamingVars);
        this.tlmRoamingDirty = true;
        applyTlmRoamingVars();
    }

    /** 把 {@link #tlmRoamingVars} 应用到当前 expression host 的 roaming 状态（安装成功后调用）。 */
    private void applyTlmRoamingVars() {
        if (!tlmRoamingDirty) {
            return;
        }
        try {
            var state = getExpressionRuntime().roamingState().orElse(null);
            if (state == null) {
                // 模型还没安装：保留脏标记，安装提交时由 prepareRoleInstallation 初始化。
                return;
            }
            if (state.role() != RoamingRole.CONSUMER) {
                tlmRoamingDirty = false;
                return;
            }
            var payload = roamingPayload(state.fieldNames(), tlmRoamingVars);
            if (payload.fields().length == 0) {
                // 模型没有声明任何匹配的 roaming 字段（绝大多数旧模型）：视为已消费，避免每帧重试。
                tlmRoamingDirty = false;
                return;
            }
            getExpressionRuntime().applyRoamingFull(payload);
            tlmRoamingDirty = false;
            if (!tlmRoamingReported) {
                tlmRoamingReported = true;
                YesSteveModel.LOGGER.debug("[YSM/TLM] maid {} applied {} TLM roaming variables to the expression host",
                    getEntity().getId(), payload.fields().length);
            }
        } catch (RuntimeException failure) {
            if (!tlmRoamingReported) {
                tlmRoamingReported = true;
                YesSteveModel.LOGGER.warn("[YSM/TLM] maid {} failed to apply TLM roaming variables",
                    getEntity().getId(), failure);
            }
        }
    }

    /**
     * 模型安装提交前：把已收到的 TLM roaming 快照作为该模型 roaming 状态的初值（consumer 的标准初始化路径，同玩家/
     * 载具）。每次安装都要初始化（换模型后新状态从 0 开始）；空 map 也初始化（所有声明字段回 +0，与玩家的空基线一致）。
     */
    @Override
    protected @Nullable Runnable prepareRoleInstallation(ModelRenderTarget target,
        EntityExpressionRuntime.PreparedInstallation prepared) {
        var base = super.prepareRoleInstallation(target, prepared);
        var fields = prepared.installation().roamingFields();
        prepared.initializeRoaming(roamingPayload(fields, tlmRoamingVars));
        return () -> {
            if (base != null) {
                base.run();
            }
            tlmRoamingDirty = false;
        };
    }

    private static RoamingPayload roamingPayload(List<String> fields, Object2FloatOpenHashMap<String> values) {
        var ids = new short[values.size()];
        var numbers = new float[values.size()];
        int count = 0;
        for (var entry : values.object2FloatEntrySet()) {
            int index = fields.indexOf(entry.getKey());
            float value = entry.getFloatValue();
            if (index < 0 || !Float.isFinite(value)) {
                continue;
            }
            ids[count] = (short)index;
            numbers[count] = value;
            count++;
        }
        return count == ids.length ? new RoamingPayload(ids, numbers)
            : new RoamingPayload(Arrays.copyOf(ids, count), Arrays.copyOf(numbers, count));
    }

    // ============================================================================
    // AnimatableEntity / CustomHumanoidEntity 钩子
    // ============================================================================

    /**
     * 女仆专用 controller 集合：2.6.5 的女仆集合是“完整玩家集合 + maid 专属部分”，见
     * {@link TlmMaidControllerCollection}。安装期调用一次，不是每帧。
     */
    @Override
    protected void prepareAnimationControllers(ModelRenderTarget target, AnimationData animations) {
        var resources = target.playerResources();
        if (resources == null) {
            // 女仆只会请求 player 渲染目标；防御性兜底，避免非 player target 时 NPE。
            return;
        }
        TlmMaidControllerCollection.build(resources).accept(this, animations);
    }

    /**
     * 模型表达式主体类型。不能返回 {@code EntityMaid.class}：{@code ClientModelRenderTargetManager.subjectBinding} 只接受
     * {@code null/LivingEntity/AbstractClientPlayer/CustomGuiPlayerEntity.FakePlayer}。{@link LivingEntity} 走通用
     * （非玩家）表达式绑定；女仆不是玩家，不会被误 cast。
     */
    @Override
    protected Class<?> resourceSubjectType() {
        return LivingEntity.class;
    }

    /** 雕像/手办/HUD 预览副本不在世界里：粒子/音效只给世界里的女仆发，否则会喷到世界原点附近。 */
    @Override
    protected boolean allowEmitting() {
        return worldEntity;
    }

    @Override
    protected void onEntityRetired() {
        retired = true;
        super.onEntityRetired();
    }

    boolean isWorldEntity() {
        return worldEntity;
    }

    boolean isWorldTwinCopy() {
        return worldTwinCopy;
    }

    boolean isRetired() {
        return retired;
    }

    void noteRendered() {
        lastRenderNanos = System.nanoTime();
    }

    long lastRenderNanos() {
        return lastRenderNanos;
    }
}
