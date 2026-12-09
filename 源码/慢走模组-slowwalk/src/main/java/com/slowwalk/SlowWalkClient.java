package com.slowwalk;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.Locale;
import net.minecraft.client.AttackIndicatorStatus;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraftforge.client.event.MovementInputUpdateEvent;
import net.minecraftforge.client.event.RegisterGuiOverlaysEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.client.settings.KeyConflictContext;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import org.lwjgl.glfw.GLFW;

/**
 * Client side: the key, the on/off state, the movement input scale and the hotbar hint.
 *
 * <p>Sprint and slow walk exclude each other. While slow walk scales the input, a running sprint is stopped and no new
 * one starts (double-tap forward, or a held / toggled sprint key: see LocalPlayerMixin), and a fresh press of the
 * sprint key turns slow walk off, so the player can run at once.
 */
public final class SlowWalkClient {
    private static final KeyMapping KEY = new KeyMapping("key.slowwalk", KeyConflictContext.IN_GAME,
        InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_N, "key.categories.slowwalk");
    private static final Component HINT = Component.translatable("hud.slowwalk");

    /** Slow walk is switched on: toggled on, or its key is held in hold mode. */
    private static boolean on;
    /** This tick's movement input was scaled: on, and walking (not sneaking, swimming, flying, ...). */
    private static boolean applied;
    /**
     * Toggle mode: the key went down in game. It toggles when the key comes up with the window still focused, so
     * Alt+Tab (focus is lost before the release) does not toggle.
     */
    private static boolean tapPending;
    /** Hold mode: the sprint key ended slow walk while the key was held; cleared when the key is released. */
    private static boolean holdCancelled;
    private static boolean sprintWasDown;

    private SlowWalkClient() {
    }

    static void init(IEventBus modBus) {
        modBus.addListener(SlowWalkClient::registerKey);
        modBus.addListener(SlowWalkClient::registerHint);
        MinecraftForge.EVENT_BUS.addListener(SlowWalkClient::onClientTick);
        MinecraftForge.EVENT_BUS.addListener(SlowWalkClient::onMovementInput);
    }

    /** Whether sprint starts are blocked: read by LocalPlayerMixin in LocalPlayer.aiStep, after onMovementInput. */
    public static boolean blocksSprint() {
        return applied;
    }

    private static void registerKey(RegisterKeyMappingsEvent event) {
        event.register(KEY);
    }

    private static void registerHint(RegisterGuiOverlaysEvent event) {
        event.registerAbove(VanillaGuiOverlay.HOTBAR.id(), "hint", SlowWalkClient::renderHint);
    }

    private static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.START) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        boolean sprintDown = mc.options.keySprint.isDown();
        // Only while slow walk is in effect: swimming or flying with slow walk paused, the sprint key does its usual job.
        boolean sprintPressed = sprintDown && !sprintWasDown && applied;
        sprintWasDown = sprintDown;
        boolean pressed = false;
        while (KEY.consumeClick()) {
            pressed = true;
        }
        LocalPlayer player = mc.player;
        if (player == null) {
            on = applied = tapPending = holdCancelled = false;
            return;
        }
        boolean keyDown = KEY.isDown();
        if (SlowWalkConfig.HOLD_MODE.get()) {
            tapPending = false;
            holdCancelled = keyDown && (holdCancelled || sprintPressed);
            on = keyDown && !holdCancelled;
        } else {
            holdCancelled = false;
            tapPending |= pressed;
            if (!mc.isWindowActive() || mc.screen != null) {
                tapPending = false;
            } else if (tapPending && !keyDown) {
                tapPending = false;
                set(player, !on, false);
            }
            if (on && sprintPressed) {
                set(player, false, true);
            }
        }
        if (!on) {
            applied = false;
        }
    }

    private static void set(LocalPlayer player, boolean value, boolean bySprint) {
        on = value;
        Component message = value
            ? Component.translatable("message.slowwalk.on",
                String.format(Locale.ROOT, "%.2f", SlowWalkConfig.WALK_SPEED.get()))
            : Component.translatable(bySprint ? "message.slowwalk.off_sprint" : "message.slowwalk.off");
        player.displayClientMessage(message, true);
    }

    /** Fired in LocalPlayer.aiStep right after the keys are read, before the sprint checks and the move. */
    private static void onMovementInput(MovementInputUpdateEvent event) {
        applied = false;
        if (!on || !(event.getEntity() instanceof LocalPlayer player)) {
            return;
        }
        Input input = event.getInput();
        // Vanilla movement while sneaking or crawling, swimming, flying, riding, gliding or using an item.
        if (input.shiftKeyDown || player.isMovingSlowly() || player.isSwimming() || player.getAbilities().flying
            || player.isPassenger() || player.isFallFlying() || player.isUsingItem()) {
            return;
        }
        applied = true;
        if (player.isSprinting()) {
            player.setSprinting(false);
        }
        float scale = SpeedMath.inputScale(input.leftImpulse, input.forwardImpulse,
            SpeedMath.factor(SlowWalkConfig.WALK_SPEED.get()));
        input.leftImpulse *= scale;
        input.forwardImpulse *= scale;
    }

    private static void renderHint(ForgeGui gui, GuiGraphics graphics, float partialTick, int width, int height) {
        // Only vanilla members: ForgeGui.getFont()/getMinecraft() are not in every Forge 47.x (NoSuchMethodError on 47.4.29).
        Minecraft mc = Minecraft.getInstance();
        if (!on || mc.options.hideGui || mc.player == null || !SlowWalkConfig.SHOW_HUD.get()) {
            return;
        }
        Font font = mc.font;
        // Beside the hotbar on the main-hand side (the offhand slot sits on the other side), past the attack indicator
        // when that is drawn there, centred on the hotbar's height. Grey while paused (sneaking, swimming, ...).
        int gap = mc.options.attackIndicator().get() == AttackIndicatorStatus.HOTBAR ? 28 : 6;
        int x = mc.player.getMainArm() == HumanoidArm.LEFT
            ? width / 2 - 91 - gap - font.width(HINT)
            : width / 2 + 91 + gap;
        graphics.drawString(font, HINT, x, height - 15, applied ? 0xFFFFFF : 0x808080);
    }
}
