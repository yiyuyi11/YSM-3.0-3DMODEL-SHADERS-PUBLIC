package com.elfmcys.ysm.model.catalog.source;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.SharedArrayBuffer;
import com.elfmcys.ysm.compatibility.AbiVersion;
import com.elfmcys.ysm.expression.frontend.MolangFrontend.SourceFailure;
import com.elfmcys.ysm.expression.frontend.MolangFrontend.SourceLocation;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.model.storage.StorageFileChannel;
import com.elfmcys.ysm.natives.Blake3;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;
import com.elfmcys.ysm.natives.NativeArchive;
import com.elfmcys.ysm.format.legacy.LegacyContainerHeader;
import org.jetbrains.annotations.Nullable;

/**
 * Change hints, never a proof of source payload integrity.
 *
 * <p>
 * A humanoid folder is a raw directory with neither ysm.json nor main.json and a humanoid model file at its root; the
 * parser imports it from its largest such file. Its hint (format {@value #HUMANOID_FOLDER_FORMAT}) holds the converted
 * cache version, the humanoid importer revision, the running YSM build ({@link Build}) and a manifest of every file in
 * the folder tree, sorted by relative path: path, size, modification time and a content digest. The digest is the
 * BLAKE3 of the whole file up to {@value #FULL_DIGEST_BYTES} bytes; for a larger file it is the BLAKE3 of its size and
 * its first and last {@value #SAMPLE_BYTES} bytes, so an edit inside a large file that keeps its size and modification
 * time goes unnoticed. Files outside the folder are not covered: an input the conversion takes from elsewhere can
 * change without changing the hint.
 */
final class SourceReuseObservation {
    /** Files up to this size enter a humanoid folder hint with a digest of their whole content. */
    static final int FULL_DIGEST_BYTES = 1 << 20;
    /** Larger files enter with a digest of their size and this many bytes from each end. */
    static final int SAMPLE_BYTES = 64 << 10;
    /** Hint format of humanoid folders; the other sources write format 4. */
    private static final int HUMANOID_FOLDER_FORMAT = 5;

    private SourceReuseObservation() {}

    static Optional<SharedArrayBuffer> capture(SourceObservation source) throws IOException {
        if (standardArchive(source)) {
            try (var archive = NativeArchive.open(source.logicalPath().toString())) {
                return capture(source, archive);
            }
        }
        return capture(source, null);
    }

    static boolean standardArchive(SourceObservation source) {
        return source.key().sourceKind() == ModelSourceKind.CURRENT_RAW_ARCHIVE
            && !source.logicalPath().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".ysm");
    }

    static SharedArrayBuffer retainDiagnostics(SharedArrayBuffer observation, List<RawModelDiagnostic> diagnostics)
        throws IOException {
        if (diagnostics.isEmpty()) {
            return observation;
        }
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.write(observation.array(), observation.arrayOffset(), observation.size());
            for (var diagnostic : diagnostics) {
                out.writeUTF(diagnostic.kind().name());
                var failure = diagnostic.sourceFailure();
                if (failure != null) {
                    writeString(out, failure.location().value());
                    out.writeInt(failure.segmentIndex());
                    out.writeInt(failure.sourceOffset());
                    writeString(out, failure.detail());
                }
            }
        }
        return ArrayBuffer.move(bytes.toByteArray()).shareArray();
    }

    static Optional<List<RawModelDiagnostic>> match(SharedArrayBuffer stored, SharedArrayBuffer observation) {
        // The observation already encodes its own shape. A diagnostic suffix cannot make a different source match.
        int mismatch = stored.nio().mismatch(observation.nio());
        if (mismatch == -1) {
            return Optional.of(List.of());
        }
        if (mismatch != observation.size() || stored.size() <= mismatch) {
            return Optional.empty();
        }
        var diagnostics = new ArrayList<RawModelDiagnostic>();
        var suffix =
            new ByteArrayInputStream(stored.array(), stored.arrayOffset() + mismatch, stored.size() - mismatch);
        try (var in = new DataInputStream(suffix)) {
            while (suffix.available() > 0) {
                var kind = RawModelDiagnostic.Kind.valueOf(in.readUTF());
                if (kind == RawModelDiagnostic.Kind.MOLANG_SYNTAX_DEGRADED) {
                    var location = new SourceLocation(readString(in));
                    var segment = in.readInt();
                    var offset = in.readInt();
                    diagnostics.add(
                        RawModelDiagnostic.molangSyntax(new SourceFailure(location, segment, offset, readString(in))));
                } else {
                    diagnostics.add(new RawModelDiagnostic(kind));
                }
            }
        } catch (IOException | IllegalArgumentException invalidRecord) {
            return Optional.empty();
        }
        return Optional.of(diagnostics);
    }

    private static void writeString(DataOutputStream out, String text) throws IOException {
        var utf8 = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(utf8.length);
        out.write(utf8);
    }

    private static String readString(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > in.available()) {
            throw new IOException("Invalid converted diagnostic string length");
        }
        return new String(in.readNBytes(size), StandardCharsets.UTF_8);
    }

    static Optional<SharedArrayBuffer> capture(SourceObservation source, NativeArchive archive) throws IOException {
        var kind = source.key().sourceKind();
        if (kind == ModelSourceKind.CURRENT_RAW_DIRECTORY && humanoidFolder(source.absolutePath()))
            return Optional.of(humanoidFolderHint(source));
        if (kind != ModelSourceKind.LEGACY_ARCHIVE && kind != ModelSourceKind.CURRENT_RAW_ARCHIVE
            && kind != ModelSourceKind.CURRENT_RAW_DIRECTORY)
            return Optional.empty();
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            // Raw manifests now derive model identity from version, so older observations must miss.
            out.writeInt(4);
            out.writeUTF(source.logicalPath().toString());
            out.writeUTF(source.absolutePath().toString());
            out.writeUTF(source.key().sourceKind().name());
            if (source.key().sourceKind() == ModelSourceKind.LEGACY_ARCHIVE) {
                try (var channel =
                    StorageFileChannel.open(source.absolutePath(), "legacy-footer", StandardOpenOption.READ)) {
                    if (channel.size() < 8)
                        throw new IOException("Legacy container has no checksum footer");
                    var footer = ByteBuffer.allocate(8);
                    channel.position(channel.size() - 8);
                    while (footer.hasRemaining())
                        if (channel.read(footer) < 0)
                            throw new IOException("Legacy footer changed while reading");
                    out.write(footer.array());
                }
            } else if (source.key().sourceKind() == ModelSourceKind.CURRENT_RAW_ARCHIVE) {
                if (standardArchive(source)) {
                    var members = archive.members();
                    if (members.stream().anyMatch(member -> member.name() == null || member.crc().isEmpty()))
                        return Optional.empty();
                    out.writeInt(members.size());
                    for (var member : members.stream()
                        .sorted(java.util.Comparator.comparing(NativeArchive.Member::name)).toList()) {
                        var name = member.name().getBytes(StandardCharsets.UTF_8);
                        out.writeInt(name.length);
                        out.write(name);
                        out.writeLong(member.size());
                        out.writeInt((int)member.crc().orElseThrow());
                    }
                } else {
                    out.write(LegacyContainerHeader.rawDigest(source.absolutePath()));
                }
            } else {
                var stamp = (SourceStamp.RawDirectory)source.stamp();
                out.write(stamp.metadataDigest().bytes());
                out.writeInt(stamp.fileCount());
                out.writeLong(stamp.totalBytes());
            }
        }
        return Optional.of(ArrayBuffer.move(bytes.toByteArray()).shareArray());
    }

    /** Mirrors the parser's choice: no ysm.json, no main.json and a regular humanoid model file at the root. */
    private static boolean humanoidFolder(Path root) throws IOException {
        if (!Files.notExists(root.resolve("ysm.json"), LinkOption.NOFOLLOW_LINKS)
            || !Files.notExists(root.resolve("main.json"), LinkOption.NOFOLLOW_LINKS))
            return false;
        try (var entries = Files.newDirectoryStream(root)) {
            for (var entry : entries) {
                if (ModelSourceDiscovery.isHumanoidModelFile(entry.getFileName().toString())
                    && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS))
                    return true;
            }
        }
        return false;
    }

    private static SharedArrayBuffer humanoidFolderHint(SourceObservation source) throws IOException {
        var root = source.absolutePath();
        var files = new ArrayList<TreeFile>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                throws IOException {
                rejectSpecial(directory, attributes);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                rejectSpecial(file, attributes);
                if (!attributes.isRegularFile())
                    throw new IOException("Unsupported entry in raw model source: " + file);
                var path = new StringJoiner("/");
                for (var segment : root.relativize(file))
                    path.add(segment.toString());
                files.add(new TreeFile(path.toString(), file, attributes.size(),
                    attributes.lastModifiedTime().toMillis()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                throw new IOException("Failed to observe raw model source entry: " + file, error);
            }
        });
        files.sort(Comparator.comparing(TreeFile::path));
        var buffer = new byte[files.stream().mapToInt(file -> digestBytes(file.size())).max().orElse(0)];
        var digest = new byte[Blake3.HASH_SIZE];
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(HUMANOID_FOLDER_FORMAT);
            out.writeUTF(source.logicalPath().toString());
            out.writeUTF(root.toString());
            out.writeUTF(source.key().sourceKind().name());
            out.writeUTF(AbiVersion.CONVERTED_CACHE);
            out.writeInt(ModelParser.HUMANOID_IMPORT_REVISION);
            out.write(Build.IDENTITY);
            out.writeInt(files.size());
            for (var file : files) {
                var name = file.path().getBytes(StandardCharsets.UTF_8);
                out.writeInt(name.length);
                out.write(name);
                out.writeLong(file.size());
                out.writeLong(file.lastModifiedMillis());
                try (var channel =
                    FileChannel.open(file.file(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    digest(channel, file.size(), buffer, digest);
                }
                out.write(digest);
            }
        }
        return ArrayBuffer.move(bytes.toByteArray()).shareArray();
    }

    private static void rejectSpecial(Path path, BasicFileAttributes attributes) throws IOException {
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Raw source observation cancelled");
        if (attributes.isSymbolicLink() || attributes.isOther())
            throw new IOException("Links and special entries are not allowed in model sources: " + path);
    }

    private static int digestBytes(long size) {
        return size <= FULL_DIGEST_BYTES ? (int)size : Long.BYTES + 2 * SAMPLE_BYTES;
    }

    /**
     * Writes to digest the BLAKE3 of the first size bytes of channel when size is at most FULL_DIGEST_BYTES, else of
     * size (eight bytes, big-endian) followed by the first and the last SAMPLE_BYTES; buffer holds digestBytes(size).
     */
    private static void digest(FileChannel channel, long size, byte[] buffer, byte[] digest) throws IOException {
        var length = digestBytes(size);
        if (size <= FULL_DIGEST_BYTES) {
            read(channel, buffer, 0, length, 0);
        } else {
            ByteBuffer.wrap(buffer).putLong(0, size);
            read(channel, buffer, Long.BYTES, SAMPLE_BYTES, 0);
            read(channel, buffer, Long.BYTES + SAMPLE_BYTES, SAMPLE_BYTES, size - SAMPLE_BYTES);
        }
        Blake3.computeHash(ArrayBuffer.borrow(buffer, 0, length), digest);
    }

    private static void read(FileChannel channel, byte[] buffer, int offset, int length, long position)
        throws IOException {
        var target = ByteBuffer.wrap(buffer, offset, length);
        while (target.hasRemaining()) {
            if (channel.read(target, position + target.position() - offset) < 0)
                throw new IOException("Model source changed while observing it");
        }
    }

    private record TreeFile(String path, Path file, long size, long lastModifiedMillis) {
    }

    /**
     * The running YSM build, resolved once per process: the Implementation-Version of the jar manifest and the digest
     * of the jar file under the large-file rule (its size and both {@value #SAMPLE_BYTES}-byte ends; the tail holds the
     * zip central directory's last entries with their CRCs and times, so a rebuild changes it while a copy keeps it).
     * The jar is this class's code source: a {@code file:} location on a plain class path, or the jar that Forge's
     * union file system location ({@code union:<jar path>#<n>!/}) names. Class directories (development runs and tests)
     * have neither, which leaves the converted cache version as the only build input.
     */
    private static final class Build {
        static final byte[] IDENTITY = identity();

        private static byte[] identity() {
            var version = Objects.toString(SourceReuseObservation.class.getPackage().getImplementationVersion(), "");
            var jar = jarDigest();
            YesSteveModel.LOGGER.info("Humanoid folder reuse keys take YSM version '{}' and jar digest {}", version,
                jar.length == 0 ? "(unavailable)" : HexFormat.of().formatHex(jar, 0, 8));
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeUTF(version);
                out.writeInt(jar.length);
                out.write(jar);
            } catch (IOException impossible) {
                throw new UncheckedIOException(impossible);
            }
            return bytes.toByteArray();
        }

        private static byte[] jarDigest() {
            try {
                var jar = jar();
                if (jar == null)
                    return new byte[0];
                try (var channel = FileChannel.open(jar, StandardOpenOption.READ)) {
                    var size = channel.size();
                    var digest = new byte[Blake3.HASH_SIZE];
                    digest(channel, size, new byte[digestBytes(size)], digest);
                    return digest;
                }
            } catch (IOException | URISyntaxException | RuntimeException unavailable) {
                YesSteveModel.LOGGER.debug("The YSM jar cannot be read for reuse keys", unavailable);
                return new byte[0];
            }
        }

        @Nullable
        private static Path jar() throws URISyntaxException {
            var source = SourceReuseObservation.class.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null)
                return null;
            var location = source.getLocation().toURI();
            Path jar = null;
            if ("file".equals(location.getScheme())) {
                jar = Path.of(location);
            } else if ("union".equals(location.getScheme()) && location.getPath() != null) {
                var path = location.getPath();
                var end = path.indexOf('!');
                var index = end < 0 ? -1 : path.lastIndexOf('#', end);
                if (index > 0)
                    jar = Path.of(new URI("file", null, path.substring(0, index), null));
            }
            return jar != null && Files.isRegularFile(jar) ? jar : null;
        }
    }
}
