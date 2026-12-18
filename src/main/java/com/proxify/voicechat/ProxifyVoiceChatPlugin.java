package com.proxify.voicechat;

import com.proxify.ModConfig;
import com.proxify.ProxifyMod;
import com.proxify.audio.WasapiCaptureManager;
import de.maxhenkel.voicechat.api.ForgeVoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatClientApi;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.events.ClientSoundEvent;
import de.maxhenkel.voicechat.api.events.ClientVoicechatConnectionEvent;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.MergeClientSoundEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@ForgeVoicechatPlugin
public final class ProxifyVoiceChatPlugin implements VoicechatPlugin {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProxifyVoiceChatPlugin.class);

    // Speech detection threshold (RMS of 16-bit PCM mic frame) for auto-ducking
    private static final double SPEECH_RMS_THRESHOLD = 450.0;
    private static final int DUCK_HOLD_FRAMES = 18; // ~360 ms hold after user stops speaking

    private static volatile VoicechatClientApi clientApi;
    private static volatile boolean connected = false;

    private volatile int duckHoldCounter = 0;
    private double currentDuckGain = 1.0;

    @Override
    public String getPluginId() {
        return ProxifyMod.MOD_ID;
    }

    @Override
    public void initialize(VoicechatApi api) {
        LOGGER.info("Proxify voice chat plugin initialized");
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(ClientVoicechatConnectionEvent.class, this::onConnection);
        registration.registerEvent(ClientSoundEvent.class, this::onClientSound);
        registration.registerEvent(MergeClientSoundEvent.class, this::onMergeClientSound);
    }

    public static boolean isConnected() {
        return connected;
    }

    private void onConnection(ClientVoicechatConnectionEvent event) {
        connected = event.isConnected();
        clientApi = event.getVoicechat();

        if (connected) {
            if (ModConfig.AUTO_START.get() && !ProxifyMod.isBroadcastEnabled()) {
                ProxifyMod.setBroadcastEnabled(true);
            }
        } else {
            duckHoldCounter = 0;
            currentDuckGain = 1.0;
        }
    }

    private void onClientSound(ClientSoundEvent event) {
        if (!ModConfig.AUTO_DUCKING.get() || !ProxifyMod.isBroadcastEnabled()) {
            duckHoldCounter = 0;
            return;
        }

        short[] micAudio = event.getRawAudio();
        if (micAudio == null || micAudio.length == 0) {
            return;
        }

        double sumSquares = 0.0;
        for (short s : micAudio) {
            sumSquares += (double) s * s;
        }
        double rms = Math.sqrt(sumSquares / micAudio.length);

        if (rms >= SPEECH_RMS_THRESHOLD) {
            duckHoldCounter = DUCK_HOLD_FRAMES;
        }
    }

    private void onMergeClientSound(MergeClientSoundEvent event) {
        if (!ProxifyMod.isBroadcastEnabled()) {
            return;
        }

        VoicechatClientApi api = clientApi;
        if (api != null) {
            if (api.isDisabled()) {
                return;
            }
            if (!ModConfig.PLAY_WHILE_MUTED.get() && api.isMuted()) {
                return;
            }
        }

        WasapiCaptureManager manager = ProxifyMod.getCaptureManager();
        short[] frame = manager.pollFrame();
        if (frame == null) {
            return;
        }

        // Smoothly adjust auto-ducking multiplier (fast attack, gentle release)
        double targetDuck = 1.0;
        if (ModConfig.AUTO_DUCKING.get() && duckHoldCounter > 0) {
            duckHoldCounter--;
            targetDuck = ModConfig.DUCKING_LEVEL.get();
        }

        if (targetDuck < currentDuckGain) {
            currentDuckGain += (targetDuck - currentDuckGain) * 0.45;
        } else {
            currentDuckGain += (targetDuck - currentDuckGain) * 0.12;
        }

        double totalGain = ModConfig.MUSIC_VOLUME.get() * currentDuckGain;
        if (totalGain <= 0.001) {
            return;
        }

        short[] scaled = new short[frame.length];
        for (int i = 0; i < frame.length; i++) {
            int sample = (int) Math.round(frame[i] * totalGain);
            if (sample > Short.MAX_VALUE) {
                sample = Short.MAX_VALUE;
            } else if (sample < Short.MIN_VALUE) {
                sample = Short.MIN_VALUE;
            }
            scaled[i] = (short) sample;
        }

        event.mergeAudio(scaled);
    }
}
