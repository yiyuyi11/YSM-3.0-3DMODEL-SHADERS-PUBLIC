package com.elfmcys.ysm.client.gui;

import com.elfmcys.ysm.model.catalog.source.ModelCatalogSources;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

public class OpenModelFolderScreen extends ModelScreen {
    private final PlayerModelScreen screen;

    protected OpenModelFolderScreen(PlayerModelScreen screen) {
        super(Component.literal("Open Model Folder"), screen);
        this.screen = screen;
    }

    @Override
    protected void init() {
        int x = (width - 310) / 2;
        int y = height / 2 + 60;
        this.clearWidgets();
        this.addRenderableWidget(
            Button.builder(Component.translatable("gui.yes_steve_model.open_model_folder.open"), b -> {
                Util.getPlatform().openFile(ModelCatalogSources.modelsPath().toFile());
            }).bounds(x, y, 150, 20).build());
        this.addRenderableWidget(Button.builder(Component.translatable("gui.yes_steve_model.model.return"), b -> {
            showScreen(this.screen);
        }).bounds(x + 160, y, 150, 20).build());
    }

    @Override
    public void render(GuiGraphics graphics, int pMouseX, int pMouseY, float pPartialTick) {
        renderBackground(graphics, pMouseX, pMouseY, pPartialTick);
        graphics.drawWordWrap(font, Component.translatable("gui.yes_steve_model.open_model_folder.tips"),
            (width - 400) / 2, height / 2 - 80, 400, 0XFFFFFF);
        // Screen.render in 1.21 draws its background before the widgets.
        for (var widget : renderables) widget.render(graphics, pMouseX, pMouseY, pPartialTick);
    }
}
