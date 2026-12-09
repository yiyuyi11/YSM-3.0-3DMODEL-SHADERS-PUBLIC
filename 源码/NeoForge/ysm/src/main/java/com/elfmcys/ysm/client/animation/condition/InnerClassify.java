package com.elfmcys.ysm.client.animation.condition;

import com.elfmcys.ysm.client.compat.slashblade.SlashBladeCompat;
import com.elfmcys.ysm.init.ModItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.*;
import org.jetbrains.annotations.Nullable;

import java.util.function.Function;

public class InnerClassify {
    private static final String EMPTY = "";

    /**
     * 可选兼容模组的额外物品分类（TLM 网关安装时注入 {@code ItemHakureiGohei → "gohei"}，让 tlm.animation.json 的
     * {@code use_mainhand:gohei} 能被 {@code ConditionalUse} 命中；2.6.5 在 sword 之后、axe 之前硬编码同一分类）。
     * 无 TLM 时为 {@code null}，热路径零开销。
     */
    public static @Nullable Function<ItemStack, String> COMPAT_ITEM_CLASSIFIER;

    public static String doClassifyTest(String extraPre, LivingEntity livingEntity, InteractionHand hand) {
        ItemStack itemInHand = livingEntity.getItemInHand(hand);
        String classify = getClassify(itemInHand);
        if (!classify.equals(EMPTY)) {
            return extraPre + classify;
        }
        return EMPTY;
    }

    public static String getClassify(ItemStack itemInHand) {
        Item item = itemInHand.getItem();
        // 优先判断拔刀剑
        if (SlashBladeCompat.isSlashBladeItem(itemInHand)) {
            return "slashblade";
        }
        if (item instanceof SwordItem || itemInHand.is(ModItemTags.SWORDS)) {
            return "sword";
        }
        var compatClassifier = COMPAT_ITEM_CLASSIFIER;
        if (compatClassifier != null) {
            String classify = compatClassifier.apply(itemInHand);
            if (classify != null && !classify.isEmpty()) {
                return classify;
            }
        }
        if (item instanceof AxeItem || itemInHand.is(ModItemTags.AXES)) {
            return "axe";
        }
        if (item instanceof PickaxeItem || itemInHand.is(ModItemTags.PICKAXES)) {
            return "pickaxe";
        }
        if (item instanceof ShovelItem || itemInHand.is(ModItemTags.SHOVELS)) {
            return "shovel";
        }
        if (item instanceof HoeItem || itemInHand.is(ModItemTags.HOES)) {
            return "hoe";
        }
        if (item instanceof ShieldItem || itemInHand.is(ModItemTags.SHIELDS)) {
            return "shield";
        }
        if (item instanceof CrossbowItem || itemInHand.is(ModItemTags.CROSSBOWS)) {
            return "crossbow";
        }
        if (item instanceof BowItem || itemInHand.is(ModItemTags.BOWS)) {
            return "bow";
        }
        if (item instanceof FishingRodItem || itemInHand.is(ModItemTags.FISHING_RODS)) {
            return "fishing_rod";
        }
        // 对，就这个名字
        if (item instanceof TridentItem || itemInHand.is(ModItemTags.TRIDENTS)) {
            return "spear";
        }
        if (item instanceof ThrowablePotionItem || itemInHand.is(ModItemTags.THROWABLE_POTION)) {
            return "throwable_potion";
        }
        return EMPTY;
    }
}
