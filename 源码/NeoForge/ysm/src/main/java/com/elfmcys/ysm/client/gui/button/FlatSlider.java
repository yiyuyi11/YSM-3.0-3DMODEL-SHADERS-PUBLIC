package com.elfmcys.ysm.client.gui.button;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.info.roulette.forms.ConfigActionRoute;
import com.elfmcys.ysm.model.service.ClientModelActions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.neoforged.neoforge.client.gui.widget.ExtendedSlider;

import java.text.DecimalFormat;

@SuppressWarnings("removal")
public class FlatSlider extends ExtendedSlider implements IConfigFormsButton {
    private static final ResourceLocation BUTTON_TEXTURE =
        ResourceLocation.fromNamespaceAndPath(YesSteveModel.MOD_ID, "texture/roulette.png");
    private static final DecimalFormat DECIMAL_FORMAT = new DecimalFormat("#.##");
    private final AnimatableEntity<?> animatableEntity;
    private final long expressionGeneration;
    private final ConfigActionRoute route;

    public FlatSlider(int x, int y, Component prefix, double currentValue, AnimatableEntity<?> animatableEntity,
        long expressionGeneration, ConfigActionRoute route, double step, double min, double max) {
        super(x, y, 115, 15, prefix, Component.empty(), min, max, currentValue, step, 0, true);
        this.animatableEntity = animatableEntity;
        this.expressionGeneration = expressionGeneration;
        this.route = route;
    }

    @Override
    protected void applyValue() {
        var value = (float)getValue();
        try {
            ClientModelActions.submitConfigFloat(animatableEntity, expressionGeneration, route, value);
        } catch (RuntimeException exception) {
            YesSteveModel.LOGGER.error(exception);
        }
    }

    @Override
    public String getValueString() {
        return DECIMAL_FORMAT.format(this.getValue());
    }

    public void setDisplayedValue(double value) {
        // Projection refresh must not write the observed value back to Molang.
        this.setValue(value);
    }

}
