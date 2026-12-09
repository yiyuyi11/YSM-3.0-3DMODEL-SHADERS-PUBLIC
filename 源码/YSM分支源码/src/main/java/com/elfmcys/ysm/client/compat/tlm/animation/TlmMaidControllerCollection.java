package com.elfmcys.ysm.client.compat.tlm.animation;

import com.elfmcys.ysm.client.animation.condition.ConditionArmor;
import com.elfmcys.ysm.client.animation.predicate.ArmorPredicate;
import com.elfmcys.ysm.client.animation.predicate.EmptyPredicate;
import com.elfmcys.ysm.client.animation.predicate.GunFirePredicate;
import com.elfmcys.ysm.client.animation.predicate.MainhandPredicate;
import com.elfmcys.ysm.client.animation.predicate.OffhandPredicate;
import com.elfmcys.ysm.client.animation.predicate.ParallelPredicate;
import com.elfmcys.ysm.client.animation.predicate.PassengerPredicate;
import com.elfmcys.ysm.client.animation.predicate.SwingPredicate;
import com.elfmcys.ysm.client.animation.predicate.UsePredicate;
import com.elfmcys.ysm.client.controller.AnimationControllerCollection;
import com.elfmcys.ysm.client.controller.ArmorControllerDiscovery;
import com.elfmcys.ysm.client.controller.ControllerDiscovery;
import com.elfmcys.ysm.client.controller.MultiControllerDiscovery;
import com.elfmcys.ysm.client.controller.ParallelControllerDiscovery;
import com.elfmcys.ysm.client.controller.ResourceAdapter;
import com.elfmcys.ysm.client.controller.SingleControllerDiscovery;
import com.elfmcys.ysm.client.entity.CustomHumanoidEntity;
import com.elfmcys.ysm.geckolib3.core.builder.controller.AnimationControllerData;
import com.elfmcys.ysm.geckolib3.core.controller.HybridAnimationController;
import com.elfmcys.ysm.geckolib3.core.controller.IAnimationController;
import com.elfmcys.ysm.geckolib3.core.manager.AnimationData;
import com.elfmcys.ysm.model.resource.client.PlayerModelResources;
import it.unimi.dsi.fastutil.objects.Object2ReferenceMap;
import net.minecraft.world.entity.EquipmentSlot;
import org.apache.commons.lang3.function.TriFunction;

import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/**
 * 女仆专用 controller 集合。2.6.5 的女仆集合（{@code oO0O0o0o000Oo0o0oO00oO00}）是“完整玩家集合 + maid
 * 专属部分”。移植自 lhx28 的 ysm3_fix_1.21.1：它把 {@code PlayerControllerCollection} 重构成共用基类
 * {@code HumanoidControllerCollection}；这里不动玩家集合，按同一顺序单独登记女仆这一份（与
 * {@code VehicleControllerCollection}/{@code ProjectileControllerCollection} 同样的写法）。
 *
 * <p>
 * 顺序（玩家集合去掉玩家专属的 ParCool/StagePlayback 空中分层/CarryOn/Conquest/cap/gui，加 maid 两条）：
 * {@code pre_parallel → vehicle → pre_main → main → post_main → pre_hold → hold_offhand → hold_mainhand →
 * post_hold → fire → pre_swing → swing → post_swing → pre_use → use → post_use → maid.misc → passenger →
 * parallel → armor → maid.statue}。
 * <ul>
 * <li>{@code main} → {@link MaidMainPredicate}（idle/walk/run/jump/sneak/sit/…）；</li>
 * <li>{@code vehicle} → {@link MaidVehiclePredicate}（TLM 坐具/椅子/扫帚/抱起）；</li>
 * <li>{@code maid.misc} → {@link MaidMiscPredicate}（game_win/game_lost/beg），插在 {@code post_use} 与
 * {@code passenger} 之间；</li>
 * <li>{@code maid.statue} → {@link MaidStatuePredicate}（statue/garage_kit），排在 {@code armor} 之后。</li>
 * </ul>
 * hold/swing/use/passenger/armor/parallel/fire 与玩家共用同一份谓词（它们都泛型化到 {@link CustomHumanoidEntity}），
 * 用 <b>player</b> 类别：玩家模型作者已有的 {@code player.*} controller 定义对女仆同样生效；{@code misc}/{@code statue}
 * 用 <b>maid</b> 类别（模型可用 {@code maid.misc}/{@code maid.statue} 覆写）。
 */
public final class TlmMaidControllerCollection {
    private static final AnimationControllerCollection<CustomHumanoidEntity<?>, PlayerModelResources> COLLECTION =
        new AnimationControllerCollection<>();
    private static final String CATEGORY = "player";
    private static final String MAID_CATEGORY = "maid";

    private TlmMaidControllerCollection() {}

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static void init() {
        parallel("pre_parallel", (name, entity, anim) -> new HybridAnimationController(entity, name, 0,
            anim != null ? new ParallelPredicate(anim) : EmptyPredicate.INSTANCE));

        // 2.6.5：vehicle 过渡 0.1 tick；在通用载具判定之后追加 TLM 坐具/椅子/扫帚映射。
        simple("vehicle",
            (name, entity) -> new HybridAnimationController<>(entity, name, 0.1f, MaidVehiclePredicate.INSTANCE));

        multi("pre_main", (name, entity) -> new HybridAnimationController(entity, name, 0, new EmptyPredicate()));
        simple("main", (name, entity) -> new HybridAnimationController<>(entity, name, 0.1f, new MaidMainPredicate()));
        multi("post_main", (name, entity) -> new HybridAnimationController(entity, name, 0, new EmptyPredicate()));

        multi("pre_hold", (name, entity) -> new HybridAnimationController(entity, name, 0, new EmptyPredicate()));
        simple("hold_offhand",
            (name, entity) -> new HybridAnimationController<>(entity, name, 0.1f, new OffhandPredicate()));
        simple("hold_mainhand",
            (name, entity) -> new HybridAnimationController<>(entity, name, 0.1f, new MainhandPredicate()));
        multi("post_hold", (name, entity) -> new HybridAnimationController(entity, name, 0, new EmptyPredicate()));

        if (GunFirePredicate.available()) {
            simple("fire", (name, entity) -> new HybridAnimationController<>(entity, name, 0f, new GunFirePredicate()));
        }

        multi("pre_swing", (name, entity) -> new HybridAnimationController(entity, name, 0, new EmptyPredicate()));
        simple("swing", (name, entity) -> new HybridAnimationController<>(entity, name, 0, new SwingPredicate()));
        multi("post_swing", (name, entity) -> new HybridAnimationController(entity, name, 0, new EmptyPredicate()));

        multi("pre_use", (name, entity) -> new HybridAnimationController(entity, name, 0, new EmptyPredicate()));
        simple("use", (name, entity) -> new HybridAnimationController<>(entity, name, 0.1f, new UsePredicate()));
        multi("post_use", (name, entity) -> new HybridAnimationController(entity, name, 0, new EmptyPredicate()));

        // 2.6.5：misc 过渡 0.1 tick（game_win/game_lost/beg）。
        single(MAID_CATEGORY, "misc", MaidMiscPredicate.ANIMATIONS,
            (name, entity) -> new HybridAnimationController<>(entity, name, 0.1f, MaidMiscPredicate.INSTANCE));

        simple("passenger",
            (name, entity) -> new HybridAnimationController<>(entity, name, 0.1f, new PassengerPredicate()));

        parallel("parallel", (name, entity, anim) -> new HybridAnimationController(entity, name, 0,
            anim != null ? new ParallelPredicate(anim) : EmptyPredicate.INSTANCE, true));

        armor("armor",
            (name, entity, slot) -> new HybridAnimationController<>(entity, name, 0, new ArmorPredicate(slot)));

        // 2.6.5：statue 过渡 0 tick（雕像/手办要瞬间切到静态姿势）。
        single(MAID_CATEGORY, "statue", MaidStatuePredicate.ANIMATIONS,
            (name, entity) -> new HybridAnimationController<>(entity, name, 0f, MaidStatuePredicate.INSTANCE));
    }

    /**
     * 构建一个模型的 controller 工厂（安装期调用一次，不是每帧）。返回的消费者以 {@code TlmMaidEntity} 作为
     * {@code CustomHumanoidEntity<?>} 传入。
     */
    public static BiConsumer<CustomHumanoidEntity<?>, AnimationData> build(PlayerModelResources model) {
        COLLECTION.initialize(TlmMaidControllerCollection::init);
        return COLLECTION.build(model, model.animations());
    }

    private static void simple(String name,
        BiFunction<String, CustomHumanoidEntity<?>, IAnimationController<CustomHumanoidEntity<?>>> simpleFactory) {
        var controllerName = String.format("%s.%s", CATEGORY, name);
        ControllerDiscovery<CustomHumanoidEntity<?>, PlayerModelResources> discovery =
            (model, animations) -> (animatable, consumer) -> {
                consumer.accept(simpleFactory.apply(controllerName, animatable));
            };
        COLLECTION.add(discovery);
    }

    private static void multi(String regex,
        BiFunction<String, CustomHumanoidEntity<?>, IAnimationController<CustomHumanoidEntity<?>>> controllerFunc) {
        COLLECTION.add(new MultiControllerDiscovery<>(CATEGORY, regex, Adapter.INSTANCE, controllerFunc));
    }

    private static void single(String category, String name, String[] animations,
        BiFunction<String, CustomHumanoidEntity<?>, IAnimationController<CustomHumanoidEntity<?>>> controllerFunc) {
        COLLECTION.add(new SingleControllerDiscovery<>(category, name, animations, true, Adapter.INSTANCE,
            controllerFunc));
    }

    private static void parallel(String name, TriFunction<String, CustomHumanoidEntity<?>, String,
        IAnimationController<CustomHumanoidEntity<?>>> controllerFunc) {
        COLLECTION.add(new ParallelControllerDiscovery<>(CATEGORY, name, true, Adapter.INSTANCE, controllerFunc));
    }

    private static void armor(String name, TriFunction<String, CustomHumanoidEntity<?>, EquipmentSlot,
        IAnimationController<CustomHumanoidEntity<?>>> controllerFunc) {
        COLLECTION.add(new ArmorControllerDiscovery<>(CATEGORY, name, Adapter.INSTANCE, controllerFunc));
    }

    private static final class Adapter implements ResourceAdapter<PlayerModelResources> {
        static final Adapter INSTANCE = new Adapter();

        @Override
        public Object2ReferenceMap<String, AnimationControllerData> getControllers(PlayerModelResources model) {
            return model.animationControllers();
        }

        @Override
        public ConditionArmor getArmorCondition(PlayerModelResources model) {
            return model.conditionManager().getArmor();
        }
    }
}
