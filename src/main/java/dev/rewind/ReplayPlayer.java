package dev.rewind;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Plays a recording back inside a singleplayer "host" world.
 *
 * The recorded packets are fed straight into the client's packet listener (as if a server had sent
 * them), which swaps the host world for the recorded one. Real server traffic is dropped by
 * {@link PipelineHook} for the duration. The viewer becomes a spectator free-cam.
 */
public final class ReplayPlayer {
    private static volatile ReplayPlayer current;

    public static boolean isActive() {
        return current != null;
    }

    public static ReplayPlayer current() {
        return current;
    }

    /** Loads the file in the background, then starts playback on the main thread. */
    public static void start(Path file) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            Rewind.message("Load a singleplayer world first, then open the replay from inside it.");
            return;
        }
        if (!mc.isLocalServer()) {
            Rewind.message("Replays can only be watched from inside a singleplayer world.");
            return;
        }
        if (current != null) {
            Rewind.message("Exit the current replay first.");
            return;
        }
        Recorder.stop();
        mc.setScreen(null);
        Rewind.message("Loading replay...");
        CompletableFuture
                .supplyAsync(() -> {
                    try {
                        return ReplayFile.read(file);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                })
                .whenComplete((data, error) -> mc.execute(() -> {
                    if (error != null) {
                        Rewind.LOGGER.error("Rewind: failed to read replay", error);
                        Rewind.message("Could not read replay: " + error.getCause());
                        return;
                    }
                    if (mc.level == null || !mc.isLocalServer()) return;
                    if (data.frames.isEmpty()) {
                        Rewind.message("That replay is empty.");
                        return;
                    }
                    List<Packet<?>> restore;
                    try {
                        // Remember the host world so we can put you back in it when the replay ends.
                        restore = Recorder.buildSnapshot(false);
                    } catch (Throwable t) {
                        Rewind.LOGGER.warn("Rewind: could not snapshot the host world; exit will return to the title screen", t);
                        restore = null;
                    }
                    ReplayPlayer player = new ReplayPlayer(mc, data, restore);
                    current = player;
                    player.seek(0);
                }));
    }

    /** Leaves the replay and returns to the title screen (the host world is left unchanged on disk). */
    public static void exit() {
        Minecraft mc = Minecraft.getInstance();
        ReplayPlayer replay = current;
        if (replay == null) return;
        current = null; // stop swallowing network traffic
        if (mc.level == null) return;

        // Preferred: put the player back into the world they were in before the replay.
        if (replay.restore != null) {
            try {
                ClientPacketListener listener = mc.getConnection();
                if (listener != null) {
                    for (Packet<?> packet : replay.restore) {
                        handle(packet, listener);
                    }
                    mc.setScreen(null);
                    Rewind.message("Replay closed.");
                    return;
                }
            } catch (Throwable t) {
                Rewind.LOGGER.error("Rewind: could not restore the host world, quitting to title instead", t);
            }
        }

        // Use the game's own "Save and Quit to Title" button so we take exactly the vanilla exit path.
        PauseScreen pause = new PauseScreen(true);
        mc.setScreen(pause);
        String label = Component.translatable("menu.returnToMenu").getString();
        for (GuiEventListener child : pause.children()) {
            if (child instanceof Button button && button.getMessage().getString().equals(label)) {
                button.onPress();
                return;
            }
        }
        // Fallback if the button could not be found
        mc.level.disconnect();
        mc.disconnect(new GenericMessageScreen(Component.translatable("menu.savingLevel")));
        mc.setScreen(new TitleScreen());
    }

    /** Called when the connection closes for any reason. */
    public static void reset() {
        current = null;
    }

    // ------------------------------------------------------------------------------------------

    private final Minecraft mc;
    private final ReplayFile.Data data;
    private int index;        // next frame to apply
    private int position = -1; // last tick applied
    private boolean allowPosition;
    private boolean paused;
    private float speed = 1.0F;
    private float accumulator;

    private final List<Packet<?>> restore;

    private ReplayPlayer(Minecraft mc, ReplayFile.Data data, List<Packet<?>> restore) {
        this.mc = mc;
        this.data = data;
        this.restore = restore;
    }

    public int position() {
        return Math.max(0, position);
    }

    public int length() {
        return data.lastTick;
    }

    public boolean paused() {
        return paused;
    }

    public float speed() {
        return speed;
    }

    public void togglePause() {
        paused = !paused;
        if (!paused && position >= data.lastTick) {
            seek(0);
        }
    }

    public void changeSpeed(boolean faster) {
        float[] steps = {0.1F, 0.25F, 0.5F, 1.0F, 2.0F, 4.0F, 8.0F, 16.0F};
        int best = 0;
        for (int i = 0; i < steps.length; i++) {
            if (Math.abs(steps[i] - speed) < Math.abs(steps[best] - speed)) best = i;
        }
        best = Math.max(0, Math.min(steps.length - 1, best + (faster ? 1 : -1)));
        speed = steps[best];
    }

    public void skip(int ticks) {
        seek(position + ticks);
    }

    /** Called once per client tick. */
    public void tick() {
        if (paused) return;
        if (position >= data.lastTick) {
            paused = true;
            return;
        }
        accumulator += speed;
        int steps = (int) accumulator;
        accumulator -= steps;
        if (steps > 0) seek(position + steps);
    }

    public void seek(int target) {
        target = Math.max(0, Math.min(data.lastTick, target));
        Vec3 camPos = null;
        float camYaw = 0, camPitch = 0;
        boolean restart = target < position || position < 0;
        if (restart) {
            LocalPlayer p = mc.player;
            if (position >= 0 && p != null) {
                camPos = p.position();
                camYaw = p.getYRot();
                camPitch = p.getXRot();
            }
            index = 0;
            allowPosition = true;
        }
        while (index < data.frames.size() && data.frames.get(index).tick() <= target) {
            apply(data.frames.get(index++));
        }
        position = target;
        if (camPos != null && mc.player != null) {
            // keep the viewer's camera where it was when scrubbing backwards
            mc.player.setPos(camPos);
            mc.player.setYRot(camYaw);
            mc.player.setXRot(camPitch);
        }
    }

    private void apply(ReplayFile.Frame frame) {
        ClientPacketListener listener = mc.getConnection();
        if (listener == null || mc.level == null) return;

        Packet<?> packet;
        try {
            packet = PacketCodecs.decode(frame.data(), mc.level.registryAccess());
        } catch (Throwable t) {
            Rewind.LOGGER.debug("Rewind: could not decode a recorded packet", t);
            return;
        }

        if (PacketCodecs.NEVER_PLAY.contains(packet.getClass().getSimpleName())) return;
        if (packet instanceof ClientboundGameEventPacket event
                && event.getEvent() == ClientboundGameEventPacket.CHANGE_GAME_MODE) {
            return;
        }
        if (packet instanceof ClientboundPlayerPositionPacket) {
            // only honour the "put the camera at the recorded player" teleport right after a world load
            if (!allowPosition) return;
            allowPosition = false;
        }

        try {
            handle(packet, listener);
        } catch (Throwable t) {
            Rewind.LOGGER.warn("Rewind: error while replaying {}", packet.getClass().getSimpleName(), t);
        }

        if (packet instanceof ClientboundLoginPacket || packet instanceof ClientboundRespawnPacket) {
            onWorldReplaced();
        }
    }

    @SuppressWarnings("unchecked")
    private static void handle(Packet<?> packet, ClientPacketListener listener) {
        ((Packet<ClientGamePacketListener>) packet).handle(listener);
    }

    private void onWorldReplaced() {
        allowPosition = true;
        if (mc.gameMode != null) {
            mc.gameMode.setLocalMode(GameType.SPECTATOR);
        }
        if (mc.screen instanceof ReceivingLevelScreen) {
            mc.setScreen(null);
        }
    }
}
