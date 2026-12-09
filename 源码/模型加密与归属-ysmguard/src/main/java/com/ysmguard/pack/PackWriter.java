package com.ysmguard.pack;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Writes a pack atomically: header, index and encrypted chunks go to a temp file next to the target ({@code .<name>-*.tmp},
 * never matched as a pack), which is forced to disk and then moved over the target. A failed export leaves the previous
 * pack untouched.
 */
public final class PackWriter {
    private PackWriter() {}

    /** The stored bytes of one chunk; read once, while the pack is written. */
    @FunctionalInterface
    public interface ChunkReader {
        byte[] read() throws IOException;
    }

    public record Chunk(String type, int size, ChunkReader reader) {}

    public record Container(byte[] containerId, String modelId, List<Chunk> chunks) {}

    /** {@code key_c} of a container; the writer wipes the returned array after use. */
    @FunctionalInterface
    public interface KeySource {
        byte[] key(byte[] containerId);
    }

    public record Result(int containers, int chunks, long bytes) {}

    public static Result write(Path target, List<Container> containers, KeySource keys) throws IOException {
        var entries = new ArrayList<PackFormat.Entry>();
        for (var container : containers)
            for (var chunk : container.chunks())
                entries.add(new PackFormat.Entry(container.containerId(), container.modelId(), chunk.type(),
                    chunk.size(), 0));
        // Offsets have a fixed width, so the index size is known before they are.
        var offset = (long)PackFormat.HEADER_BYTES + PackFormat.encodeIndex(entries).length;
        for (var i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            entries.set(i, new PackFormat.Entry(entry.containerId(), entry.modelId(), entry.type(), entry.size(), offset));
            offset += entry.size();
        }
        var index = PackFormat.encodeIndex(entries);
        if (entries.size() > PackFormat.MAX_ENTRIES || index.length > PackFormat.MAX_INDEX_BYTES)
            throw new IOException("Too many chunks for one pack: " + entries.size());
        target = target.toAbsolutePath();
        var directory = target.getParent();
        Files.createDirectories(directory);
        var prefix = "." + target.getFileName() + "-";
        deleteStale(directory, prefix);
        var temp = Files.createTempFile(directory, prefix, ".tmp");
        try {
            long bytes = 0;
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                writeFully(channel, PackFormat.header(entries.size(), index));
                writeFully(channel, index);
                for (var container : containers) {
                    var raw = keys.key(container.containerId());
                    var key = PackFormat.keySpec(raw);
                    Arrays.fill(raw, (byte)0);
                    for (var chunk : container.chunks()) {
                        byte[] data;
                        try {
                            data = chunk.reader().read();
                        } catch (IOException | RuntimeException failure) {
                            throw new IOException("Cannot read chunk " + chunk.type() + " of " + container.modelId(),
                                failure);
                        }
                        if (data.length != chunk.size())
                            throw new IOException("Chunk " + chunk.type() + " of " + container.modelId() + " has "
                                + data.length + " bytes, expected " + chunk.size());
                        PackFormat.crypt(key, PackFormat.chunkIv(container.containerId(), chunk.type()), data, 0,
                            data.length);
                        writeFully(channel, data);
                        bytes += data.length;
                    }
                }
                channel.force(true);
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return new Result(containers.size(), entries.size(), bytes);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // Removed at the next export.
            }
        }
    }

    private static void writeFully(FileChannel channel, byte[] data) throws IOException {
        var buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining())
            channel.write(buffer);
    }

    /** Temp files of an export that died with its process (one export runs at a time). */
    private static void deleteStale(Path directory, String prefix) {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, prefix + "*.tmp")) {
            for (var file : files)
                Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // Best effort; a leftover only costs disk space.
        }
    }
}
