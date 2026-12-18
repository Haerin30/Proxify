package com.proxify.client;

import com.proxify.ModConfig;
import com.proxify.ProxifyMod;
import com.proxify.audio.WasapiCaptureManager;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public final class ProxifySettingsScreen extends Screen {

    private static final int CONTENT_WIDTH = 240;
    private static final int ROW_HEIGHT = 20;
    private static final int ROW_GAP = 24;

    private final Screen parent;
    private Button broadcastButton;
    private EditBox processBox;

    public ProxifySettingsScreen(Screen parent) {
        super(Component.translatable("screen.proxify.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int left = (this.width - CONTENT_WIDTH) / 2;
        int y = Math.max(48, (this.height - 220) / 2);

        this.broadcastButton = addRenderableWidget(Button.builder(getBroadcastLabel(), btn -> {
            ProxifyMod.toggleBroadcast();
            btn.setMessage(getBroadcastLabel());
        }).bounds(left, y, CONTENT_WIDTH, ROW_HEIGHT).build());
        y += ROW_GAP;

        double initialVol = ModConfig.MUSIC_VOLUME.get();
        addRenderableWidget(new VolumeSlider(left, y, CONTENT_WIDTH, ROW_HEIGHT, initialVol / 1.5));
        y += ROW_GAP;

        addRenderableWidget(Button.builder(getAutoDuckLabel(), btn -> {
            boolean next = !ModConfig.AUTO_DUCKING.get();
            ModConfig.AUTO_DUCKING.set(next);
            ModConfig.SPEC.save();
            btn.setMessage(getAutoDuckLabel());
        }).bounds(left, y, CONTENT_WIDTH, ROW_HEIGHT).build());
        y += ROW_GAP;

        double initialDuck = ModConfig.DUCKING_LEVEL.get();
        addRenderableWidget(new DuckingSlider(left, y, CONTENT_WIDTH, ROW_HEIGHT, (initialDuck - 0.05) / 0.95));
        y += ROW_GAP;

        addRenderableWidget(Button.builder(getPlayWhileMutedLabel(), btn -> {
            boolean next = !ModConfig.PLAY_WHILE_MUTED.get();
            ModConfig.PLAY_WHILE_MUTED.set(next);
            ModConfig.SPEC.save();
            btn.setMessage(getPlayWhileMutedLabel());
        }).bounds(left, y, CONTENT_WIDTH, ROW_HEIGHT).build());
        y += ROW_GAP;

        addRenderableWidget(Button.builder(getHudLabel(), btn -> {
            boolean next = !ModConfig.SHOW_HUD_STATUS.get();
            ModConfig.SHOW_HUD_STATUS.set(next);
            ModConfig.SPEC.save();
            btn.setMessage(getHudLabel());
        }).bounds(left, y, CONTENT_WIDTH, ROW_HEIGHT).build());
        y += ROW_GAP + 10;

        int resetWidth = 52;
        int boxWidth = CONTENT_WIDTH - resetWidth - 4;
        this.processBox = new EditBox(
                this.font,
                left,
                y,
                boxWidth,
                ROW_HEIGHT,
                Component.translatable("screen.proxify.target_process")
        );
        this.processBox.setMaxLength(128);
        this.processBox.setValue(ModConfig.TARGET_PROCESS.get());
        addRenderableWidget(this.processBox);

        addRenderableWidget(Button.builder(Component.translatable("screen.proxify.reset_spotify"), btn -> {
            this.processBox.setValue("Spotify.exe");
            applyTargetProcess();
        }).bounds(left + boxWidth + 4, y, resetWidth, ROW_HEIGHT).build());
        y += ROW_GAP + 6;

        addRenderableWidget(Button.builder(Component.translatable("screen.proxify.done"), btn -> onClose())
                .bounds(left + 40, y, CONTENT_WIDTH - 80, ROW_HEIGHT)
                .build());
    }

    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);

        int centerX = this.width / 2;
        int titleY = Math.max(14, (this.height - 220) / 2 - 34);

        guiGraphics.drawCenteredString(this.font, this.title, centerX, titleY, 0xFFFFFF);
        guiGraphics.drawCenteredString(this.font, getLiveStatusComponent(), centerX, titleY + 14, 0xCCCCCC);

        if (this.processBox != null) {
            guiGraphics.drawString(
                    this.font,
                    Component.translatable("screen.proxify.target_process"),
                    this.processBox.getX(),
                    this.processBox.getY() - 10,
                    0xAAAAAA
            );
        }

        if (this.broadcastButton != null) {
            this.broadcastButton.setMessage(getBroadcastLabel());
        }
    }

    @Override
    public void onClose() {
        applyTargetProcess();
        if (this.minecraft != null) {
            this.minecraft.setScreen(this.parent);
        }
    }

    private void applyTargetProcess() {
        if (this.processBox == null) {
            return;
        }
        String value = this.processBox.getValue().trim();
        if (value.isEmpty()) {
            value = "Spotify.exe";
        }
        if (!value.equals(ModConfig.TARGET_PROCESS.get())) {
            ModConfig.TARGET_PROCESS.set(value);
            ModConfig.SPEC.save();
            ProxifyMod.getCaptureManager().restartIfRunning(value);
        }
    }

    private static Component getBroadcastLabel() {
        return ProxifyMod.isBroadcastEnabled()
                ? Component.translatable("screen.proxify.broadcast_on").withStyle(ChatFormatting.GREEN)
                : Component.translatable("screen.proxify.broadcast_off").withStyle(ChatFormatting.GRAY);
    }

    private static Component getAutoDuckLabel() {
        return ModConfig.AUTO_DUCKING.get()
                ? Component.translatable("screen.proxify.auto_ducking_on")
                : Component.translatable("screen.proxify.auto_ducking_off");
    }

    private static Component getPlayWhileMutedLabel() {
        return ModConfig.PLAY_WHILE_MUTED.get()
                ? Component.translatable("screen.proxify.play_while_muted_on")
                : Component.translatable("screen.proxify.play_while_muted_off");
    }

    private static Component getHudLabel() {
        return ModConfig.SHOW_HUD_STATUS.get()
                ? Component.translatable("screen.proxify.hud_on")
                : Component.translatable("screen.proxify.hud_off");
    }

    private static Component getLiveStatusComponent() {
        WasapiCaptureManager manager = ProxifyMod.getCaptureManager();
        return switch (manager.getState()) {
            case STOPPED -> Component.literal("● ")
                    .withStyle(ChatFormatting.DARK_GRAY)
                    .append(Component.translatable("status.proxify.stopped").withStyle(ChatFormatting.GRAY));
            case STARTING -> Component.literal("● ")
                    .withStyle(ChatFormatting.YELLOW)
                    .append(Component.translatable("status.proxify.starting").withStyle(ChatFormatting.YELLOW));
            case WAITING_FOR_PROCESS -> Component.literal("● ")
                    .withStyle(ChatFormatting.GOLD)
                    .append(Component.translatable("status.proxify.waiting", manager.getStatusDetail())
                            .withStyle(ChatFormatting.GOLD));
            case CAPTURING -> Component.literal("● ")
                    .withStyle(ChatFormatting.GREEN)
                    .append(Component.translatable("status.proxify.capturing", manager.getStatusDetail())
                            .withStyle(ChatFormatting.GREEN));
            case UNSUPPORTED_OS -> Component.literal("● ")
                    .withStyle(ChatFormatting.RED)
                    .append(Component.translatable("status.proxify.unsupported_os").withStyle(ChatFormatting.RED));
            case ERROR -> Component.literal("● ")
                    .withStyle(ChatFormatting.RED)
                    .append(Component.translatable("status.proxify.error", manager.getStatusDetail())
                            .withStyle(ChatFormatting.RED));
        };
    }

    private static final class VolumeSlider extends AbstractSliderButton {

        VolumeSlider(int x, int y, int width, int height, double normalizedValue) {
            super(x, y, width, height, Component.empty(), Math.max(0.0, Math.min(1.0, normalizedValue)));
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            int pct = (int) Math.round(this.value * 150.0);
            setMessage(Component.translatable("screen.proxify.volume", pct));
        }

        @Override
        protected void applyValue() {
            double vol = Math.round(this.value * 150.0) / 100.0;
            ModConfig.MUSIC_VOLUME.set(vol);
            ModConfig.SPEC.save();
        }
    }

    private static final class DuckingSlider extends AbstractSliderButton {

        DuckingSlider(int x, int y, int width, int height, double normalizedValue) {
            super(x, y, width, height, Component.empty(), Math.max(0.0, Math.min(1.0, normalizedValue)));
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            int pct = (int) Math.round((0.05 + this.value * 0.95) * 100.0);
            setMessage(Component.translatable("screen.proxify.ducking_level", pct));
        }

        @Override
        protected void applyValue() {
            double level = Math.round((0.05 + this.value * 0.95) * 100.0) / 100.0;
            ModConfig.DUCKING_LEVEL.set(level);
            ModConfig.SPEC.save();
        }
    }
}
