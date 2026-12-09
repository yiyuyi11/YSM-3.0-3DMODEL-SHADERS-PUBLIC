package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.texture.CustomPBRTextureSet;
import com.elfmcys.ysm.format.schema.file.AssetFileView;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.image.Bc7;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import java.util.Locale;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

/**
 * Content identity of one model image, known before any decode: the BLAKE3 hash of its stored chunk, its encoding and
 * its size from the ImageProto. Equal identities decode to equal RGBA pixels, whichever path, target or purpose loads
 * them, so this keys the decoded-image cache (L2) and, per role, the shared texture table.
 */
record TextureIdentity(Hash256 hash, Image.Format encoding, int width, int height) {
    TextureIdentity {
        Objects.requireNonNull(hash, "hash");
        Objects.requireNonNull(encoding, "encoding");
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Invalid image size " + width + "x" + height);
        }
    }

    /**
     * The identity of an image blob of a model file, or null when the chunk table carries no usable hash or encoding
     * for it (such a texture is neither shared nor cached).
     */
    static @Nullable TextureIdentity of(AssetFileView file, @Nullable ImageProto image) {
        if (image == null) {
            return null;
        }
        var chunk = file.blobChunkInfo(image.blobId());
        if (chunk == null || chunk.hash() == null || chunk.hash().length != Hash256.SIZE || image.width() <= 0
            || image.height() <= 0 || image.format().isEmpty()) {
            return null;
        }
        final Image.Format encoding;
        try {
            encoding = Image.Format.valueOf(image.format().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            return null;
        }
        return new TextureIdentity(new Hash256(chunk.hash()), encoding, image.width(), image.height());
    }

    long rgbaBytes() {
        return (long)width * height * 4L;
    }

    /** Video memory after the production upload, mip levels included. */
    long gpuBytes() {
        return CustomPBRTextureSet.uploadedBytes(width, height);
    }

    /** Video memory after a BC7 upload of the image's BC7 copy, mip levels included. */
    long bc7GpuBytes() {
        return Bc7.chainBytes(width, height, CustomPBRTextureSet.mipLevels(width, height));
    }

    @Override
    public String toString() {
        return hash.toString().substring(0, 12) + "/" + encoding.name().toLowerCase(Locale.ROOT) + "/" + width + "x"
            + height;
    }

    /**
     * The shared texture table's key for one texture set: each image's identity in its role (base, normal, specular)
     * and the upload parameters, which fix the format and, from the size, the mip levels. No path or target enters it.
     *
     * @param upload the RGBA8 upload profile, or the BC7 one when an image of the set uploads its BC7 copy
     * @param bc7Base the hash of the base image's BC7 chunk when the base uploads as BC7, else null
     * @param bc7Specular the same for the specular map
     */
    record SetKey(String upload, TextureIdentity base, @Nullable Hash256 bc7Base, @Nullable TextureIdentity normal,
        @Nullable TextureIdentity specular, @Nullable Hash256 bc7Specular) {
        SetKey {
            Objects.requireNonNull(upload, "upload");
            Objects.requireNonNull(base, "base");
            if (bc7Specular != null && specular == null) {
                throw new IllegalArgumentException("BC7 copy of an absent specular map");
            }
        }

        /**
         * @param bc7Base the hash of the BC7 copy the base uploads, or null when it uploads decoded pixels
         * @param bc7Specular the same for the specular map
         */
        static SetKey of(TextureIdentity base, @Nullable Hash256 bc7Base, @Nullable TextureIdentity normal,
            @Nullable TextureIdentity specular, @Nullable Hash256 bc7Specular) {
            return new SetKey(bc7Base == null && bc7Specular == null ? CustomPBRTextureSet.UPLOAD_PROFILE
                : CustomPBRTextureSet.UPLOAD_PROFILE_BC7, base, bc7Base, normal, specular, bc7Specular);
        }

        /** Video memory of every texture in the set; publication uploads all three, with or without a shader pack. */
        long gpuBytes() {
            return (bc7Base == null ? base.gpuBytes() : base.bc7GpuBytes()) + (normal == null ? 0 : normal.gpuBytes())
                + (specular == null ? 0 : bc7Specular == null ? specular.gpuBytes() : specular.bc7GpuBytes());
        }
    }
}
