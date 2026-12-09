package com.elfmcys.ysm.client.compat.tlm;

import com.github.tartaricacid.touhoulittlemaid.compat.ysm.event.OpenYsmMaidScreenEvent;
import com.github.tartaricacid.touhoulittlemaid.compat.ysm.event.UpdateRemoteStructEvent;
import com.github.tartaricacid.touhoulittlemaid.compat.ysm.event.YsmMaidClientTickEvent;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;

import java.lang.ref.WeakReference;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.compat.tlm.gui.TlmMaidModelScreen;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

/**
 * 3 个 TLM 契约事件、女仆离场清理与闲置 retire 的监听。全部在 {@code MinecraftForge.EVENT_BUS}（游戏总线，由
 * {@link TlmBootstrap#install()} 注册）。移植自 lhx28 的 ysm3_fix_1.21.1，加了闲置 retire（见 {@link #sweep()}）。
 *
 * <ul>
 * <li>{@link OpenYsmMaidScreenEvent}：TLM 女仆 GUI 的“YSM 皮肤”按钮，打开 {@link TlmMaidModelScreen}（选中后由该界面
 * 发 TLM 的 {@code YsmMaidModelMessage}，服务端校验由 TLM 完成）。</li>
 * <li>{@link YsmMaidClientTickEvent}：2.6.5 是空实现，保持空实现。</li>
 * <li>{@link UpdateRemoteStructEvent}：TLM clientbound {@code SyncYsmMaidDataMessage} 的处理结果；roaming 变量由每帧
 * 的 {@code TlmMaidEntity#updateRoamingVars} 消费（轮盘逻辑不实现）。</li>
 * </ul>
 */
public final class TlmEvents {
    /** 不在世界里的女仆副本（雕像/手办/HUD 预览）超过这么久没被渲染就 retire。 */
    private static final long COPY_IDLE_NANOS = 2_000_000_000L;
    /** 世界里的女仆不再以 YSM 模型渲染（换回 TLM 模型）超过这么久就 retire；再换回 YSM 时重建。 */
    private static final long WORLD_IDLE_NANOS = 10_000_000_000L;
    private static final int SWEEP_INTERVAL_TICKS = 10;
    /** 主线程独占：{@link TlmMaidEntity} 构造时登记（弱引用，不延长实体寿命）。 */
    private static final ReferenceArrayList<WeakReference<TlmMaidEntity>> TRACKED = new ReferenceArrayList<>();

    private int ticks;

    static void track(TlmMaidEntity animatable) {
        TRACKED.add(new WeakReference<>(animatable));
    }

    /**
     * 打开女仆的 YSM 模型选择界面。不校验附件是否存在：TLM 对所有女仆都显示该按钮（首次给女仆换 YSM 模型时附件尚未
     * 创建），真正是否可改由 TLM 服务端包校验。
     */
    @SubscribeEvent
    public void onOpenYsmMaidScreen(OpenYsmMaidScreenEvent event) {
        var maid = event.getMaid();
        if (maid == null || maid.isRemoved()) {
            return;
        }
        YesSteveModel.LOGGER.debug("[YSM/TLM] maid {} requested the YSM model screen", maid.getId());
        var minecraft = Minecraft.getInstance();
        if (minecraft.isSameThread()) {
            minecraft.setScreen(new TlmMaidModelScreen(maid));
        } else {
            minecraft.execute(() -> minecraft.setScreen(new TlmMaidModelScreen(maid)));
        }
    }

    @SubscribeEvent
    public void onMaidClientTick(YsmMaidClientTickEvent event) {
        // no-op（与 2.6.5 一致）
    }

    @SubscribeEvent
    public void onUpdateRemoteStruct(UpdateRemoteStructEvent event) {
        var roamingVars = event.getRoamingVars();
        YesSteveModel.LOGGER.debug("[YSM/TLM] remote maid struct update: maid={} roamingVars={}",
            event.getMaid() == null ? -1 : event.getMaid().getId(), roamingVars == null ? 0 : roamingVars.size());
    }

    /**
     * 实体离场时 retire 女仆 animatable（只读已存在的 capability 实例，不懒构造），避免异步 ticker 持有已卸载实体。
     */
    @SubscribeEvent
    public void onEntityLeaveLevel(EntityLeaveLevelEvent event) {
        if (!(event.getLevel() instanceof ClientLevel) || !(event.getEntity() instanceof EntityMaid maid)) {
            // 单人游戏里集成服线程的 ServerLevel 事件必须忽略。
            return;
        }
        var animatable = TlmMaidCapability.getExisting(maid);
        if (animatable == null) {
            return;
        }
        var minecraft = Minecraft.getInstance();
        if (minecraft.isSameThread()) {
            retire(animatable);
        } else {
            minecraft.execute(() -> retire(animatable));
        }
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (++ticks >= SWEEP_INTERVAL_TICKS) {
            ticks = 0;
            sweep();
        }
    }

    /**
     * retire 闲置的女仆 animatable：不在世界里的副本（TLM 的雕像/手办缓存、HUD 预览可能每帧 new 一个）闲置
     * {@link #COPY_IDLE_NANOS} 后；世界里的女仆换回 TLM 模型后闲置 {@link #WORLD_IDLE_NANOS} 后。被 retire 的副本再被
     * 渲染时 {@link TlmMaidEntity#of} 会换一份新的。世界里仍是 YSM 模型的女仆不受影响（离场由 ticker/离场事件处理）。
     */
    private static void sweep() {
        var now = System.nanoTime();
        var iterator = TRACKED.iterator();
        while (iterator.hasNext()) {
            var animatable = iterator.next().get();
            if (animatable == null || animatable.isRetired()) {
                iterator.remove();
                continue;
            }
            var idle = now - animatable.lastRenderNanos();
            var maid = animatable.getEntity();
            boolean stale = animatable.isWorldEntity()
                ? maid.isRemoved() || idle > WORLD_IDLE_NANOS && !maid.isYsmModel()
                : idle > COPY_IDLE_NANOS;
            if (stale) {
                iterator.remove();
                retire(animatable);
            }
        }
    }

    private static void retire(TlmMaidEntity animatable) {
        try {
            animatable.retire();
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.warn("[YSM/TLM] failed to retire the animatable of maid {}",
                animatable.getEntity().getId(), failure);
        }
    }
}
