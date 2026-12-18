package com.proxify.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import org.lwjgl.glfw.GLFW;

public final class ModKeyBindings {

    private static final String CATEGORY = "key.categories.proxify";

    public static final KeyMapping TOGGLE_BROADCAST = new KeyMapping(
            "key.proxify.toggle",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_K,
            CATEGORY
    );

    public static final KeyMapping OPEN_SETTINGS = new KeyMapping(
            "key.proxify.settings",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_O,
            CATEGORY
    );

    public static final KeyMapping VOLUME_UP = new KeyMapping(
            "key.proxify.volume_up",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            InputConstants.UNKNOWN.getValue(),
            CATEGORY
    );

    public static final KeyMapping VOLUME_DOWN = new KeyMapping(
            "key.proxify.volume_down",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            InputConstants.UNKNOWN.getValue(),
            CATEGORY
    );

    public static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(TOGGLE_BROADCAST);
        event.register(OPEN_SETTINGS);
        event.register(VOLUME_UP);
        event.register(VOLUME_DOWN);
    }

    private ModKeyBindings() {
    }
}
