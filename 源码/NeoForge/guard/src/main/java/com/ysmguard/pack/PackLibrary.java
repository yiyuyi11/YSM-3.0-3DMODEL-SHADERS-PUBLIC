package com.ysmguard.pack;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The client's packs: every {@code *.ysmpack} of one directory, opened read-only once, indexed by container and chunk
 * type, read with positional reads (thread-safe). A file whose header or index is damaged is skipped as a whole. When
 * several files hold the same chunk, the newest file comes first.
 */
public final class PackLibrary implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PackLibrary.class);
    private static final HexFormat HEX = HexFormat.of();

    /** One stored (encrypted) chunk in one pack file. */
    public record Slot(Path file, FileChannel channel, String modelId, int size, long offset) {
        public byte[] read() throws IOException {
            var data = new byte[size];
            var buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining())
                if (channel.read(buffer, offset + buffer.position()) < 0)
                    throw new EOFException("Pack file ends early: " + file);
            return data;
        }
    }

    private final List<FileChannel> channels;
    private final Map<String, Map<String, List<Slot>>> byContainer;
    private final int chunks;

    private PackLibrary(List<FileChannel> channels, Map<String, Map<String, List<Slot>>> byContainer, int chunks) {
        this.channels = channels;
        this.byContainer = byContainer;
        this.chunks = chunks;
    }

    /** Opens every pack file of {@code directory}; a missing directory is an empty library. */
    public static PackLibrary open(Path directory) {
        var files = new ArrayList<Path>();
        if (Files.isDirectory(directory)) {
            try (DirectoryStream<Path> listing = Files.newDirectoryStream(directory, "*" + PackFormat.EXTENSION)) {
                for (var file : listing)
                    if (Files.isRegularFile(file))
                        files.add(file);
            } catch (IOException | RuntimeException failure) {
                LOG.warn("ysmguard: cannot list model packs in {}: {}", directory, failure.toString());
            }
        }
        files.sort(Comparator.comparing(PackLibrary::modified).reversed().thenComparing(Path::toString));
        var channels = new ArrayList<FileChannel>();
        var byContainer = new HashMap<String, Map<String, List<Slot>>>();
        var chunks = 0;
        for (var file : files) {
            FileChannel channel = null;
            try {
                channel = FileChannel.open(file, StandardOpenOption.READ);
                var entries = readIndex(channel);
                for (var entry : entries)
                    byContainer.computeIfAbsent(HEX.formatHex(entry.containerId()), ignored -> new HashMap<>())
                        .computeIfAbsent(entry.type(), ignored -> new ArrayList<>())
                        .add(new Slot(file, channel, entry.modelId(), entry.size(), entry.offset()));
                channels.add(channel);
                chunks += entries.size();
                LOG.info("ysmguard: model pack {}: {} chunks", file, entries.size());
            } catch (IOException | RuntimeException failure) {
                LOG.warn("ysmguard: ignoring damaged model pack {}: {}", file, failure.toString());
                closeQuietly(channel);
            }
        }
        var frozen = new HashMap<String, Map<String, List<Slot>>>();
        byContainer.forEach((container, types) -> {
            var copy = new HashMap<String, List<Slot>>();
            types.forEach((type, slots) -> copy.put(type, List.copyOf(slots)));
            frozen.put(container, Map.copyOf(copy));
        });
        return new PackLibrary(List.copyOf(channels), Map.copyOf(frozen), chunks);
    }

    static List<PackFormat.Entry> readIndex(FileChannel channel) throws IOException {
        var size = channel.size();
        if (size < PackFormat.HEADER_BYTES)
            throw new IOException("Not a ysmguard pack");
        var header = PackFormat.parseHeader(readAt(channel, 0, PackFormat.HEADER_BYTES), size);
        var index = readAt(channel, PackFormat.HEADER_BYTES, (int)header.indexBytes());
        return PackFormat.parseIndex(header, index, size);
    }

    private static byte[] readAt(FileChannel channel, long position, int length) throws IOException {
        var buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining())
            if (channel.read(buffer, position + buffer.position()) < 0)
                throw new EOFException("Pack file ends early");
        return buffer.array();
    }

    /** Chunk type → stored chunks of one container (newest file first); empty when no pack has it. */
    public Map<String, List<Slot>> container(byte[] containerId) {
        return byContainer.getOrDefault(HEX.formatHex(containerId), Map.of());
    }

    public int files() {
        return channels.size();
    }

    public int containers() {
        return byContainer.size();
    }

    public int chunks() {
        return chunks;
    }

    @Override
    public void close() {
        channels.forEach(PackLibrary::closeQuietly);
    }

    private static FileTime modified(Path file) {
        try {
            return Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException unknown) {
            return FileTime.fromMillis(0);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel == null)
            return;
        try {
            channel.close();
        } catch (IOException ignored) {
            // Read-only.
        }
    }
}
