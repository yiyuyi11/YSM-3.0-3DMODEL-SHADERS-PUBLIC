package com.elfmcys.ysm.model.catalog;

import com.elfmcys.ysm.natives.NativeArchive;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * The memory a raw model conversion reserves ({@link ConversionAdmission}), from the bytes of its source files and the
 * pixels of its textures. Sizes come from the directory listing or the archive's member table; pixels from image
 * headers in a directory, else (images in an archive, textures embedded in a VRM or glTF) one per byte.
 *
 * <p>
 * Calibrated on measured conversion peaks (live heap after a full collection plus native memory outside the JVM; Lili
 * PMX 650 MB, pelica VRM 610 MB, vivian PMX 745 MB, each with a full atlas): the heap holds one copy of every source
 * file read, the parsed mesh, its LOD levels and the generated animations; natively a conversion holds its texture
 * atlas (4 bytes per pixel, at most 4096 x 4096), the atlas's lossless WebP encode (the largest part, some 20 bytes per
 * atlas pixel while it runs) and its BC7 chain. Textures beyond one atlas are shrunk into it, so pixels count up to one
 * atlas.
 */
public record ConversionEstimate(long sourceBytes, long texturePixels) {
    /** Pixels of the largest atlas (TextureAtlas.MAX_SIZE squared). */
    static final long ATLAS_PIXELS = 4096L * 4096L;
    /** Heap and native memory of any conversion besides its sources and textures (parse, mesh, LOD, animations). */
    static final long BASE_BYTES = 192L << 20;
    /** Per source byte: the copy the model's content hash keeps while it converts. */
    static final long BYTES_PER_SOURCE_BYTE = 1;
    /** Per atlas pixel: the atlas, its specular twin, the lossless encode's working set and the BC7 chain. */
    static final long BYTES_PER_PIXEL = 30;
    /** Files whose bytes are mostly embedded textures. */
    private static final Set<String> EMBEDDED_TEXTURES = Set.of("vrm", "glb");
    private static final Set<String> IMAGES = Set.of("png", "jpg", "jpeg", "bmp", "tga", "webp", "gif", "dds", "avif");
    private static final int MAX_DEPTH = 8;
    private static final int HEADER_BYTES = 64 * 1024;

    public ConversionEstimate {
        if (sourceBytes < 0 || texturePixels < 0) {
            throw new IllegalArgumentException("Negative conversion size");
        }
    }

    /** Bytes the conversion reserves. */
    public long bytes() {
        return BASE_BYTES + BYTES_PER_SOURCE_BYTE * Math.min(sourceBytes, 1L << 40)
            + BYTES_PER_PIXEL * Math.min(texturePixels, ATLAS_PIXELS);
    }

    /** A source that could not be measured: as much as a large model with a full atlas. */
    static ConversionEstimate unknown() {
        return new ConversionEstimate(64L << 20, ATLAS_PIXELS);
    }

    /** Measures a raw model directory, a model archive or a single model file; unreadable is {@link #unknown()}. */
    public static ConversionEstimate measure(Path source) {
        try {
            if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
                return directory(source);
            }
            if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                return file(source);
            }
        } catch (IOException | RuntimeException ignored) {
            // unknown below
        }
        return unknown();
    }

    /** Measures an open archive from its member table. */
    public static ConversionEstimate measure(NativeArchive archive) {
        try {
            long bytes = 0;
            long pixels = 0;
            for (var member : archive.members()) {
                if (member.name() == null || member.name().endsWith("/")) {
                    continue;
                }
                bytes += member.size();
                var extension = extension(member.name());
                if (IMAGES.contains(extension) || EMBEDDED_TEXTURES.contains(extension)) {
                    pixels += member.size();
                }
            }
            return new ConversionEstimate(bytes, pixels);
        } catch (RuntimeException ignored) {
            return unknown();
        }
    }

    private static ConversionEstimate directory(Path root) throws IOException {
        long bytes = 0;
        long pixels = 0;
        try (var files = Files.walk(root, MAX_DEPTH)) {
            for (var path : (Iterable<Path>)files::iterator) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                var measured = file(path);
                bytes += measured.sourceBytes;
                pixels += measured.texturePixels;
            }
        }
        return new ConversionEstimate(bytes, pixels);
    }

    private static ConversionEstimate file(Path path) throws IOException {
        var size = Files.size(path);
        var extension = extension(path.getFileName().toString());
        if (EMBEDDED_TEXTURES.contains(extension)) {
            return new ConversionEstimate(size, size);
        }
        if (!IMAGES.contains(extension)) {
            return new ConversionEstimate(size, 0);
        }
        long pixels;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            pixels = imagePixels(head(input), extension);
        }
        return new ConversionEstimate(size, pixels < 0 ? size : pixels);
    }

    private static ByteBuffer head(InputStream input) throws IOException {
        return ByteBuffer.wrap(input.readNBytes(HEADER_BYTES));
    }

    /** Width times height from a PNG, JPEG, BMP or TGA header, -1 when the header does not tell. */
    static long imagePixels(ByteBuffer head, String extension) {
        try {
            if (head.remaining() >= 24 && head.getLong(0) == 0x89504E470D0A1A0AL) {
                return (long)head.order(ByteOrder.BIG_ENDIAN).getInt(16) * head.getInt(20);
            }
            if (head.remaining() >= 26 && head.get(0) == 'B' && head.get(1) == 'M') {
                var little = head.order(ByteOrder.LITTLE_ENDIAN);
                return (long)Math.abs(little.getInt(18)) * Math.abs(little.getInt(22));
            }
            if (head.remaining() >= 4 && (head.get(0) & 0xFF) == 0xFF && (head.get(1) & 0xFF) == 0xD8) {
                return jpegPixels(head.order(ByteOrder.BIG_ENDIAN));
            }
            if (extension.equals("tga") && head.remaining() >= 18) {
                var little = head.order(ByteOrder.LITTLE_ENDIAN);
                return (long)Short.toUnsignedInt(little.getShort(12)) * Short.toUnsignedInt(little.getShort(14));
            }
        } catch (IndexOutOfBoundsException ignored) {
            // a truncated header tells nothing
        }
        return -1;
    }

    /** The frame size of the first start-of-frame segment, -1 when it lies beyond the header. */
    private static long jpegPixels(ByteBuffer head) {
        var at = 2;
        while (at + 9 <= head.limit()) {
            if ((head.get(at) & 0xFF) != 0xFF) {
                at++;
                continue;
            }
            var marker = head.get(at + 1) & 0xFF;
            if (marker == 0xFF) {
                at++;
                continue;
            }
            if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                return (long)Short.toUnsignedInt(head.getShort(at + 5)) * Short.toUnsignedInt(head.getShort(at + 7));
            }
            if (marker == 0xD8 || marker >= 0xD0 && marker <= 0xD7 || marker == 0x01) {
                at += 2;
                continue;
            }
            at += 2 + Short.toUnsignedInt(head.getShort(at + 2));
        }
        return -1;
    }

    private static String extension(String name) {
        var dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
