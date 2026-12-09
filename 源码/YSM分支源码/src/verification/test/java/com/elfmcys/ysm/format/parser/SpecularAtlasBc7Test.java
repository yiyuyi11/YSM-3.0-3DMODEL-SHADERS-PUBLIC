package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.format.schema.file.Bc7TextureChunk;
import com.elfmcys.ysm.natives.image.Bc7;
import java.nio.ByteOrder;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The specular map's BC7 copy: written only when BC7 keeps what every texel of the base level codes. */
class SpecularAtlasBc7Test {
    private static final int SIZE = 256;

    /**
     * A class map like an import's: large areas of one class, boundaries at every angle, eyes inside the face, a metal
     * band on the cloth; no block holds more than two classes. Its copy is written, keeps every code, and decodes blocks
     * of one class exactly.
     */
    @Test
    void aClassMapGetsACopyThatKeepsEveryCode() {
        var texels = classMap();
        var payload = SpecularAtlas.encodeBc7(texels);
        assertNotNull(payload, "BC7 changed a surface code");
        var header = payload.nio().order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(Bc7TextureChunk.mipLevels(SIZE, SIZE), header.get(5));
        assertEquals(SIZE, header.getInt(8));
        assertEquals(SIZE, header.getInt(12));
        try (var decoded = NativeBuffer.allocate(SIZE * SIZE * 4)) {
            Bc7.decode(payload.slice(16, (int)Bc7.chainBytes(SIZE, SIZE, 0)), SIZE, SIZE, decoded);
            var pixels = decoded.nio().duplicate().order(ByteOrder.LITTLE_ENDIAN);
            for (var blockY = 0; blockY < SIZE; blockY += 4) {
                for (var blockX = 0; blockX < SIZE; blockX += 4) {
                    var first = texels.rgba()[blockY * SIZE + blockX];
                    var solid = true;
                    for (var i = 0; i < 16; i++) {
                        solid &= texels.rgba()[(blockY + i / 4) * SIZE + blockX + i % 4] == first;
                    }
                    for (var i = 0; i < 16; i++) {
                        var at = (blockY + i / 4) * SIZE + blockX + i % 4;
                        var source = texels.rgba()[at];
                        var result = pixels.getInt(at * 4);
                        assertTrue(SpecularAtlas.keepsSurface(source, result),
                            "texel " + at + ": " + Integer.toHexString(source) + " -> " + Integer.toHexString(result));
                        if (solid) {
                            assertEquals(source, result, "texel " + at + " of a block of one class");
                        }
                    }
                }
            }
        }
    }

    /** Texels of random classes: blocks of up to six codes, which BC7 cannot keep, so the map gets no copy. */
    @Test
    void aMapBc7CannotKeepGetsNoCopy() {
        var random = new Random(3);
        var classes = new byte[] {SpecularAtlas.CLOTH, SpecularAtlas.SKIN, SpecularAtlas.FACE, SpecularAtlas.HAIR,
            SpecularAtlas.EYE, SpecularAtlas.METAL};
        var rgba = new int[64 * 64];
        for (var i = 0; i < rgba.length; i++) {
            rgba[i] = SpecularAtlas.texel(classes[random.nextInt(classes.length)]);
        }
        assertNull(SpecularAtlas.encodeBc7(new SpecularAtlas.Texels(64, 64, rgba)));
    }

    @Test
    void aTexelKeepsItsSurfaceThroughSmallShiftsWithinItsClassOnly() {
        var skin = SpecularAtlas.texel(SpecularAtlas.SKIN);
        assertTrue(SpecularAtlas.keepsSurface(skin, skin));
        assertTrue(SpecularAtlas.keepsSurface(skin, shifted(skin, 0, 8)));
        assertFalse(SpecularAtlas.keepsSurface(skin, shifted(skin, 0, 9)));
        assertTrue(SpecularAtlas.keepsSurface(skin, shifted(skin, 16, -8)));
        assertFalse(SpecularAtlas.keepsSurface(skin, shifted(skin, 24, -1)), "emissive");

        var eye = SpecularAtlas.texel(SpecularAtlas.EYE);
        assertFalse(SpecularAtlas.keepsSurface(eye, shifted(eye, 16, 1)), "no longer an eye");
        var cloth = SpecularAtlas.texel(SpecularAtlas.CLOTH);
        assertFalse(SpecularAtlas.keepsSurface(cloth, shifted(cloth, 16, -6)), "cloth turned eye");

        var metal = SpecularAtlas.texel(SpecularAtlas.METAL);
        assertTrue(SpecularAtlas.keepsSurface(metal, shifted(metal, 8, -1)));
        assertFalse(SpecularAtlas.keepsSurface(metal, shifted(metal, 8, -2)), "no longer a metal");

        var hairEdge = rgba(111, 13, 134, 255);
        assertTrue(SpecularAtlas.keepsSurface(hairEdge, shifted(hairEdge, 16, 1)));
        assertFalse(SpecularAtlas.keepsSurface(hairEdge, shifted(hairEdge, 16, 2)), "left the hair range");

        var stocking = SpecularAtlas.texel(SpecularAtlas.STOCKING);
        assertTrue(SpecularAtlas.keepsSurface(stocking, shifted(stocking, 16, 8)));
        assertTrue(SpecularAtlas.keepsSurface(stocking, shifted(stocking, 16, -8)));
        var stockingEdge = rgba(91, 11, 25, 255);
        assertTrue(SpecularAtlas.keepsSurface(stockingEdge, shifted(stockingEdge, 16, 1)));
        assertFalse(SpecularAtlas.keepsSurface(stockingEdge, shifted(stockingEdge, 16, -1)), "stocking turned cloth");
    }

    /**
     * Skin background; a hair cap with a wavy edge; a face disc with two eyes; a stocking band; cloth with a wavy edge
     * and a diagonal metal band. Every area stays at least eight texels from every other but the one it lies in.
     */
    private static SpecularAtlas.Texels classMap() {
        var rgba = new int[SIZE * SIZE];
        for (var y = 0; y < SIZE; y++) {
            for (var x = 0; x < SIZE; x++) {
                byte surface = SpecularAtlas.SKIN;
                if (y < 40 + 6 * Math.sin(x / 9.0)) {
                    surface = SpecularAtlas.HAIR;
                } else if (inEllipse(x, y, 128, 120, 40, 40)) {
                    surface = inEllipse(x, y, 112, 115, 9, 6) || inEllipse(x, y, 144, 115, 9, 6) ? SpecularAtlas.EYE
                        : SpecularAtlas.FACE;
                } else if (x > 20 && x < 70 && y > 140 && y < 172) {
                    surface = SpecularAtlas.STOCKING;
                } else if (y > 190 + 8 * Math.sin(x / 11.0)) {
                    surface = y > 210 && Math.abs(x - y) < 3 ? SpecularAtlas.METAL : SpecularAtlas.CLOTH;
                }
                rgba[y * SIZE + x] = SpecularAtlas.texel(surface);
            }
        }
        return new SpecularAtlas.Texels(SIZE, SIZE, rgba);
    }

    private static boolean inEllipse(int x, int y, int centerX, int centerY, int radiusX, int radiusY) {
        var dx = (x + 0.5 - centerX) / radiusX;
        var dy = (y + 0.5 - centerY) / radiusY;
        return dx * dx + dy * dy <= 1;
    }

    private static int shifted(int texel, int shift, int delta) {
        return texel + (delta << shift);
    }

    private static int rgba(int r, int g, int b, int a) {
        return r | g << 8 | b << 16 | a << 24;
    }
}
