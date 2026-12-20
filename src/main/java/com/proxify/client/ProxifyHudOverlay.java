package com.proxify.client;

import com.proxify.ModConfig;
import com.proxify.ProxifyMod;
import com.proxify.audio.WasapiCaptureManager;
import com.proxify.voicechat.ProxifyVoiceChatPlugin;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;

public final class ProxifyHudOverlay {

    private static final ResourceLocation HUD_LAYER_ID =
            ResourceLocation.fromNamespaceAndPath(ProxifyMod.MOD_ID, "hud");

    public static void onRegisterGuiLayers(RegisterGuiLayersEvent event) {
        event.registerAboveAll(HUD_LAYER_ID, ProxifyHudOverlay::render);
    }

    public static void render(GuiGraphics guiGraphics, DeltaTracker deltaTracker) {
        if (!ModConfig.SHOW_HUD_STATUS.get() || !ProxifyMod.isBroadcastEnabled()) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.options.hideGui) {
            return;
        }

        WasapiCaptureManager manager = ProxifyMod.getCaptureManager();
        int volumePct = (int) Math.round(ModConfig.MUSIC_VOLUME.get() * 100.0);

        int dotColor;
        String label;
        switch (manager.getState()) {
            case CAPTURING -> {
                if (!ProxifyVoiceChatPlugin.isSvcMicThreadActive()) {
                    dotColor = 0xFFFFB020;
                    label = "Proxify (Check SVC Mic)";
                } else if (manager.isReceivingAudio()) {
                    dotColor = 0xFF1DB954; // Spotify green
                    label = "Proxify Live · " + volumePct + "%";
                } else {
                    dotColor = 0xFF56CCF2; // Soft blue while paused/silent
                    label = "Proxify Paused · " + volumePct + "%";
                }
            }
            case WAITING_FOR_PROCESS, STARTING -> {
                dotColor = 0xFFFFB020;
                label = "Waiting for " + manager.getCurrentProcessName() + "...";
            }
            case ERROR, UNSUPPORTED_OS -> {
                dotColor = 0xFFE53935;
                label = "Proxify Capture Error";
            }
            default -> {
                return;
            }
        }

        int x = 8;
        int y = 8;
        int textWidth = mc.font.width(label);
        int boxWidth = 16 + textWidth + 6;
        int boxHeight = 16;

        guiGraphics.fill(x, y, x + boxWidth, y + boxHeight, 0x99121212);
        guiGraphics.fill(x + 5, y + 5, x + 11, y + 11, dotColor);
        guiGraphics.drawString(mc.font, label, x + 15, y + 4, 0xFFF2F2F2, false);
    }

    private ProxifyHudOverlay() {
    }
}
