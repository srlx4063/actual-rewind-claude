package dev.rewind;

import net.minecraft.SharedConstants;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipException;

/**
 * On-disk format (.rewind):
 *   8 bytes  magic "REWIND01"
 *   gzip stream of:
 *     UTF   minecraft version
 *     long  start time (epoch ms)
 *     repeated: int tick, int length, byte[length] packet   (packet = id + payload, play protocol, clientbound)
 *     int   -1 (end marker; a missing marker from a crash is tolerated)
 */
public final class ReplayFile {
    private static final byte[] MAGIC = "REWIND01".getBytes(StandardCharsets.US_ASCII);

    private ReplayFile() {}

    public record Frame(int tick, byte[] data) {}

    public static final class Data {
        public final Path path;
        public final String mcVersion;
        public final List<Frame> frames;
        public final int lastTick;

        Data(Path path, String mcVersion, List<Frame> frames, int lastTick) {
            this.path = path;
            this.mcVersion = mcVersion;
            this.frames = frames;
            this.lastTick = lastTick;
        }
    }

    public static final class Writer implements Closeable {
        private final DataOutputStream out;

        public Writer(Path path) throws IOException {
            Files.createDirectories(path.getParent());
            OutputStream file = new BufferedOutputStream(Files.newOutputStream(path), 1 << 16);
            file.write(MAGIC);
            GZIPOutputStream gzip = new GZIPOutputStream(file, 1 << 16, true);
            this.out = new DataOutputStream(gzip);
            out.writeUTF(SharedConstants.getCurrentVersion().getName());
            out.writeLong(System.currentTimeMillis());
        }

        public void write(Frame frame) throws IOException {
            out.writeInt(frame.tick());
            out.writeInt(frame.data().length);
            out.write(frame.data());
        }

        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            out.writeInt(-1);
            out.close();
        }
    }

    public static Data read(Path path) throws IOException {
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(path))) {
            byte[] magic = raw.readNBytes(MAGIC.length);
            if (!Arrays.equals(magic, MAGIC)) {
                throw new IOException("Not a Rewind replay file: " + path.getFileName());
            }
            DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw, 1 << 16), 1 << 16));
            String version = in.readUTF();
            in.readLong();
            List<Frame> frames = new ArrayList<>();
            int last = 0;
            try {
                while (true) {
                    int tick = in.readInt();
                    if (tick < 0) break;
                    int len = in.readInt();
                    byte[] data = new byte[len];
                    in.readFully(data);
                    frames.add(new Frame(tick, data));
                    last = Math.max(last, tick);
                }
            } catch (EOFException | ZipException truncated) {
                // Recording was cut off (crash / force close). Use what we have.
            }
            return new Data(path, version, frames, last);
        }
    }
}
