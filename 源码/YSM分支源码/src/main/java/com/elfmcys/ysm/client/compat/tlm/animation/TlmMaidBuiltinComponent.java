package com.elfmcys.ysm.client.compat.tlm.animation;

import com.elfmcys.ysm.api.annotation.MolangDependency;
import com.elfmcys.ysm.api.molang.MolangContextView;
import com.elfmcys.ysm.expression.annotation.BuiltinComponent;
import com.elfmcys.ysm.expression.annotation.BuiltinFunction;
import com.elfmcys.ysm.expression.host.EntityComponent;
import com.github.tartaricacid.touhoulittlemaid.api.client.render.MaidRenderState;
import com.github.tartaricacid.touhoulittlemaid.entity.ai.brain.MaidGomokuAI;
import com.github.tartaricacid.touhoulittlemaid.entity.item.EntitySit;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.MaidGameRecordManager;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * 3.0 表达式宿主里的 {@code tlm} 内建变量（S9），对应 2.6.5 类
 * {@code o0oOOoO0OO0000oOo0o00oO0}（TLM 安装时注册的 16 个 molang 变量）。
 * 移植自 lhx28 的 ysm3_fix_1.21.1（原样）。TLM 不在 {@code OptionalCapability} 里：那会改动所有人的表达式宿主
 * 兼容哈希；依赖闸 {@code dependency(touhou_little_maid)} 已保证只有装了 TLM 才接纳本组件。
 *
 * <p>
 * 注册方式：3.0 的 build 期注解处理器（{@code @BuiltinComponent}/{@code @BuiltinFunction}）会生成
 * {@code META-INF/ysm/molang/*.bin} 声明与绑定类，运行期由 {@code MolangExtensionLoader.createHost} 冻结成表达式
 * 宿主；等价于 2.6.5 的 “变量工厂” 注册。{@code dependencies = @MolangDependency(modId = "touhou_little_maid")}
 * 保证：**未安装 TLM 时整类声明不接纳、类也不加载**（无 TLM 零副作用，与 TLM import 隔离一致）。
 *
 * <p>
 * 命名：{@code tlm.<短名>}，与 3.0 内置模型资源里已有的引用方式一致（例如
 * {@code wine_fox/13_matured/animations/main.animation.json} 的 {@code tlm.is_sitting}，共 48 处）；
 * 3.0 的保留前缀清单（{@code docs/architecture/animation/molang-declarations.md}）里 {@code tlm} 正是给本兼容用的。
 *
 * <p>
 * 变量名与取值**逐条照 2.6.5 实机注册代码**（不是文档推测）：{@code is_begging/is_sitting/has_backpack/
 * favorability_point/favorability_level/task_id/schedule/activity/gomoku_win_count/gomoku_rank/game_statue/
 * backpack_type/is_entity/is_statue/is_garage_kit/show_item}。2.6.5 对非女仆主体返回 0（见其变量工厂的
 * {@code instanceof} 兜底），这里同样给默认值。{@code tlm.md} 里写作 {@code lost}/{@code name} 的两个名字在
 * 2.6.5 代码中不存在（{@code lost} 只是 {@code game_statue} 的取值之一），见报告 S10 说明。
 */
@BuiltinComponent(value = "tlm", dependencies = @MolangDependency(modId = "touhou_little_maid"))
public final class TlmMaidBuiltinComponent implements EntityComponent<LivingEntity> {
    private TlmMaidBuiltinComponent() {}

    private static @Nullable EntityMaid maid(MolangContextView<LivingEntity> context) {
        return context.subject() instanceof EntityMaid maid ? maid : null;
    }

    @BuiltinFunction("is_begging")
    public static boolean isBegging(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid != null && maid.isBegging();
    }

    @BuiltinFunction("is_sitting")
    public static boolean isSitting(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid != null && maid.isMaidInSittingPose();
    }

    @BuiltinFunction("has_backpack")
    public static boolean hasBackpack(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid != null && maid.hasBackpack();
    }

    @BuiltinFunction("favorability_point")
    public static int favorabilityPoint(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid == null ? 0 : maid.getFavorability();
    }

    @BuiltinFunction("favorability_level")
    public static int favorabilityLevel(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid == null ? 0 : maid.getFavorabilityManager().getLevel();
    }

    @BuiltinFunction("task_id")
    public static String taskId(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid == null ? "" : maid.getTask().getUid().toString();
    }

    @BuiltinFunction("schedule")
    public static String schedule(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid == null ? "" : maid.getSchedule().name().toLowerCase(Locale.ENGLISH);
    }

    @BuiltinFunction("activity")
    public static String activity(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid == null ? "" : maid.getScheduleDetail().getName();
    }

    @BuiltinFunction("gomoku_win_count")
    public static int gomokuWinCount(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid == null ? 0 : maid.getGameRecordManager().getGomokuWinCount();
    }

    @BuiltinFunction("gomoku_rank")
    public static int gomokuRank(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid == null ? 0 : MaidGomokuAI.getRank(maid);
    }

    /** 2.6.5 原样：只有坐在 {@link EntitySit} 上时才区分胜负，返回值 {@code ""}/{@code "win"}/{@code "lost"}。 */
    @BuiltinFunction("game_statue")
    public static String gameStatue(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        if (maid == null || !(maid.getVehicle() instanceof EntitySit)) {
            return "";
        }
        MaidGameRecordManager record = maid.getGameRecordManager();
        if (record.isWin()) {
            return "win";
        }
        if (record.isLost()) {
            return "lost";
        }
        return "";
    }

    @BuiltinFunction("backpack_type")
    public static String backpackType(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid == null ? "" : maid.getMaidBackpackType().getId().toString();
    }

    @BuiltinFunction("is_entity")
    public static boolean isEntity(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid != null && maid.renderState == MaidRenderState.ENTITY;
    }

    @BuiltinFunction("is_statue")
    public static boolean isStatue(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid != null && maid.renderState == MaidRenderState.STATUE;
    }

    @BuiltinFunction("is_garage_kit")
    public static boolean isGarageKit(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        return maid != null && maid.renderState == MaidRenderState.GARAGE_KIT;
    }

    /** 女仆背包显示物品的物品 id（空手/空背包返回空串），2.6.5 原样。 */
    @BuiltinFunction("show_item")
    public static String showItem(MolangContextView<LivingEntity> context) {
        var maid = maid(context);
        if (maid == null) {
            return "";
        }
        ItemStack stack = maid.getBackpackShowItem();
        return stack.isEmpty() ? "" : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }
}
