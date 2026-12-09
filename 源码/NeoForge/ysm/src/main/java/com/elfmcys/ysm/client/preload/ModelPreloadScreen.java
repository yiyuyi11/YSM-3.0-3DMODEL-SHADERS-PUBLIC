package com.elfmcys.ysm.client.preload;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * The blocking preload step ({@link ModelPreloadSession}): progress x / N, the models in progress, elapsed time and
 * failures, and a skip button. Escape does not close it; the session closes it when done or skipped.
 */
public final class ModelPreloadScreen extends Screen {
    private static final int BAR_WIDTH = 240;
    private final ModelPreloadSession session;

    ModelPreloadScreen(ModelPreloadSession session) {
        super(Component.translatable("gui.yes_steve_model.preload.title"));
        this.session = session;
    }

    ModelPreloadSession session() {
        return session;
    }

    @Override
    protected void init() {
        addRenderableWidget(Button.builder(Component.translatable("gui.yes_steve_model.preload.skip"), button -> {
            session.skip();
            if (minecraft != null)
                minecraft.setScreen(null);
        }).bounds(width / 2 - 50, height / 2 + 50, 100, 20).build());
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics, mouseX, mouseY, partialTick);
        var center = width / 2;
        var top = height / 2 - 50;
        graphics.drawCenteredString(font, title, center, top, 0xFFFFFF);
        var total = Math.max(1, session.total());
        var finished = Math.min(session.finished(), total);
        graphics.drawCenteredString(font, Component.translatable("gui.yes_steve_model.preload.progress", finished,
            session.total()), center, top + 16, 0xFFFFFF);
        var left = center - BAR_WIDTH / 2;
        graphics.fill(left - 1, top + 29, left + BAR_WIDTH + 1, top + 37, 0xFF808080);
        graphics.fill(left, top + 30, left + BAR_WIDTH, top + 36, 0xFF000000);
        graphics.fill(left, top + 30, left + BAR_WIDTH * finished / total, top + 36, 0xFF80FF80);
        var line = top + 44;
        for (var path : session.inProgress()) {
            graphics.drawCenteredString(font, Component.translatable("gui.yes_steve_model.preload.current",
                font.plainSubstrByWidth(path, BAR_WIDTH + 60)), center, line, 0xA0A0A0);
            line += 10;
        }
        graphics.drawCenteredString(font, Component.translatable("gui.yes_steve_model.preload.detail",
            session.elapsedSeconds(), session.failed()), center, height / 2 + 36, 0x808080);
        // Screen.render in 1.21 draws its background before the widgets.
        for (var widget : renderables) widget.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
