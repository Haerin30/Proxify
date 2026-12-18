package com.proxify;

import com.proxify.audio.WasapiCaptureManager;
import com.proxify.client.ModKeyBindings;
import com.proxify.client.ProxifyHudOverlay;
import com.proxify.client.ProxifySettingsScreen;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

@Mod(value = ProxifyMod.MOD_ID, dist = Dist.CLIENT)
public final class ProxifyMod {

    public static final String MOD_ID = "proxify";
    private static final Logger LOGGER = LoggerFactory.getLogger(ProxifyMod.class);

    private static final WasapiCaptureManager CAPTURE_MANAGER = new WasapiCaptureManager();
    private static final AtomicBoolean BROADCAST_ENABLED = new AtomicBoolean(false);

    public ProxifyMod(IEventBus modEventBus, ModContainer modContainer) {
        modContainer.registerConfig(net.neoforged.fml.config.ModConfig.Type.CLIENT, ModConfig.SPEC);
        modContainer.registerExtensionPoint(
                IConfigScreenFactory.class,
                (container, parent) -> new ProxifySettingsScreen(parent)
        );

        modEventBus.addListener(ModKeyBindings::onRegisterKeyMappings);
        modEventBus.addListener(ProxifyHudOverlay::onRegisterGuiLayers);

        NeoForge.EVENT_BUS.addListener(this::onClientTick);
        NeoForge.EVENT_BUS.addListener(this::onGameShuttingDown);

        Runtime.getRuntime().addShutdownHook(new Thread(CAPTURE_MANAGER::stop, "Proxify-Shutdown"));
        LOGGER.info("Proxify client mod loaded");
    }

    public static WasapiCaptureManager getCaptureManager() {
        return CAPTURE_MANAGER;
    }

    public static boolean isBroadcastEnabled() {
        return BROADCAST_ENABLED.get();
    }

    public static void setBroadcastEnabled(boolean enabled) {
        if (enabled) {
            if (!WasapiCaptureManager.isWindows()) {
                BROADCAST_ENABLED.set(false);
                showActionBar(Component.translatable("message.proxify.not_windows")
                        .withStyle(ChatFormatting.RED));
                return;
            }
            BROADCAST_ENABLED.set(true);
            CAPTURE_MANAGER.start(ModConfig.TARGET_PROCESS.get());
        } else {
            BROADCAST_ENABLED.set(false);
            CAPTURE_MANAGER.stop();
        }
    }

    public static void toggleBroadcast() {
        boolean next = !isBroadcastEnabled();
        setBroadcastEnabled(next);
        if (isBroadcastEnabled()) {
            showActionBar(Component.translatable("message.proxify.enabled")
                    .withStyle(ChatFormatting.GREEN));
        } else if (WasapiCaptureManager.isWindows()) {
            showActionBar(Component.translatable("message.proxify.disabled")
                    .withStyle(ChatFormatting.GRAY));
        }
    }

    public static void adjustVolume(double delta) {
        double current = ModConfig.MUSIC_VOLUME.get();
        double updated = Math.max(0.0, Math.min(1.5, Math.round((current + delta) * 20.0) / 20.0));
        ModConfig.MUSIC_VOLUME.set(updated);
        ModConfig.SPEC.save();
        int pct = (int) Math.round(updated * 100.0);
        showActionBar(Component.translatable("message.proxify.volume", pct)
                .withStyle(ChatFormatting.AQUA));
    }

    private static void showActionBar(Component message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.displayClientMessage(message, true);
        }
    }

    private void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }

        while (ModKeyBindings.TOGGLE_BROADCAST.consumeClick()) {
            toggleBroadcast();
        }

        while (ModKeyBindings.OPEN_SETTINGS.consumeClick()) {
            mc.setScreen(new ProxifySettingsScreen(mc.screen));
        }

        while (ModKeyBindings.VOLUME_UP.consumeClick()) {
            adjustVolume(0.05);
        }

        while (ModKeyBindings.VOLUME_DOWN.consumeClick()) {
            adjustVolume(-0.05);
        }
    }

    private void onGameShuttingDown(GameShuttingDownEvent event) {
        BROADCAST_ENABLED.set(false);
        CAPTURE_MANAGER.stop();
    }
}
