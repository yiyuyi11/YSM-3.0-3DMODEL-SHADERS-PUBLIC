package com.elfmcys.ysm.format.parser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static com.elfmcys.ysm.format.parser.SyntheticHumanoidModels.syntheticPmx;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Texture files an MMD model names by path ({@link LegacyImages#resolve}). */
class LegacyImagesTest {
    /**
     * A PNG whose header reads but whose pixels do not (a truncated download or archive) renders its materials in
     * their diffuse color, like a missing file. It used to pass the header probe and fail the whole import at the first
     * decode of its pixels (MmdCleanup, then the atlas).
     */
    @Test
    void truncatedPngLeavesItsMaterialsUntextured() throws IOException {
        var image = new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xFFFF0000);
        var out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", out);
        var png = out.toByteArray();
        // Without IEND and the end of IDAT: the header still reads, the pixels do not.
        var truncated = Arrays.copyOf(png, png.length - 20);
        try (var probed = HumanoidTexture.encoded(ByteBuffer.wrap(truncated))) {
            assertEquals(8, probed.width());
        }

        try (var texture = LegacyImages.resolve("tex\\a.png", path -> ByteBuffer.wrap(png))) {
            assertNotNull(texture);
            assertEquals(8 * 8 * 4, texture.decode().remaining());
        }
        assertNull(LegacyImages.resolve("tex\\a.png", path -> ByteBuffer.wrap(truncated)));
        try (var importer = HumanoidImport.load("probe.pmx", syntheticPmx("tex\\a.png"),
            path -> path.equals("tex/a.png") ? ByteBuffer.wrap(truncated) : null)) {
            assertNull(importer.materials().get(0).texture());
        }
    }
}
