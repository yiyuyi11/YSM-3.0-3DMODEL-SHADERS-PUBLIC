package com.elfmcys.ysm.expression.host.builtin;

import net.minecraft.core.registries.BuiltInRegistries;
import com.elfmcys.ysm.api.molang.MolangEffect;
import com.elfmcys.ysm.api.molang.MolangContextView;
import com.elfmcys.ysm.client.animation.debug.DebugSource;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.expression.annotation.BuiltinComponent;
import com.elfmcys.ysm.expression.annotation.BuiltinFunction;
import com.elfmcys.ysm.expression.host.EntityComponent;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.mixin.client.ArrowEntityAccessor;
import com.elfmcys.ysm.util.EquipmentUtil;
import java.util.Comparator;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.nbt.CompoundTag;
import net.neoforged.fml.ModList;


@BuiltinComponent("ysm")
public final class DebugBuiltins implements EntityComponent<Entity> {
    private DebugSource debug;

    public DebugBuiltins(AnimatableEntity<Entity> owner) {}

    @Override
    public void beginEval(AnimationEvent<?> event) {
        debug = event.getDebugSource();
    }

    @Override
    public void endEval() {
        debug = null;
    }

    @BuiltinFunction(value = "dump_mods", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void dumpMods(MolangContextView<Entity> context) {
        if (debug == null)
            return;
        ModList.get().getMods().stream().sorted(Comparator.comparing(mod -> mod.getDisplayName()))
            .forEach(mod -> debug.print(Component.literal("Mod: display ").append(copy(mod.getDisplayName()))
                .append(Component.literal("  id ").append(copy(mod.getModId())))));
    }

    @BuiltinFunction(value = "dump_effects", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void dumpEffects(MolangContextView<Entity> context) {
        if (debug == null)
            return;
        var subject = context.subject();
        var effects = subject instanceof LivingEntity living ? living.getActiveEffects()
            : subject instanceof Arrow ? ((ArrowEntityAccessor)subject).ysm$potionContents().customEffects() : null;
        if (effects == null)
            return;
        for (var effect : effects) {
            var id = BuiltInRegistries.MOB_EFFECT.getKey(effect.getEffect().value());
            if (id != null)
                debug.print(Component.literal("Effect: display ")
                    .append(copy(effect.getEffect().value().getDisplayName().getString(99)))
                    .append(Component.literal("  name ").append(copy(id.toString())))
                    .append("  lv=" + (effect.getAmplifier() + 1)));
        }
    }

    @BuiltinFunction(value = "dump_biome", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void dumpBiome(MolangContextView<Entity> context) {
        if (debug == null)
            return;
        var entity = context.subject();
        var biome = entity.level().getBiome(entity.blockPosition());
        biome.unwrapKey().ifPresent(key -> print("Name ", key.location().toString()));
        biome.tags().forEach(tag -> print("Tag ", tag.location().toString()));
    }

    @BuiltinFunction(value = "dump_equipped_item", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void dumpEquippedItem(MolangContextView<Entity> context, String name) {
        if (debug == null || !(context.subject() instanceof LivingEntity living))
            return;
        var slot = switch (name.toLowerCase(Locale.ENGLISH)) {
            case "chest" -> EquipmentSlot.CHEST;
            case "feet" -> EquipmentSlot.FEET;
            case "head" -> EquipmentSlot.HEAD;
            case "legs" -> EquipmentSlot.LEGS;
            case "mainhand" -> EquipmentSlot.MAINHAND;
            case "offhand" -> EquipmentSlot.OFFHAND;
            default -> null;
        };
        if (slot == null) {
            debug.print("Illegal slot type: %s.", name);
            return;
        }
        var stack = EquipmentUtil.getEquippedItem(living, slot);
        var id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (stack.isEmpty() || id == null)
            return;
        print("Display ", stack.getItem().getName(stack).getString(99));
        print("Name ", id.toString());
        stack.getTags().forEach(tag -> print("Tag ", tag.location().toString()));
        for (var entry : stack.getEnchantments().entrySet()) {
            var holder = entry.getKey();
            holder.unwrapKey().ifPresent(key -> debug.print(Component.literal("Enchantment: display ")
                .append(copy(net.minecraft.world.item.enchantment.Enchantment.getFullname(holder, entry.getIntValue()).getString(99)))
                .append(Component.literal("  name ").append(copy(key.location().toString())))));
        }
    }

    @BuiltinFunction(value = "dump_relative_block", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void dumpRelativeBlock(MolangContextView<Entity> context, float x, float y, float z) {
        if (debug == null || Math.abs(x) > 5 || Math.abs(y) > 5 || Math.abs(z) > 5)
            return;
        var entity = context.subject();
        var pos = new BlockPos((int)Math.round(entity.getX() + x - 0.5d), (int)Math.round(entity.getY() + y - 0.5d),
            (int)Math.round(entity.getZ() + z - 0.5d));
        var block = entity.level().getBlockState(pos);
        var id = BuiltInRegistries.BLOCK.getKey(block.getBlock());
        if (id == null)
            return;
        print("Display ", block.getBlock().getName().getString(99));
        print("Name ", id.toString());
        block.getTags().forEach(tag -> print("Tag ", tag.location().toString()));
    }

    private void print(String prefix, String value) {
        debug.print(Component.literal(prefix).append(copy(value)));
    }

    private static Component copy(String value) {
        return ComponentUtils.copyOnClickText(value);
    }
}
