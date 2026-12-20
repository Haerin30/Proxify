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

    // Speech detection threshold (RMS of isolated microphone PCM frame) for auto-ducking
    private static final double SPEECH_RMS_THRESHOLD = 650.0;
    private static final int DUCK_HOLD_FRAMES = 18; // ~360 ms hold after user stops speaking

    private static volatile boolean pluginLoaded = false;
    private static volatile boolean connected = false;
    private static volatile long lastMergeEventMs = 0L;
    private static volatile long lastMergedMusicMs = 0L;
    private static volatile int testToneFramesRemaining = 0;

    private boolean loggedMergeActive = false;
    private boolean loggedMusicStreaming = false;
    private double testTonePhase = 0.0;

    // Auto-ducking state: track the exact frame we just injected in onMergeClientSound so we can
    // subtract it in onClientSound (which fires AFTER onMergeClientSound with combined audio).
    private short[] lastInjectedFrame = null;
    private int duckHoldCounter = 0;
    private double currentDuckGain = 1.0;

    @Override
    public String getPluginId() {
        return ProxifyMod.MOD_ID;
    }

    @Override
    public void initialize(VoicechatApi api) {
        pluginLoaded = true;
        LOGGER.info("[Proxify] Simple Voice Chat plugin initialized");
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(ClientVoicechatConnectionEvent.class, this::onConnection);
        registration.registerEvent(MergeClientSoundEvent.class, this::onMergeClientSound);
        registration.registerEvent(ClientSoundEvent.class, this::onClientSound);
    }

    public static boolean isPluginLoaded() {
        return pluginLoaded;
    }

    public static boolean isConnected() {
        return connected;
    }

    /**
     * True if Simple Voice Chat's MicThread is actively polling MergeClientSoundEvent.
     * If false while connected, the player likely has no microphone selected or SVC is disabled.
     */
    public static boolean isSvcMicThreadActive() {
        return (System.currentTimeMillis() - lastMergeEventMs) < 1000L;
    }

    public static boolean isActivelyStreamingToSvc() {
        return (System.currentTimeMillis() - lastMergedMusicMs) < 500L;
    }

    /**
     * Triggers a 1-second 440 Hz chime straight into MergeClientSoundEvent to test SVC playback
     * independently of Spotify / WASAPI capture.
     */
    public static void triggerTestTone() {
        testToneFramesRemaining = 50; // 50 * 20 ms = 1.0 second
    }

    private void onConnection(ClientVoicechatConnectionEvent event) {
        connected = event.isConnected();
        LOGGER.info("[Proxify] Simple Voice Chat connection state: {}", connected ? "CONNECTED" : "DISCONNECTED");

        if (connected) {
            if (ModConfig.AUTO_START.get() && !ProxifyMod.isBroadcastEnabled()) {
                ProxifyMod.setBroadcastEnabled(true);
            }
        } else {
            duckHoldCounter = 0;
            currentDuckGain = 1.0;
            lastInjectedFrame = null;
            loggedMergeActive = false;
            loggedMusicStreaming = false;
        }
    }

    private void onMergeClientSound(MergeClientSoundEvent event) {
        lastMergeEventMs = System.currentTimeMillis();
        lastInjectedFrame = null;

        if (!loggedMergeActive) {
            loggedMergeActive = true;
            LOGGER.info("[Proxify] Simple Voice Chat MicThread is active (receiving MergeClientSoundEvent)");
        }

        // Built-in diagnostic test tone (works even if Spotify is paused)
        if (testToneFramesRemaining > 0) {
            testToneFramesRemaining--;
            short[] tone = generateTestToneFrame(testToneFramesRemaining);
            lastInjectedFrame = tone;
            event.mergeAudio(tone);
            lastMergedMusicMs = System.currentTimeMillis();
            return;
        }

        if (!ProxifyMod.isBroadcastEnabled()) {
            duckHoldCounter = 0;
            currentDuckGain = 1.0;
            return;
        }

        VoicechatClientApi api = event.getVoicechat();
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
        int peak = 0;
        for (int i = 0; i < frame.length; i++) {
            int sample = (int) Math.round(frame[i] * totalGain);
            if (sample > Short.MAX_VALUE) {
                sample = Short.MAX_VALUE;
            } else if (sample < Short.MIN_VALUE) {
                sample = Short.MIN_VALUE;
            }
            scaled[i] = (short) sample;
            int abs = sample == Short.MIN_VALUE ? Short.MAX_VALUE : Math.abs(sample);
            if (abs > peak) {
                peak = abs;
            }
        }

        lastInjectedFrame = scaled;
        event.mergeAudio(scaled);
        if (peak > 4) {
            lastMergedMusicMs = System.currentTimeMillis();
            if (!loggedMusicStreaming) {
                loggedMusicStreaming = true;
                LOGGER.info("[Proxify] Streaming captured audio into Simple Voice Chat (peak={})", peak);
            }
        }
    }

    /**
     * Fires AFTER onMergeClientSound with combined (mic + merged) audio.
     * Subtract our own injected frame so Spotify never ducks itself!
     */
    private void onClientSound(ClientSoundEvent event) {
        short[] injected = this.lastInjectedFrame;
        this.lastInjectedFrame = null;

        if (!ModConfig.AUTO_DUCKING.get() || !ProxifyMod.isBroadcastEnabled()) {
            duckHoldCounter = 0;
            return;
        }

        short[] combined = event.getRawAudio();
        if (combined == null || combined.length == 0) {
            return;
        }

        double sumSquares = 0.0;
        if (injected != null && injected.length == combined.length) {
            for (int i = 0; i < combined.length; i++) {
                int micOnly = combined[i] - injected[i];
                sumSquares += (double) micOnly * micOnly;
            }
        } else {
            for (short s : combined) {
                sumSquares += (double) s * s;
            }
        }

        double micRms = Math.sqrt(sumSquares / combined.length);
        if (micRms >= SPEECH_RMS_THRESHOLD) {
            duckHoldCounter = DUCK_HOLD_FRAMES;
        }
    }

    private short[] generateTestToneFrame(int framesLeft) {
        short[] out = new short[WasapiCaptureManager.FRAME_SAMPLES];
        double freq = framesLeft > 25 ? 523.25 : 659.25; // pleasant two-note chime (C5 -> E5)
        double step = 2.0 * Math.PI * freq / WasapiCaptureManager.SAMPLE_RATE;
        double amplitude = 7000.0 * Math.min(1.0, Math.max(0.25, ModConfig.MUSIC_VOLUME.get()));
        for (int i = 0; i < out.length; i++) {
            out[i] = (short) Math.round(Math.sin(testTonePhase) * amplitude);
            testTonePhase += step;
            if (testTonePhase > 2.0 * Math.PI) {
                testTonePhase -= 2.0 * Math.PI;
            }
        }
        return out;
    }
}
