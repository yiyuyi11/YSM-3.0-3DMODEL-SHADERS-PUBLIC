package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.schema.file.Bc7TextureChunk;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailureGate;
import com.elfmcys.ysm.natives.image.Bc7;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteOrder;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.ReportedException;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CustomPBRTextureSetTest {
    private static final ImageSource UNUSED_SOURCE = () -> {
        throw new IOException("unused");
    };

    @BeforeAll
    static void establishRenderOwner() {
        SharedConstants.tryDetectVersion();
        if (!RenderSystem.isOnRenderThread()) {
            RenderSystem.initRenderThread();
        }
    }

    @Test
    void uploadFailureDetachesAndClosesPreparedImageExactlyOnce() {
        var image = new NativeImage(1, 1, false);
        var closeCalls = new AtomicInteger();
        var failure = new IllegalStateException("upload failed");
        var failureGate = new RecordingFailureGate();
        var textureIO = new CustomPBRTextureSet.TextureIO() {
            @Override
            public void upload(AbstractTexture texture, NativeImage pixels) {
                assertSame(image, pixels);
                throw failure;
            }

            @Override
            public void close(NativeImage pixels) {
                closeCalls.incrementAndGet();
                pixels.close();
            }
        };
        var texture = new CustomPBRTextureSet(new PBRImageSources(UNUSED_SOURCE, null, null), image, null, null,
            failureGate, ModelResourceFailureGate.none(), ModelResourceFailureGate.none(), textureIO);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> texture.load(null)));
        texture.closeUnregistered();

        assertSame(failure, failureGate.failure().orElseThrow());
        assertEquals(1, closeCalls.get());
    }

    @Test
    void toonSpecularReturnsTheUploadedMapAndUploadsAgainOnlyAfterItsNameWasReleased() throws IOException {
        var uploads = new java.util.ArrayList<AbstractTexture>();
        var textureIO = new CustomPBRTextureSet.TextureIO() {
            @Override
            public void upload(AbstractTexture texture, NativeImage pixels) {
                uploads.add(texture);
            }
        };
        var reads = new AtomicInteger();
        ImageSource specularSource = () -> {
            reads.incrementAndGet();
            throw new IOException("specular source unavailable");
        };
        var specularFailure = new RecordingFailureGate();
        var texture = new CustomPBRTextureSet(new PBRImageSources(UNUSED_SOURCE, null, specularSource),
            new NativeImage(1, 1, false), null, new NativeImage(1, 1, false), ModelResourceFailureGate.none(),
            ModelResourceFailureGate.none(), specularFailure, textureIO);
        var specular = texture.getSpecular();

        // Publication registers the map, which uploads it; the toon shader takes that upload as it is.
        specular.load(null);
        assertSame(specular, texture.toonSpecular());
        assertSame(specular, texture.toonSpecular());
        assertEquals(java.util.List.of(specular), uploads);
        assertEquals(0, reads.get());

        // Once its owner released the GL name, the shader's use uploads the map again from its source.
        specular.releaseId();
        assertNull(texture.toonSpecular());
        assertEquals(1, reads.get());
        assertNull(texture.toonSpecular());
        assertEquals(1, reads.get());
        assertEquals(java.util.List.of(specular), uploads);

        texture.close();
        assertNull(texture.toonSpecular());
    }

    @Test
    void specularBc7CopyUploadsAsItIsAndAgainFromItsChunkAfterItsNameWasReleased() throws IOException {
        var bc7Uploads = new java.util.ArrayList<Bc7TextureChunk.Chain>();
        var textureIO = new CustomPBRTextureSet.TextureIO() {
            @Override
            public void upload(AbstractTexture texture, NativeImage pixels) {
                throw new AssertionError("A map with a BC7 copy uploaded decoded pixels");
            }

            @Override
            public void uploadBc7(AbstractTexture texture, Bc7TextureChunk.Chain chain) {
                bc7Uploads.add(chain);
            }
        };
        var decodes = new AtomicInteger();
        ImageSource specularSource = () -> {
            decodes.incrementAndGet();
            throw new IOException("specular image must not decode");
        };
        var payload = SharedNativeBuffer.allocate(16 + (int)Bc7.chainBytes(4, 4, 2));
        payload.nio().order(ByteOrder.LITTLE_ENDIAN).putInt(0, 'y' | 'b' << 8 | 'c' << 16 | '7' << 24)
            .put(4, (byte)1).put(5, (byte)2).putInt(8, 4).putInt(12, 4);
        var chunkReads = new AtomicInteger();
        var chunks = new ChunkDataSource() {
            @Override
            public SharedBuffer readPayload(AssetContainerView.ChunkInfo chunk, BufferType bufferType) {
                chunkReads.incrementAndGet();
                return payload;
            }

            @Override
            public SharedBuffer readStoredVerified(AssetContainerView.ChunkInfo chunk, BufferType bufferType) {
                throw new UnsupportedOperationException();
            }
        };
        var copy = new Bc7TextureChunk.Source(chunks,
            new AssetContainerView.ChunkInfo("bc7-2", "", 0, payload.size(), payload.size(), 0, 0, 0, new byte[32]), 4,
            4);
        var prepared = copy.read(() -> false);
        var texture = new CustomPBRTextureSet(new PBRImageSources(UNUSED_SOURCE, null, specularSource, null, copy),
            new NativeImage(1, 1, false), null, null, null, prepared, ModelResourceFailureGate.none(),
            ModelResourceFailureGate.none(), new RecordingFailureGate(), textureIO);
        var specular = texture.getSpecular();

        // Publication registers the map, which uploads the prepared copy with its mip levels.
        specular.load(null);
        assertSame(specular, texture.toonSpecular());
        assertEquals(java.util.List.of(prepared), bc7Uploads);
        assertEquals(1, chunkReads.get());

        // Once its owner released the GL name, the shader's use reads the copy again and uploads it, still undecoded.
        specular.releaseId();
        assertSame(specular, texture.toonSpecular());
        assertEquals(2, chunkReads.get());
        assertEquals(2, bc7Uploads.size());
        assertEquals(0, decodes.get());

        texture.close();
    }

    @Test
    void uploadedBytesCountEveryMipLevelOfTheProductionUpload() {
        assertEquals(4, CustomPBRTextureSet.mipLevels(4096, 4096));
        var level0 = 4096L * 4096 * 4;
        assertEquals(level0 + level0 / 4 + level0 / 16 + level0 / 64 + level0 / 256,
            CustomPBRTextureSet.uploadedBytes(4096, 4096));
        assertEquals(0, CustomPBRTextureSet.mipLevels(1, 64));
        assertEquals(4L * 64, CustomPBRTextureSet.uploadedBytes(1, 64));
        assertEquals(2, CustomPBRTextureSet.mipLevels(4, 64));
        assertEquals(4L * (4 * 64 + 2 * 32 + 16), CustomPBRTextureSet.uploadedBytes(4, 64));
    }

    @Test
    void rejectedPreparedBaseDoesNotInstallMinecraftsSharedMissingTexture() {
        var cause = new IOException("candidate failed after preparation");
        var gate = new RecordingFailureGate();
        var image = new NativeImage(1, 1, false);
        var texture = new CustomPBRTextureSet(new PBRImageSources(UNUSED_SOURCE, null, null), image, null, null, gate,
            ModelResourceFailureGate.none(), ModelResourceFailureGate.none(), (target, pixels) -> {
                throw new AssertionError("The failed candidate must not upload");
            });
        gate.fail(cause);
        var manager = new TextureManager(null);
        @SuppressWarnings("removal")
        var id = new ResourceLocation("ysm", "test/prepared-base");
        try {
            var failure = assertThrows(ReportedException.class, () -> manager.register(id, texture));
            var uploadFailure = assertInstanceOf(UncheckedIOException.class, failure.getCause());
            assertSame(cause, uploadFailure.getCause().getCause());
            assertNull(manager.getTexture(id, null));
        } finally {
            texture.closeUnregistered();
        }
    }

    private static final class RecordingFailureGate implements ModelResourceFailureGate {
        private Throwable failure;

        @Override
        public Optional<Throwable> failure() {
            return Optional.ofNullable(failure);
        }

        @Override
        public void fail(Throwable cause) {
            failure = cause;
        }
    }
}
