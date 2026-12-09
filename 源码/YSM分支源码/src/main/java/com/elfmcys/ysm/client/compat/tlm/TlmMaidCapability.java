package com.elfmcys.ysm.client.compat.tlm;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;

import com.elfmcys.ysm.YesSteveModel;

import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.CapabilityManager;
import net.minecraftforge.common.capabilities.CapabilityToken;
import net.minecraftforge.common.capabilities.ICapabilityProvider;
import net.minecraftforge.common.capabilities.RegisterCapabilitiesEvent;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.event.AttachCapabilitiesEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 女仆的客户端动画 capability（每个客户端 {@link EntityMaid} 一份 {@link TlmMaidEntity}）。1.20.1 Forge 版，对应
 * 1.21.1 的 NeoForge 附件 {@code TlmMaidAttachment}；移植自 lhx28 的 ysm3_fix_1.21.1。
 *
 * <p>
 * 与 {@code VehicleAnimatableCapabilityProvider} 一样：只挂在客户端世界的女仆上（{@code AttachCapabilitiesEvent}），
 * {@link TlmMaidEntity} 在首次 {@link #get} 时懒构造，不序列化、不同步（数据全部来自 TLM 的 synched data 或实体自身）。
 *
 * <p>
 * 注册时机：mod 构造器（{@code YesSteveModel}）里；调用方先过 {@link TlmCompat#isModPresent()} 且只在客户端，所以没有
 * TLM 时本类不会被加载，也不会注册任何监听（无 TLM 零副作用）。
 */
public final class TlmMaidCapability implements ICapabilityProvider {
    private static final Capability<TlmMaidCapability> CAP = CapabilityManager.get(new CapabilityToken<>() {});
    private static final ResourceLocation ID = new ResourceLocation(YesSteveModel.MOD_ID, "tlm_maid");

    private final EntityMaid maid;
    private final LazyOptional<TlmMaidCapability> self = LazyOptional.of(() -> this);
    private @Nullable TlmMaidEntity animatable;

    private TlmMaidCapability(EntityMaid maid) {
        this.maid = maid;
    }

    static void register(IEventBus modEventBus) {
        modEventBus.addListener(TlmMaidCapability::registerCapability);
        MinecraftForge.EVENT_BUS.addGenericListener(Entity.class, TlmMaidCapability::attach);
    }

    private static void registerCapability(RegisterCapabilitiesEvent event) {
        event.register(TlmMaidCapability.class);
    }

    private static void attach(AttachCapabilitiesEvent<Entity> event) {
        if (event.getObject() instanceof EntityMaid maid && maid.level().isClientSide()
            && !event.getCapabilities().containsKey(ID)) {
            event.addCapability(ID, new TlmMaidCapability(maid));
        }
    }

    /** 注册表阶段（RegisterCapabilitiesEvent）之后恒为 true；{@link TlmBootstrap#install()} 依赖该检查。 */
    static boolean isRegistered() {
        return CAP.isRegistered();
    }

    /**
     * 取女仆的 YSM 动画适配器（懒构造）；只允许客户端主线程调用（animatable 会把构造线程记成生命周期主线程）。女仆没有
     * 本 capability（不是客户端世界的女仆）时返回 {@code null}。
     */
    static @Nullable TlmMaidEntity get(EntityMaid maid) {
        var holder = maid.getCapability(CAP).resolve().orElse(null);
        if (holder == null) {
            return null;
        }
        if (holder.animatable == null) {
            holder.animatable = new TlmMaidEntity(holder.maid);
        }
        return holder.animatable;
    }

    /** 换一份新的适配器（旧的已 retire 时用：TLM 缓存的预览女仆副本可能在 retire 之后再次被渲染）。 */
    static TlmMaidEntity replace(EntityMaid maid) {
        var next = new TlmMaidEntity(maid);
        maid.getCapability(CAP).ifPresent(holder -> holder.animatable = next);
        return next;
    }

    /** 只读取已存在的适配器，绝不懒构造（实体离场时的 retire 用）。 */
    static @Nullable TlmMaidEntity getExisting(EntityMaid maid) {
        var holder = maid.getCapability(CAP).resolve().orElse(null);
        return holder == null ? null : holder.animatable;
    }

    @Override
    public @NotNull <T> LazyOptional<T> getCapability(@NotNull Capability<T> cap, @Nullable Direction side) {
        return CAP.orEmpty(cap, self);
    }
}
