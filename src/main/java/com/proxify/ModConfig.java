package com.proxify;

import net.neoforged.neoforge.common.ModConfigSpec;

public final class ModConfig {

    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.BooleanValue AUTO_START;
    public static final ModConfigSpec.ConfigValue<String> TARGET_PROCESS;
    public static final ModConfigSpec.DoubleValue MUSIC_VOLUME;
    public static final ModConfigSpec.BooleanValue PLAY_WHILE_MUTED;
    public static final ModConfigSpec.BooleanValue AUTO_DUCKING;
    public static final ModConfigSpec.DoubleValue DUCKING_LEVEL;
    public static final ModConfigSpec.BooleanValue SHOW_HUD_STATUS;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();

        builder.comment("Proxify Client Configuration").push("general");

        AUTO_START = builder
                .comment("Automatically start capturing music when joining a voice chat server.")
                .define("autoStart", false);

        TARGET_PROCESS = builder
                .comment("Windows executable name to capture via WASAPI Process Loopback (default: Spotify.exe).")
                .define("targetProcess", "Spotify.exe");

        MUSIC_VOLUME = builder
                .comment("Broadcast volume multiplier for captured music (0.0 = silent, 0.65 = 65%, 2.0 = 200%).")
                .defineInRange("musicVolume", 0.65, 0.0, 2.0);

        PLAY_WHILE_MUTED = builder
                .comment("Keep broadcasting music even when your Simple Voice Chat microphone is muted.")
                .define("playWhileMuted", true);

        AUTO_DUCKING = builder
                .comment("Automatically lower music volume while you are speaking into your microphone.")
                .define("autoDucking", true);

        DUCKING_LEVEL = builder
                .comment("Volume multiplier applied to music while auto-ducking is active (0.05 to 1.0).")
                .defineInRange("duckingLevel", 0.30, 0.05, 1.0);

        SHOW_HUD_STATUS = builder
                .comment("Show a subtle HUD badge in the top-left corner while broadcasting.")
                .define("showHudStatus", true);

        builder.pop();
        SPEC = builder.build();
    }

    private ModConfig() {
    }
}
