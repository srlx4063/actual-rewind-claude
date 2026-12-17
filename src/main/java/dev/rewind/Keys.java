package dev.rewind;

import net.minecraft.client.KeyMapping;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import org.lwjgl.glfw.GLFW;

public final class Keys {
    private Keys() {}

    private static final String CATEGORY = "key.categories.rewind";

    public static final KeyMapping RECORD = new KeyMapping("key.rewind.record", GLFW.GLFW_KEY_F9, CATEGORY);
    public static final KeyMapping MENU = new KeyMapping("key.rewind.menu", GLFW.GLFW_KEY_F10, CATEGORY);
    public static final KeyMapping PAUSE = new KeyMapping("key.rewind.pause", GLFW.GLFW_KEY_K, CATEGORY);
    public static final KeyMapping BACK = new KeyMapping("key.rewind.back", GLFW.GLFW_KEY_J, CATEGORY);
    public static final KeyMapping FORWARD = new KeyMapping("key.rewind.forward", GLFW.GLFW_KEY_L, CATEGORY);
    public static final KeyMapping SLOWER = new KeyMapping("key.rewind.slower", GLFW.GLFW_KEY_COMMA, CATEGORY);
    public static final KeyMapping FASTER = new KeyMapping("key.rewind.faster", GLFW.GLFW_KEY_PERIOD, CATEGORY);
    public static final KeyMapping EXIT = new KeyMapping("key.rewind.exit", GLFW.GLFW_KEY_O, CATEGORY);

    public static void register(RegisterKeyMappingsEvent event) {
        event.register(RECORD);
        event.register(MENU);
        event.register(PAUSE);
        event.register(BACK);
        event.register(FORWARD);
        event.register(SLOWER);
        event.register(FASTER);
        event.register(EXIT);
    }
}
