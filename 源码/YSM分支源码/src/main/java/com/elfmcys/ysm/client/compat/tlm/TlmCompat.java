package com.elfmcys.ysm.client.compat.tlm;

import com.elfmcys.ysm.YesSteveModel;

import java.lang.reflect.Modifier;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.world.entity.Entity;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.LoadingModList;

/**
 * Touhou Little Maid（TLM，{@code touhou_little_maid}）兼容门面：TLM 是否存在、契约是否齐全、女仆实体判定。
 * 移植自 lhx28 的 ysm3_fix_1.21.1（{@code client/compat/tlm}）。
 *
 * <p>
 * 本类<b>不得直接引用任何 TLM 类型</b>（也不引用客户端专用类型）：{@link #markYsmInstalled()} 在两端的 common setup
 * 里调用，一旦这里出现 TLM 常量池引用，缺 TLM 的整合包就会从这里开始 NoClassDefFoundError。真正引用 TLM 类型的代码
 * 集中在 {@link TlmBootstrap} 与 {@code Tlm*} 适配类里，只有 {@link #isLoaded()} 为 true 时才会被触碰。
 *
 * <p>
 * TLM 怎么认 YSM（1.5.x 的 neoforge 与 forge 版相同）：{@code compat.ysm.YsmCompat.INSTALLED} 只在 modid
 * {@code yes_steve_model} 存在时由 TLM 自己置 true（ysm3_fix_1.21.1 为此保留了旧 modid）。我们的 modid 是
 * {@code ysm}，所以由 {@link #markYsmInstalled()} 反射写这个私有静态字段；TLM 的 {@code init()} 不会把它改回
 * false（modid 不存在时它什么也不写）。另一个契约是公开静态字段 {@code EntityMaidRenderer.YSM_ENTITY_MAID_RENDERER}，
 * 由 {@link TlmBootstrap#install()} 赋值。两者都必须早于 TLM 构造 {@code EntityMaidRenderer}（资源重载应用阶段，
 * 晚于 common/client setup 的 enqueueWork）。
 *
 * <p>
 * 闸门语义：
 * <ul>
 * <li>{@link #isModPresent()}：只按 modid 判断（mod 构造器里决定是否注册女仆 capability；用 mod 文件发现阶段的
 * {@link LoadingModList} 查询）。</li>
 * <li>{@link #isLoaded()}：TLM 已加载、没有另一个 {@code yes_steve_model} 接管 TLM、且 TLM 的 YSM 契约成员都在
 * （按成员反射检查而不是版本号：1.5.4-neoforge 与 1.5.3-forge 的契约相同）。</li>
 * </ul>
 */
public final class TlmCompat {
    /** TLM 的 modid。 */
    public static final String MOD_ID = "touhou_little_maid";
    /** TLM 的 YsmCompat 只认这个 modid（旧 YSM）。它存在时 TLM 由那个 mod 接管，我们不碰 TLM。 */
    private static final String TLM_YSM_MOD_ID = "yes_steve_model";
    private static final String TLM_YSM_COMPAT = "com.github.tartaricacid.touhoulittlemaid.compat.ysm.YsmCompat";
    private static final String TLM_MAID_RENDERER =
        "com.github.tartaricacid.touhoulittlemaid.client.renderer.entity.EntityMaidRenderer";
    private static final String TLM_GEO_ENTITY = "com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntity";

    private static boolean initialized = false;
    private static boolean installed = false;
    private static boolean ysmMarked = false;
    private static String detectedVersion = "";
    /** 由 {@link TlmBootstrap} 在安装时替换成 {@code entity instanceof EntityMaid}，避免本类引用 TLM。 */
    private static Predicate<Entity> maidPredicate = entity -> false;

    private TlmCompat() {}

    /**
     * 只按 modid 判断 TLM 是否在 mod 文件列表里（不看契约）。可在 mod 构造器里调用：此阶段 {@code ModList} 还未建立，
     * 但 mod 文件发现已完成，{@link LoadingModList} 可用。
     */
    public static boolean isModPresent() {
        var loading = LoadingModList.get();
        return loading != null && loading.getModFileById(MOD_ID) != null;
    }

    /** 契约闸是否通过；未调用 {@link #init()} 前恒为 false（保证“没查过就不触碰 TLM 类”）。 */
    public static boolean isLoaded() {
        return installed;
    }

    /** 已加载 TLM 的版本字符串，仅用于日志；未检测时为 {@code ""}。 */
    public static String detectedVersion() {
        return detectedVersion;
    }

    /**
     * 两端的 common setup（{@code FMLCommonSetupEvent#enqueueWork}）：把 TLM 的 {@code YsmCompat.INSTALLED} 置 true。
     * TLM 在服务端也读它（女仆 tick 的 roaming/轮盘同步、女仆显示名用 YSM 模型名），所以不能只在客户端写；单人游戏的
     * 集成服与客户端共用同一个静态字段。没有 TLM、或另有 {@code yes_steve_model} 时什么也不做。
     */
    public static synchronized void markYsmInstalled() {
        var mods = ModList.get();
        if (ysmMarked || mods == null || !mods.isLoaded(MOD_ID)) {
            return;
        }
        if (mods.isLoaded(TLM_YSM_MOD_ID)) {
            YesSteveModel.LOGGER.warn("[YSM/TLM] {} is loaded too and owns TLM's YSM hook; TLM compat disabled",
                TLM_YSM_MOD_ID);
            return;
        }
        try {
            var field = Class.forName(TLM_YSM_COMPAT, true, TlmCompat.class.getClassLoader())
                .getDeclaredField("INSTALLED");
            if (field.getType() != boolean.class || !Modifier.isStatic(field.getModifiers())
                || Modifier.isFinal(field.getModifiers())) {
                throw new NoSuchFieldException("YsmCompat.INSTALLED is not a mutable static boolean");
            }
            field.setAccessible(true);
            field.setBoolean(null, true);
            ysmMarked = true;
            YesSteveModel.LOGGER.info("[YSM/TLM] TLM's YsmCompat.INSTALLED set (TLM only recognizes the mod id {})",
                TLM_YSM_MOD_ID);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            YesSteveModel.LOGGER.error("[YSM/TLM] cannot mark YSM as installed for TLM; maids keep TLM models",
                failure);
        }
    }

    /**
     * 检测 TLM 与契约闸。幂等；在客户端主线程的 setup 阶段（{@code FMLClientSetupEvent#enqueueWork}）调用，此时
     * {@code ModList} 已可用。
     */
    public static synchronized void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        var mods = ModList.get();
        if (mods == null) {
            // 只可能出现在脱离 FML 的静态工具/测试环境；游戏内客户端 setup 阶段 ModList 恒非 null。
            YesSteveModel.LOGGER.warn("[YSM/TLM] gate: ModList is unavailable; TLM compat disabled");
            return;
        }
        var container = mods.getModContainerById(MOD_ID).orElse(null);
        if (container == null) {
            YesSteveModel.LOGGER.info("[YSM/TLM] gate: {} is not installed; TLM compat disabled", MOD_ID);
            return;
        }
        detectedVersion = container.getModInfo().getVersion().toString();
        if (mods.isLoaded(TLM_YSM_MOD_ID)) {
            YesSteveModel.LOGGER.warn("[YSM/TLM] gate: {} {} is handled by {}; TLM compat disabled", MOD_ID,
                detectedVersion, TLM_YSM_MOD_ID);
            return;
        }
        var missing = missingContract(TlmCompat.class.getClassLoader());
        installed = missing == null;
        YesSteveModel.LOGGER.info("[YSM/TLM] gate: modid={} version={} ysm contract={}", MOD_ID, detectedVersion,
            installed ? "present" : "missing " + missing);
    }

    /**
     * TLM 的 YSM 契约成员（反射检查，不加载/初始化 TLM 类之外的任何东西）；齐全时返回 {@code null}，否则返回缺失项。
     * 同一检查也被离线校验程序拿真实 TLM jar 调用。
     */
    public static String missingContract(ClassLoader loader) {
        try {
            var compat = Class.forName(TLM_YSM_COMPAT, false, loader).getDeclaredField("INSTALLED");
            if (compat.getType() != boolean.class || !Modifier.isStatic(compat.getModifiers())) {
                return "YsmCompat.INSTALLED";
            }
            var factory = Class.forName(TLM_MAID_RENDERER, false, loader).getField("YSM_ENTITY_MAID_RENDERER");
            if (factory.getType() != Function.class || !Modifier.isStatic(factory.getModifiers())) {
                return "EntityMaidRenderer.YSM_ENTITY_MAID_RENDERER";
            }
            var geoEntity = Class.forName(TLM_GEO_ENTITY, false, loader);
            geoEntity.getMethod("setYsmModel", String.class, String.class);
            geoEntity.getMethod("getGeoModel");
            return null;
        } catch (ReflectiveOperationException | LinkageError failure) {
            return failure.toString();
        }
    }

    /**
     * 检测并安装 TLM 渲染适配（幂等）。只有契约闸通过时才会加载 {@link TlmBootstrap}（即才会触碰 TLM 类型）。
     */
    public static void install() {
        init();
        if (!installed) {
            return;
        }
        if (!ysmMarked) {
            YesSteveModel.LOGGER.warn("[YSM/TLM] TLM's YsmCompat.INSTALLED is not set; TLM keeps its own maid models");
        }
        TlmBootstrap.install();
    }

    /**
     * 注册女仆专用客户端 capability（mod 构造器，仅客户端）。调用点被 {@link #isModPresent()} 保护：没有 TLM 时
     * {@link TlmBootstrap} 不会被加载，也就不会出现任何 TLM 类解析。
     */
    public static void registerCapability(IEventBus modEventBus) {
        TlmBootstrap.registerCapability(modEventBus);
    }

    /** TLM 女仆实体判定；无 TLM 时恒 false（零开销，供 dispatcher 排他过滤使用）。 */
    public static boolean isMaidEntity(Entity entity) {
        return maidPredicate.test(entity);
    }

    /** 仅 {@link TlmBootstrap} 调用：注入 TLM 类型谓词。 */
    static void setMaidPredicate(Predicate<Entity> predicate) {
        maidPredicate = predicate == null ? entity -> false : predicate;
    }
}
