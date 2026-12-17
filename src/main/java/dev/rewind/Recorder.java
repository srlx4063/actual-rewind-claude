package dev.rewind;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.yggdrasil.ProfileResult;
import com.mojang.datafixers.util.Pair;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheCenterPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundSetTimePacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Records a session. Because you can press record at any moment, the recording starts with a
 * synthetic "snapshot" (login, chunks, entities, players) built from the client's current state,
 * followed by every clientbound packet the server sends afterwards, plus per-tick samples of your
 * own player (the server never sends you your own movement).
 *
 * In the replay your own player is spawned as an ordinary remote player (with a remapped UUID so it
 * can coexist with the viewer), and the viewer is a free-flying spectator camera.
 */
public final class Recorder {
    /** Entity id given to the viewer's camera player inside a replay. */
    public static final int CAMERA_ID = Integer.MAX_VALUE - 7;

    private static final ReplayFile.Frame POISON = new ReplayFile.Frame(-2, new byte[0]);
    private static volatile Recorder current;

    public static Recorder current() {
        return current;
    }

    /** @return an error message, or null on success. */
    public static String start() {
        Minecraft mc = Minecraft.getInstance();
        if (current != null) return "Already recording.";
        if (ReplayPlayer.isActive()) return "Can't record while watching a replay.";
        if (mc.level == null || mc.player == null || mc.getConnection() == null) return "Join a world first.";
        try {
            String stamp = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss").format(new Date());
            Path dir = mc.gameDirectory.toPath().resolve("rewind-replays");
            Recorder r = new Recorder(mc, dir.resolve(stamp + ".rewind"));
            current = r; // from here on, live packets are buffered until the snapshot is written
            r.takeSnapshot();
            return null;
        } catch (Throwable t) {
            Rewind.LOGGER.error("Rewind: failed to start recording", t);
            current = null;
            return "Failed to start: " + t;
        }
    }

    /** @return the saved file, or null if nothing was recording. */
    public static Path stop() {
        Recorder r = current;
        if (r == null) return null;
        current = null;
        return r.finish();
    }

    // ------------------------------------------------------------------------------------------

    private final Minecraft mc;
    private final RegistryAccess registries;
    private final Path path;
    private final BlockingQueue<ReplayFile.Frame> queue = new LinkedBlockingQueue<>();
    private final List<ReplayFile.Frame> pending = new ArrayList<>();
    private final Thread writerThread;
    private boolean snapshotDone;
    private volatile int tick;

    // last sampled state of the local player
    private double lx, ly, lz;
    private float lyRot, lxRot, lHead;
    private final EnumMap<EquipmentSlot, ItemStack> lastEquipment = new EnumMap<>(EquipmentSlot.class);

    private Recorder(Minecraft mc, Path path) throws IOException {
        this.mc = mc;
        this.registries = mc.level.registryAccess();
        this.path = path;
        ReplayFile.Writer writer = new ReplayFile.Writer(path);
        this.writerThread = new Thread(() -> {
            try (ReplayFile.Writer w = writer) {
                while (true) {
                    ReplayFile.Frame f = queue.poll(2, TimeUnit.SECONDS);
                    if (f == null) {
                        w.flush();
                        continue;
                    }
                    if (f == POISON) break;
                    w.write(f);
                }
            } catch (Exception e) {
                Rewind.LOGGER.error("Rewind: writer thread failed", e);
            }
        }, "Rewind-Writer");
        this.writerThread.setDaemon(true);
        this.writerThread.start();
    }

    public int ticks() {
        return tick;
    }

    private Path finish() {
        queue.add(POISON);
        try {
            writerThread.join(15_000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return path;
    }

    // ------------------------------------------------------------------------------------------
    // live packets (called from the netty thread)

    public void onServerPacket(Packet<?> packet) {
        if (packet instanceof BundlePacket<?> bundle) {
            for (Packet<?> sub : bundle.subPackets()) {
                onServerPacket(sub);
            }
            return;
        }
        if (PacketCodecs.NEVER_RECORD.contains(packet.getClass().getSimpleName())) return;
        submit(packet);
    }

    private void submit(Packet<?> packet) {
        byte[] data;
        try {
            data = PacketCodecs.encode(packet, registries);
        } catch (Throwable t) {
            Rewind.LOGGER.debug("Rewind: could not encode {}", packet.getClass().getSimpleName(), t);
            return;
        }
        ReplayFile.Frame frame = new ReplayFile.Frame(tick, data);
        synchronized (this) {
            if (snapshotDone) queue.add(frame);
            else pending.add(frame);
        }
    }

    // ------------------------------------------------------------------------------------------
    // per tick (main thread)

    public void onClientTick() {
        tick++;
        LocalPlayer me = mc.player;
        if (me == null || mc.level == null) return;

        if (me.getX() != lx || me.getY() != ly || me.getZ() != lz || me.getYRot() != lyRot || me.getXRot() != lxRot) {
            submit(new ClientboundTeleportEntityPacket(me));
            lx = me.getX();
            ly = me.getY();
            lz = me.getZ();
            lyRot = me.getYRot();
            lxRot = me.getXRot();
        }
        if (me.getYHeadRot() != lHead) {
            submit(new ClientboundRotateHeadPacket(me, headByte(me)));
            lHead = me.getYHeadRot();
        }
        List<SynchedEntityData.DataValue<?>> dirty = me.getEntityData().packDirty();
        if (dirty != null && !dirty.isEmpty()) {
            submit(new ClientboundSetEntityDataPacket(me.getId(), dirty));
        }
        List<Pair<EquipmentSlot, ItemStack>> changed = null;
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            ItemStack now = me.getItemBySlot(slot);
            ItemStack before = lastEquipment.get(slot);
            if (before == null) before = ItemStack.EMPTY;
            if (!ItemStack.matches(now, before)) {
                if (changed == null) changed = new ArrayList<>();
                changed.add(Pair.of(slot, now.copy()));
                lastEquipment.put(slot, now.copy());
            }
        }
        if (changed != null) {
            submit(new ClientboundSetEquipmentPacket(me.getId(), changed));
        }
        if (me.swinging && me.swingTime == 0) {
            submit(new ClientboundAnimatePacket(me, me.swingingArm == InteractionHand.OFF_HAND ? 3 : 0));
        }
    }

    private static byte headByte(Entity e) {
        return (byte) Mth.floor(e.getYHeadRot() * 256.0F / 360.0F);
    }

    // ------------------------------------------------------------------------------------------
    // snapshot (main thread)

    private void takeSnapshot() {
        List<Packet<?>> snapshot = buildSnapshot(true);
        synchronized (this) {
            for (Packet<?> p : snapshot) {
                try {
                    queue.add(new ReplayFile.Frame(0, PacketCodecs.encode(p, registries)));
                } catch (Throwable t) {
                    Rewind.LOGGER.warn("Rewind: skipping snapshot packet {}", p.getClass().getSimpleName(), t);
                }
            }
            snapshotDone = true;
            // packets that arrived while the snapshot was being built (may duplicate; all idempotent enough)
            for (ReplayFile.Frame f : pending) queue.add(f);
            pending.clear();
        }
        LocalPlayer me = mc.player;
        lx = me.getX();
        ly = me.getY();
        lz = me.getZ();
        lyRot = me.getYRot();
        lxRot = me.getXRot();
        lHead = me.getYHeadRot();

        // prime "last sent" equipment so the first tick doesn't resend it
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            lastEquipment.put(slot, me.getItemBySlot(slot).copy());
        }
        me.getEntityData().packDirty(); // clear dirty flags, the snapshot already has full state
    }

    /**
     * Builds a "login-like" packet list from the client's current world state.
     *
     * @param recording true: for a recording (viewer camera id, your player becomes a remote player);
     *                  false: to restore this same world onto the real local player after a replay.
     */
    static List<Packet<?>> buildSnapshot(boolean recording) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        LocalPlayer me = mc.player;
        ClientPacketListener conn = mc.getConnection();
        List<Packet<?>> out = new ArrayList<>();
        int viewDistance = Math.max(2, mc.options.getEffectiveRenderDistance());

        boolean flat = false; // only affects the sky horizon height in superflat worlds
        CommonPlayerSpawnInfo spawn = new CommonPlayerSpawnInfo(
                level.dimensionTypeRegistration(),
                level.dimension(),
                0L,
                mc.gameMode.getPlayerMode(),
                mc.gameMode.getPreviousPlayerMode(),
                level.isDebug(),
                flat,
                Optional.empty(),
                0);
        out.add(new ClientboundLoginPacket(
                recording ? CAMERA_ID : me.getId(), level.getLevelData().isHardcore(), Set.of(level.dimension()), 100,
                viewDistance, viewDistance, false, true, false, spawn, false));

        // where the viewer's camera starts: at the recorded player
        out.add(new ClientboundPlayerPositionPacket(
                me.getX(), me.getY(), me.getZ(), me.getYRot(), me.getXRot(), Set.of(), 0));

        out.add(new ClientboundSetTimePacket(level.getGameTime(), level.getDayTime(), true));
        out.add(new ClientboundGameEventPacket(ClientboundGameEventPacket.RAIN_LEVEL_CHANGE, level.getRainLevel(1.0F)));
        out.add(new ClientboundGameEventPacket(ClientboundGameEventPacket.THUNDER_LEVEL_CHANGE, level.getThunderLevel(1.0F)));

        // chunks
        ChunkPos center = me.chunkPosition();
        out.add(new ClientboundSetChunkCacheCenterPacket(center.x, center.z));
        for (int dx = -viewDistance; dx <= viewDistance; dx++) {
            for (int dz = -viewDistance; dz <= viewDistance; dz++) {
                LevelChunk chunk = level.getChunkSource().getChunk(center.x + dx, center.z + dz, ChunkStatus.FULL, false);
                if (chunk != null) {
                    out.add(new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null));
                }
            }
        }

        // tab list / player profiles (needed before player entities can spawn)
        List<ClientboundPlayerInfoUpdatePacket.Entry> entries = new ArrayList<>();
        Collection<PlayerInfo> onlinePlayers = recording ? conn.getOnlinePlayers() : List.<PlayerInfo>of();
        for (PlayerInfo info : onlinePlayers) {
            GameProfile profile = info.getProfile();
            if (profile.getId().equals(me.getUUID())) {
                profile = remapProfile(profile);
            }
            entries.add(new ClientboundPlayerInfoUpdatePacket.Entry(
                    profile.getId(), profile, true, info.getLatency(), info.getGameMode(),
                    info.getTabListDisplayName(), null));
        }
        if (recording && !entries.isEmpty()) {
            out.add(playerInfoPacket(
                    EnumSet.of(
                            ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER,
                            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LISTED,
                            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LATENCY,
                            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_GAME_MODE,
                            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME),
                    entries));
        }

        // entities
        List<Entity> all = new ArrayList<>();
        for (Entity e : level.entitiesForRendering()) {
            all.add(e);
        }
        for (Entity e : all) {
            if (e == me) continue;
            addEntity(out, e, e.getUUID());
        }
        if (recording) {
            addEntity(out, me, remapUuid(me.getUUID()));
        }
        for (Entity e : all) {
            if (e.isVehicle()) out.add(new ClientboundSetPassengersPacket(e));
        }
        return out;
    }

    /**
     * Vanilla only exposes constructors that take ServerPlayer objects, which don't exist on the client.
     * Build the packet with an empty player list, then swap in our own entries.
     */
    private static Packet<?> playerInfoPacket(EnumSet<ClientboundPlayerInfoUpdatePacket.Action> actions,
                                              List<ClientboundPlayerInfoUpdatePacket.Entry> entries) {
        ClientboundPlayerInfoUpdatePacket packet =
                new ClientboundPlayerInfoUpdatePacket(actions, List.<ServerPlayer>of());
        try {
            Field field = ClientboundPlayerInfoUpdatePacket.class.getDeclaredField("entries");
            field.setAccessible(true);
            field.set(packet, entries);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not build player info packet", e);
        }
        return packet;
    }

    private static void addEntity(List<Packet<?>> out, Entity e, UUID uuid) {
        int data = 0;
        if (e instanceof HangingEntity hanging) {
            data = hanging.getDirection().get3DDataValue();
        } else if (e instanceof FallingBlockEntity falling) {
            data = Block.getId(falling.getBlockState());
        }
        out.add(new ClientboundAddEntityPacket(
                e.getId(), uuid, e.getX(), e.getY(), e.getZ(), e.getXRot(), e.getYRot(),
                e.getType(), data, e.getDeltaMovement(), e.getYHeadRot()));

        List<SynchedEntityData.DataValue<?>> values = e.getEntityData().getNonDefaultValues();
        if (values != null && !values.isEmpty()) {
            out.add(new ClientboundSetEntityDataPacket(e.getId(), values));
        }
        if (e instanceof LivingEntity living) {
            List<Pair<EquipmentSlot, ItemStack>> equipment = new ArrayList<>();
            for (EquipmentSlot slot : EquipmentSlot.values()) {
                ItemStack stack = living.getItemBySlot(slot);
                if (!stack.isEmpty()) equipment.add(Pair.of(slot, stack.copy()));
            }
            if (!equipment.isEmpty()) {
                out.add(new ClientboundSetEquipmentPacket(e.getId(), equipment));
            }
            out.add(new ClientboundRotateHeadPacket(e, headByte(e)));
        }
    }

    /** The recorded player must not share a UUID with the viewer's own player inside the replay. */
    private static UUID remapUuid(UUID id) {
        return new UUID(id.getMostSignificantBits() ^ 0x5EED5EED5EEDL, id.getLeastSignificantBits());
    }

    private static GameProfile remapProfile(GameProfile original) {
        GameProfile copy = new GameProfile(remapUuid(original.getId()), original.getName());
        copy.getProperties().putAll(original.getProperties()); // keeps the skin
        if (!copy.getProperties().containsKey("textures")) {
            // Singleplayer profiles often carry no skin data (the game looks it up by UUID, which
            // fails for our remapped UUID). First reuse the signed profile the game already fetched
            // at startup (no network request), then fall back to asking Mojang.
            try {
                GameProfile own = Minecraft.getInstance().getGameProfile();
                if (own != null && own.getId().equals(original.getId())) {
                    copy.getProperties().putAll(own.getProperties());
                }
            } catch (Throwable t) {
                Rewind.LOGGER.warn("Rewind: could not read the game's own profile", t);
            }
        }
        if (!copy.getProperties().containsKey("textures")) {
            try {
                ProfileResult result = Minecraft.getInstance()
                        .getMinecraftSessionService().fetchProfile(original.getId(), true);
                if (result != null) {
                    copy.getProperties().putAll(result.profile().getProperties());
                }
            } catch (Throwable t) {
                Rewind.LOGGER.warn("Rewind: could not fetch skin data, recorded player may show a default skin", t);
            }
        }
        Rewind.LOGGER.info("Rewind: recorded player skin data found: {}", copy.getProperties().containsKey("textures"));
        return copy;
    }
}
