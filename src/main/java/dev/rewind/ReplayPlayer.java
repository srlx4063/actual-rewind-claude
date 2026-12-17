package dev.rewind;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.Registries;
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
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Path;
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

    /** Folder name of the built-in flat world that replays are played inside. */
    public static final String HOST_ID = "RewindReplayHost";

    private static Path pendingReplay;
    private static String pendingOrigin;

    /** Folder name of the singleplayer world we're in, or null if not in one. */
    private static String currentWorldId(Minecraft mc) {
        try {
            if (mc.level == null || mc.getSingleplayerServer() == null) return null;
            return mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT)
                    .normalize().getFileName().toString();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Watch a replay from anywhere (title screen or inside a world). Replays always play inside the
     * built-in host world; if you're somewhere else we switch there first and switch back afterwards.
     */
    public static void start(Path file) {
        Minecraft mc = Minecraft.getInstance();
        if (current != null) {
            Rewind.message("Exit the current replay first.");
            return;
        }
        Recorder.stop();

        String here = currentWorldId(mc);
        if (mc.level != null && here == null) {
            Rewind.message("Leave the server first, replays are watched from a singleplayer world.");
            return;
        }
        if (HOST_ID.equals(here)) {
            begin(file, null);
            return;
        }

        // Not in the host world: remember where we came from, leave, and open the host world.
        pendingReplay = file;
        pendingOrigin = here;
        Rewind.message("Switching to the replay world...");
        if (mc.level != null) {
            if (!quitToTitle(mc)) {
                pendingReplay = null;
                pendingOrigin = null;
                return;
            }
        }
        openHost(mc);
    }

    /** Called every client tick: starts a queued replay once the host world has finished loading. */
    public static void tickPending() {
        if (pendingReplay == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null) return;
        if (!HOST_ID.equals(currentWorldId(mc))) return;
        if (mc.player.tickCount < 40) return; // let the world finish loading
        Path file = pendingReplay;
        String origin = pendingOrigin;
        pendingReplay = null;
        pendingOrigin = null;
        begin(file, origin);
    }

    private static void openHost(Minecraft mc) {
        try {
            if (mc.getLevelSource().levelExists(HOST_ID)) {
                mc.createWorldOpenFlows().openWorld(HOST_ID, () -> {
                    pendingReplay = null;
                    pendingOrigin = null;
                    mc.setScreen(new TitleScreen());
                });
            } else {
                LevelSettings settings = new LevelSettings("Rewind Replay Host", GameType.CREATIVE, false,
                        Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
                mc.createWorldOpenFlows().createFreshLevel(HOST_ID, settings,
                        new WorldOptions(0L, false, false),
                        registries -> registries.registryOrThrow(Registries.WORLD_PRESET)
                                .getHolderOrThrow(WorldPresets.FLAT).value().createWorldDimensions(),
                        new TitleScreen());
            }
        } catch (Throwable t) {
            Rewind.LOGGER.error("Rewind: could not open or create the replay world", t);
            pendingReplay = null;
            pendingOrigin = null;
            Rewind.message("Could not create the replay world. Make a flat creative world with the folder name "
                    + HOST_ID + " and try again.");
        }
    }

    /** Save and quit to title using the game's own pause-menu button. @return false if it couldn't. */
    private static boolean quitToTitle(Minecraft mc) {
        if (mc.level == null) return true;
        PauseScreen pause = new PauseScreen(true);
        mc.setScreen(pause);
        String label = Component.translatable("menu.returnToMenu").getString();
        for (GuiEventListener child : pause.children()) {
            if (child instanceof Button button && button.getMessage().getString().equals(label)) {
                button.onPress(); // vanilla save-and-quit, which also stops the integrated server
                return true;
            }
        }
        mc.level.disconnect();
        mc.disconnect(new GenericMessageScreen(Component.translatable("menu.savingLevel")));
        mc.setScreen(new TitleScreen());
        return true;
    }

    /** Loads the file in the background, then starts playback on the main thread (we're in the host world). */
    private static void begin(Path file, String origin) {
        Minecraft mc = Minecraft.getInstance();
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
                    if (mc.level == null || mc.getSingleplayerServer() == null) return;
                    if (data.frames.isEmpty()) {
                        Rewind.message("That replay is empty.");
                        return;
                    }
                    ReplayPlayer player = new ReplayPlayer(mc, data, origin);
                    current = player;
                    player.seek(0);
                }));
    }

    /** Leaves the replay: back to the world you came from, or to the title screen. */
    public static void exit() {
        Minecraft mc = Minecraft.getInstance();
        ReplayPlayer replay = current;
        if (replay == null) return;
        current = null; // stop swallowing network traffic
        quitToTitle(mc);
        if (replay.worldId != null) {
            // Reload the world you were in from disk, so the server re-sends everything (modded entities included).
            try {
                mc.createWorldOpenFlows().openWorld(replay.worldId, () -> mc.setScreen(new TitleScreen()));
            } catch (Throwable t) {
                Rewind.LOGGER.error("Rewind: could not reopen the world", t);
            }
        }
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

    private final String worldId;

    private ReplayPlayer(Minecraft mc, ReplayFile.Data data, String worldId) {
        this.mc = mc;
        this.data = data;
        this.worldId = worldId;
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
