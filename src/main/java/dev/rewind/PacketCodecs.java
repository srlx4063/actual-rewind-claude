package dev.rewind;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.GameProtocols;

import java.util.Set;

/** Encodes / decodes clientbound play packets with the vanilla protocol codec. */
public final class PacketCodecs {
    private PacketCodecs() {}

    private static RegistryAccess cachedAccess;
    private static StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> cachedCodec;

    /** Packets that are never written to a recording. */
    public static final Set<String> NEVER_RECORD = Set.of(
            "ClientboundCustomPayloadPacket",
            "ClientboundKeepAlivePacket",
            "ClientboundPingPacket",
            "ClientboundDisconnectPacket",
            "ClientboundStartConfigurationPacket",
            "ClientboundResourcePackPushPacket",
            "ClientboundResourcePackPopPacket",
            "ClientboundTransferPacket",
            "ClientboundCookieRequestPacket",
            "ClientboundStoreCookiePacket"
    );

    /** Packets that are skipped during playback because they would affect the viewer's own player/UI. */
    public static final Set<String> NEVER_PLAY = Set.of(
            "ClientboundKeepAlivePacket",
            "ClientboundPingPacket",
            "ClientboundDisconnectPacket",
            "ClientboundStartConfigurationPacket",
            "ClientboundCustomPayloadPacket",
            "ClientboundResourcePackPushPacket",
            "ClientboundResourcePackPopPacket",
            "ClientboundTransferPacket",
            "ClientboundCookieRequestPacket",
            "ClientboundStoreCookiePacket",
            "ClientboundServerDataPacket",
            // inventory / menus
            "ClientboundOpenScreenPacket",
            "ClientboundOpenBookPacket",
            "ClientboundOpenSignEditorPacket",
            "ClientboundHorseScreenOpenPacket",
            "ClientboundContainerClosePacket",
            "ClientboundContainerSetContentPacket",
            "ClientboundContainerSetDataPacket",
            "ClientboundContainerSetSlotPacket",
            "ClientboundSetCarriedItemPacket",
            "ClientboundCooldownPacket",
            // the viewer is a spectator camera, not the recorded player
            "ClientboundPlayerAbilitiesPacket",
            "ClientboundSetHealthPacket",
            "ClientboundSetExperiencePacket",
            "ClientboundSetCameraPacket",
            "ClientboundPlayerLookAtPacket",
            "ClientboundMoveVehiclePacket",
            "ClientboundPlayerCombatKillPacket",
            // chat / advancements / misc UI noise
            "ClientboundPlayerChatPacket",
            "ClientboundDisguisedChatPacket",
            "ClientboundDeleteChatPacket",
            "ClientboundUpdateAdvancementsPacket",
            "ClientboundSelectAdvancementsTabPacket",
            "ClientboundAwardStatsPacket",
            "ClientboundRecipePacket",
            "ClientboundPlaceGhostRecipePacket",
            "ClientboundCommandsPacket",
            "ClientboundCommandSuggestionsPacket",
            "ClientboundUpdateRecipesPacket",
            "ClientboundTabListPacket",
            "ClientboundStopSoundPacket"
    );

    public static synchronized StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> codec(RegistryAccess access) {
        if (access != cachedAccess || cachedCodec == null) {
            cachedCodec = GameProtocols.CLIENTBOUND_TEMPLATE
                    .bind(RegistryFriendlyByteBuf.decorator(access))
                    .codec();
            cachedAccess = access;
        }
        return cachedCodec;
    }

    @SuppressWarnings("unchecked")
    public static byte[] encode(Packet<?> packet, RegistryAccess access) {
        ByteBuf buf = Unpooled.buffer();
        try {
            codec(access).encode(buf, (Packet<? super ClientGamePacketListener>) packet);
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            buf.release();
        }
    }

    public static Packet<?> decode(byte[] data, RegistryAccess access) {
        ByteBuf buf = Unpooled.wrappedBuffer(data);
        try {
            return codec(access).decode(buf);
        } finally {
            buf.release();
        }
    }
}
