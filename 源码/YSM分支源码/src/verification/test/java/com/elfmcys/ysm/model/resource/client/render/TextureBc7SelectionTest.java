package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.ArrayStorage;
import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.container.AssetContainerReader;
import com.elfmcys.ysm.format.schema.file.AssetFileView;
import com.elfmcys.ysm.format.schema.file.AssetFileWriter;
import com.elfmcys.ysm.format.schema.file.Bc7TextureChunk;
import com.elfmcys.ysm.format.schema.file.FileChunkDataSource;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.natives.image.Bc7;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which images of a model texture set decode. A base or specular map with a BC7 copy, on a GPU that samples BC7, is
 * neither decoded by the load (it uploads the copy) nor by the warm (it reads and verifies the copy); without BC7 on the
 * GPU, without a copy, or with a copy that does not read, the image decodes as before.
 */
class TextureBc7SelectionTest {
    private static final int SIZE = 4;

    @TempDir
    Path directory;

    private final Map<ImageSource, String> names = new IdentityHashMap<>();
    private final List<String> decodes = new ArrayList<>();
    private final List<NativeImage> images = new ArrayList<>();

    @AfterEach
    void everyDecodedImageIsClosed() {
        images.forEach(image -> assertThrows(IllegalStateException.class, () -> image.getPixelRGBA(0, 0)));
    }

    @Test
    void withBptcTheLoadUploadsBothCopiesAndDecodesNothing() throws IOException {
        var fixture = fixture(true, false);
        var key = ModelRenderTargetLoader.textureKey(fixture.view(), fixture.texture(), true);
        assertNotNull(key.bc7Base());
        assertNotNull(key.bc7Specular());
        try (var prepared = prepared(fixture, key)) {
            prepared.prepare(() -> false);

            assertEquals(List.of(), decodes);
            assertEquals("uv=bc7 specular=bc7", prepared.sourcesDescription());
            assertEquals(2 * Bc7.chainBytes(SIZE, SIZE, Bc7TextureChunk.mipLevels(SIZE, SIZE)), prepared.uploadBytes());
            assertEquals(key.gpuBytes(), prepared.uploadBytes());
            prepared.transfer().closeUnregistered();
        }
    }

    @Test
    void withoutBptcTheLoadDecodesEveryImage() throws IOException {
        var fixture = fixture(true, false);
        var key = ModelRenderTargetLoader.textureKey(fixture.view(), fixture.texture(), false);
        assertNull(key.bc7Base());
        assertNull(key.bc7Specular());
        try (var prepared = prepared(fixture, key)) {
            prepared.prepare(() -> false);

            assertEquals(List.of("uv", "specular"), decodes);
            assertEquals("uv=decode specular=decode", prepared.sourcesDescription());
            assertEquals(key.gpuBytes(), prepared.uploadBytes());
        }
    }

    @Test
    void withoutCopiesTheLoadDecodesEveryImage() throws IOException {
        var fixture = fixture(false, false);
        assertNull(fixture.sources().uvBc7());
        assertNull(fixture.sources().specularBc7());
        var key = ModelRenderTargetLoader.textureKey(fixture.view(), fixture.texture(), true);
        assertNull(key.bc7Base());
        assertNull(key.bc7Specular());
        try (var prepared = prepared(fixture, key)) {
            prepared.prepare(() -> false);

            assertEquals(List.of("uv", "specular"), decodes);
            assertEquals("uv=decode specular=decode", prepared.sourcesDescription());
        }
    }

    @Test
    void anUnreadableCopyDecodesItsImageInstead() throws IOException {
        var fixture = fixture(true, true);
        var key = ModelRenderTargetLoader.textureKey(fixture.view(), fixture.texture(), true);
        try (var prepared = prepared(fixture, key)) {
            prepared.prepare(() -> false);

            assertEquals(List.of("uv"), decodes);
            assertEquals("uv=decode specular=bc7", prepared.sourcesDescription());
        }
    }

    @Test
    void withBptcTheWarmVerifiesBothCopiesAndDecodesNothing() throws IOException {
        var fixture = fixture(true, false);
        var key = ModelRenderTargetLoader.textureKey(fixture.view(), fixture.texture(), true);
        var cache = cache();
        try (var warm = new ModelRenderTargetLoader.WarmTextures(cache, key, fixture.sources(), this::decode)) {
            warm.warm(() -> false);

            assertEquals(2, warm.bc7);
            assertEquals(0, warm.decoded);
            assertEquals(0, warm.cached);
        }
        assertEquals(List.of(), decodes);
        assertFalse(cache.contains(key.base()));
        assertFalse(cache.contains(key.specular()));
    }

    @Test
    void aBakeDecodesABc7BaseOutsideTheCache() throws IOException {
        var fixture = fixture(true, false);
        var key = ModelRenderTargetLoader.textureKey(fixture.view(), fixture.texture(), true);
        var cache = cache();
        try (var warm = new ModelRenderTargetLoader.WarmTextures(cache, key, fixture.sources(), this::decode)) {
            assertEquals(SIZE, warm.base().getWidth());
            warm.warm(() -> false);

            assertEquals(2, warm.bc7);
            assertEquals(0, warm.decoded);
        }
        assertEquals(List.of("uv"), decodes);
        assertFalse(cache.contains(key.base()));
    }

    @Test
    void withoutBptcTheWarmDecodesIntoTheCacheOnce() throws IOException {
        var fixture = fixture(true, false);
        var key = ModelRenderTargetLoader.textureKey(fixture.view(), fixture.texture(), false);
        var cache = cache();
        try (var warm = new ModelRenderTargetLoader.WarmTextures(cache, key, fixture.sources(), this::decode)) {
            warm.warm(() -> false);

            assertEquals(0, warm.bc7);
            assertEquals(2, warm.decoded);
        }
        assertTrue(cache.contains(key.base()));
        assertTrue(cache.contains(key.specular()));
        try (var again = new ModelRenderTargetLoader.WarmTextures(cache, key, fixture.sources(), this::decode)) {
            again.warm(() -> false);

            assertEquals(0, again.decoded);
            assertEquals(2, again.cached);
        }
        assertEquals(List.of("uv", "specular"), decodes);
    }

    @Test
    void anUnreadableCopyWarmsItsDecodedImage() throws IOException {
        var fixture = fixture(true, true);
        var key = ModelRenderTargetLoader.textureKey(fixture.view(), fixture.texture(), true);
        var cache = cache();
        try (var warm = new ModelRenderTargetLoader.WarmTextures(cache, key, fixture.sources(), this::decode)) {
            warm.warm(() -> false);

            assertEquals(1, warm.bc7);
            assertEquals(1, warm.decoded);
        }
        assertEquals(List.of("uv"), decodes);
        assertTrue(cache.contains(key.base()));
        assertFalse(cache.contains(key.specular()));
    }

    private PreparedTextureSet prepared(Fixture fixture, TextureIdentity.SetKey key) {
        return new PreparedTextureSet(fixture.sources(), "test/", ModelResourceFailures.none(), this::decode, key, null,
            null);
    }

    private NativeImage decode(ImageSource source) {
        decodes.add(names.get(source));
        var image = new NativeImage(SIZE, SIZE, false);
        images.add(image);
        return image;
    }

    private static DecodedImageCache cache() {
        return new DecodedImageCache(() -> 1L << 20, new DecodedImageCache.Codec() {
            @Override
            public BufferStorage compress(NativeImage pixels) {
                return ArrayBuffer.move(new byte[16]);
            }

            @Override
            public void decompress(BufferStorage stored, NativeImage destination) {
            }
        });
    }

    /**
     * A container with a 4 x 4 base and specular map and, with {@code copies}, the BC7 copies of both; with
     * {@code broken}, the base's copy is that of an 8 x 8 image, which does not match the base.
     */
    private Fixture fixture(boolean copies, boolean broken) throws IOException {
        var file = directory.resolve("textures.mxc");
        final int uv;
        final int specular;
        try (var writer = new Writer(); var uvPixels = ArrayBuffer.move(new byte[SIZE * SIZE * 4]);
            // distinct bytes: equal images would share one content identity (and one cache entry)
            var specularPixels = ArrayBuffer.move(filled(SIZE * SIZE * 4))) {
            uv = writer.addBlob(uvPixels, 0);
            specular = writer.addBlob(specularPixels, 0);
            if (copies) {
                try (var uvCopy = copy(broken ? SIZE * 2 : SIZE); var specularCopy = copy(SIZE)) {
                    writer.addCopy(uv, uvCopy);
                    writer.addCopy(specular, specularCopy);
                    write(writer, file);
                }
            } else {
                write(writer, file);
            }
        }
        final AssetFileView view;
        try (var input = FileChannel.open(file, StandardOpenOption.READ)) {
            view = new AssetFileView(AssetContainerReader.read(input));
        }
        var texture = PBRTextureSetProto.newBuilder().setUv(image(uv)).setSpecular(image(specular)).build();
        var sources = view.textureSources(new FileChunkDataSource(file), texture);
        names.put(sources.uv(), "uv");
        names.put(sources.specular(), "specular");
        return new Fixture(view, texture, sources);
    }

    /** A BC7 chunk payload of a size x size image: its header and every level's blocks (zero; only sizes are read). */
    private static ArrayStorage copy(int size) {
        var levels = Bc7TextureChunk.mipLevels(size, size);
        var payload = ByteBuffer.allocate(16 + (int)Bc7.chainBytes(size, size, levels)).order(ByteOrder.LITTLE_ENDIAN);
        payload.putInt(0, 'y' | 'b' << 8 | 'c' << 16 | '7' << 24).put(4, (byte)1).put(5, (byte)levels).putInt(8, size)
            .putInt(12, size);
        return ArrayBuffer.move(payload.array());
    }

    private static byte[] filled(int size) {
        var bytes = new byte[size];
        java.util.Arrays.fill(bytes, (byte)1);
        return bytes;
    }

    private static ImageProto image(int blobId) {
        return ImageProto.newBuilder().setBlobId(blobId).setFormat("RGBA").setWidth(SIZE).setHeight(SIZE)
            .setFrameCount(1).build();
    }

    private static void write(AssetFileWriter writer, Path file) throws IOException {
        try (var output = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
            writer.write(output);
        }
    }

    private record Fixture(AssetFileView view, PBRTextureSetProto texture, PBRImageSources sources) {
    }

    private static final class Writer extends AssetFileWriter {
        private Writer() {
            setSchemaId("test/images");
            setSummary("");
        }

        private void addCopy(int blobId, UniBuffer payload) {
            addTrailingChunk(Bc7TextureChunk.name(blobId), payload, Bc7TextureChunk.COMPRESS_LEVEL);
        }
    }
}
