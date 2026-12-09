package com.elfmcys.ysm.client.compat.tlm;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;

import com.elfmcys.ysm.YesSteveModel;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.attachment.IAttachmentHolder;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;
import org.jetbrains.annotations.Nullable;

/**
 * 女仆的客户端动画附件（每个 {@link EntityMaid} 一份 {@link TlmMaidEntity}）。移植自 lhx28 的 ysm3_fix_1.21.1。
 *
 * <p>
 * 语义与 {@code ClientLazyCapabilityProvider} 一致：默认值在首次 {@code getData} 时用 holder（女仆实体）懒构造，
 * 不设 serializer/sync（客户端数据全部来自 TLM 的 synched data 或实体自身状态），不落盘。
 *
 * <p>
 * 注册时机：mod 构造器（{@code YesSteveModel}）里、注册表事件之前；调用方先过 {@link TlmCompat#isModPresent()}，
 * 所以没有 TLM 时本类不会被加载，也不会注册任何附件（无 TLM 零副作用）。
 */
public final class TlmMaidAttachment {
    private static final DeferredRegister<AttachmentType<?>> ATTACHMENTS =
        DeferredRegister.create(NeoForgeRegistries.Keys.ATTACHMENT_TYPES, YesSteveModel.MOD_ID);

    public static final DeferredHolder<AttachmentType<?>, AttachmentType<TlmMaidEntity>> MAID =
        ATTACHMENTS.register("tlm_maid",
            () -> AttachmentType.<TlmMaidEntity>builder(holder -> new TlmMaidEntity(asMaid(holder))).build());

    private TlmMaidAttachment() {}

    static void register(IEventBus modEventBus) {
        ATTACHMENTS.register(modEventBus);
    }

    /** 注册表事件之后（客户端 setup 时）恒为 true；{@link TlmBootstrap#install()} 依赖该检查。 */
    static boolean isRegistered() {
        return MAID.isBound();
    }

    /** 取女仆的 YSM 动画适配器；只允许客户端主线程调用（animatable 会把构造线程记成生命周期主线程）。 */
    static TlmMaidEntity get(EntityMaid maid) {
        return maid.getData(MAID);
    }

    /** 换一份新的适配器（旧的已 retire 时用：TLM 缓存的预览女仆副本可能在 retire 之后再次被渲染）。 */
    static TlmMaidEntity replace(EntityMaid maid) {
        var next = new TlmMaidEntity(maid);
        maid.setData(MAID, next);
        return next;
    }

    /** 只读取已存在的附件，绝不懒构造（实体离场时的 retire 用）。 */
    static @Nullable TlmMaidEntity getExisting(EntityMaid maid) {
        return isRegistered() && maid.hasData(MAID) ? maid.getData(MAID) : null;
    }

    private static EntityMaid asMaid(IAttachmentHolder holder) {
        if (holder instanceof EntityMaid maid) {
            return maid;
        }
        throw new IllegalArgumentException("tlm_maid attachment requires an EntityMaid holder: " + holder);
    }
}
