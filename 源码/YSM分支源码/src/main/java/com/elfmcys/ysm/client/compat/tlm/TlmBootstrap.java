package com.elfmcys.ysm.client.compat.tlm;

import com.github.tartaricacid.touhoulittlemaid.client.renderer.entity.EntityMaidRenderer;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntityRenderer;
import com.github.tartaricacid.touhoulittlemaid.item.ItemHakureiGohei;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.animation.condition.InnerClassify;
import com.elfmcys.ysm.client.renderer.replace.EntityRendererReplace;

import net.minecraft.world.entity.Mob;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;

/**
 * 唯一的 TLM 类型网关：只有 TLM 存在（{@link TlmCompat#isModPresent()}，capability 注册）或契约闸通过
 * （{@link TlmCompat#isLoaded()}，安装）时才会加载本类。移植自 lhx28 的 ysm3_fix_1.21.1（1.20.1 Forge 版）。
 *
 * <p>
 * 职责：
 * <ol>
 * <li>把 {@code EntityMaidRenderer.YSM_ENTITY_MAID_RENDERER} 赋值为 {@link TlmMaidRenderer} 工厂（TLM 只在构造
 * {@code EntityMaidRenderer} 时读一次该字段，构造发生在资源重载应用阶段，晚于客户端 setup）；</li>
 * <li>注册 {@link TlmEvents}（3 个 TLM 事件 + 模型选择界面入口 + 女仆离场 retire）；</li>
 * <li>把 {@link EntityRendererReplace#TLM_MAID_FILTER} 注入为女仆判定，让 dispatcher mixin 对女仆早退
 * （否则会给女仆建载具 animatable、做载具乘客偏移，与 TLM 抢渲染）；</li>
 * <li>把 TLM 的物品分类（御币 → {@code gohei}）注入 {@link InnerClassify}，让 {@code use_mainhand:gohei} 这条
 * tlm 动画可命中。</li>
 * </ol>
 */
public final class TlmBootstrap {
    private static boolean installed = false;

    private TlmBootstrap() {}

    /**
     * 在 mod 构造器里（仅客户端且 {@link TlmCompat#isModPresent()}）注册女仆 capability。安装本身只在
     * {@code FMLClientSetupEvent#enqueueWork}（{@code ClientSetupEvent}）：晚于 common setup 写 {@code YsmCompat.INSTALLED}，
     * 早于首次资源重载的应用阶段（TLM 在那里构造 {@code EntityMaidRenderer}）。
     */
    static void registerCapability(IEventBus modEventBus) {
        TlmMaidCapability.register(modEventBus);
    }

    /** 安装 TLM 渲染适配；幂等。只有 {@link TlmCompat#isLoaded()} 为 true 时才会被调用。 */
    static synchronized void install() {
        if (installed) {
            return;
        }
        if (!TlmCompat.isLoaded()) {
            YesSteveModel.LOGGER.warn("[YSM/TLM] install skipped: TLM gate closed");
            return;
        }
        if (!TlmMaidCapability.isRegistered()) {
            // 极端情况：mod 构造器里 isModPresent() 判定失败导致 capability 没注册。此时绝不能装渲染钩子：
            // TLM 的 render 会立刻对 IGeoEntity 解引用，拿不到 capability 会 NPE。
            YesSteveModel.LOGGER.error(
                "[YSM/TLM] maid capability is not registered; TLM renderer hook skipped (maids keep TLM models)");
            return;
        }
        installed = true;

        // TLM 的静态字段类型是 Function<Context, IGeoEntityRenderer<Mob>>，而适配器实现的是
        // IGeoEntityRenderer<EntityMaid>（泛型不变，无法直接赋值）。TLM 只会把 EntityMaid 传进来，
        // 其擦除签名 getGeoEntity(Entity)/geoRender(Entity, ...) 由编译器生成的桥方法接收，运行期安全。
        EntityMaidRenderer.YSM_ENTITY_MAID_RENDERER = context -> {
            TlmMaidRenderer renderer = new TlmMaidRenderer(context);
            @SuppressWarnings({ "rawtypes", "unchecked" })
            IGeoEntityRenderer<Mob> erased = (IGeoEntityRenderer)renderer;
            return erased;
        };

        TlmCompat.setMaidPredicate(entity -> entity instanceof EntityMaid);
        EntityRendererReplace.TLM_MAID_FILTER = TlmCompat::isMaidEntity;

        // use_mainhand:gohei 是 tlm.animation.json 的专属动画；2.6.5 在 InnerClassify 里硬编码同一分类。
        InnerClassify.COMPAT_ITEM_CLASSIFIER = stack -> stack.getItem() instanceof ItemHakureiGohei ? "gohei" : "";

        MinecraftForge.EVENT_BUS.register(new TlmEvents());

        YesSteveModel.LOGGER.info("[YSM/TLM] TLM {} detected: maid renderer factory, dispatcher filter, maid model "
            + "screen, maid controllers (player set + maid.misc/maid.statue) and events installed",
            TlmCompat.detectedVersion());
    }
}
