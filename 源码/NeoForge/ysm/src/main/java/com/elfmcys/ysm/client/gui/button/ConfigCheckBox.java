package com.elfmcys.ysm.client.gui.button;

import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.common.ModConfigSpec;

/** NeoForge's ModConfigSpec values do not autosave as Forge's file configs did: every change is saved here. */
public final class ConfigCheckBox {
    private ConfigCheckBox() {}
    public static Checkbox create(int x, int y, String key, ModConfigSpec.BooleanValue value) {
        return Checkbox.builder(Component.translatable("gui.yes_steve_model.config." + key),
            net.minecraft.client.Minecraft.getInstance().font).pos(x, y).maxWidth(400)
            .selected(value.get()).onValueChange((button, selected) -> {
                value.set(selected);
                value.save();
            }).build();
    }
}
