package dev.rewind;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;

/**
 * Sits right before vanilla's "packet_handler" in the client connection's pipeline.
 *  - While recording, every decoded clientbound packet is copied to the {@link Recorder}.
 *  - While a replay is playing, real server traffic is swallowed in both directions so the
 *    host (singleplayer) world can't interfere with the replayed world.
 */
public final class PipelineHook extends ChannelDuplexHandler {
    private static final String NAME = "rewind_hook";

    public static void install(Connection connection) {
        ChannelPipeline pipeline = connection.channel().pipeline();
        if (pipeline.get(NAME) == null && pipeline.get("packet_handler") != null) {
            pipeline.addBefore("packet_handler", NAME, new PipelineHook());
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg instanceof Packet<?> packet) {
            if (ReplayPlayer.isActive()) {
                return; // drop live traffic while replaying
            }
            Recorder recorder = Recorder.current();
            if (recorder != null) {
                try {
                    recorder.onServerPacket(packet);
                } catch (Throwable t) {
                    Rewind.LOGGER.error("Rewind: failed to record packet", t);
                }
            }
        }
        ctx.fireChannelRead(msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (msg instanceof Packet<?> && ReplayPlayer.isActive()) {
            promise.setSuccess(); // drop outbound traffic while replaying
            return;
        }
        ctx.write(msg, promise);
    }
}
