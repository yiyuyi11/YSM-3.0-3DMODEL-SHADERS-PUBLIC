package com.elfmcys.ysm.format.schema.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.natives.image.Bc7;
import java.nio.ByteOrder;
import java.util.Random;
import org.junit.jupiter.api.Test;

class Bc7TextureChunkTest {
    @Test
    void bandsOnTheSharedEncodersMatchAWholeImageEncode() {
        var width = 256;
        var height = 192;
        try (var pixels = image(width, height, true)) {
            var payload = Bc7TextureChunk.encode(pixels, width, height);
            assertNotNull(payload);
            var levels = Bc7TextureChunk.mipLevels(width, height);
            assertEquals(4, levels);
            var header = payload.nio().order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(levels, header.get(5));
            assertEquals(width, header.getInt(8));
            assertEquals(height, header.getInt(12));
            try (var whole = NativeBuffer.allocate((int)Bc7.chainBytes(width, height, levels))) {
                assertEquals(0, Bc7.encode(pixels, width, height, levels, whole, 1).alphaFailed());
                assertEquals(whole.nio(), payload.nio().slice(16, whole.size()),
                    "blocks differ from a whole-image encode");
            }
        }
    }

    @Test
    void translucentNoiseStaysUncompressed() {
        try (var pixels = image(128, 128, false)) {
            assertNull(Bc7TextureChunk.encode(pixels, 128, 128));
        }
    }

    private static NativeStorage image(int width, int height, boolean opaque) {
        var random = new Random(7);
        var pixels = NativeBuffer.allocate(width * height * 4);
        var data = pixels.nio();
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var at = (y * width + x) * 4;
                data.put(at, (byte)(x * 3 + random.nextInt(16)));
                data.put(at + 1, (byte)(y * 5 + random.nextInt(16)));
                data.put(at + 2, (byte)((x ^ y) + random.nextInt(64)));
                data.put(at + 3, (byte)(opaque ? 255 : random.nextInt(256)));
            }
        }
        return pixels;
    }
}
