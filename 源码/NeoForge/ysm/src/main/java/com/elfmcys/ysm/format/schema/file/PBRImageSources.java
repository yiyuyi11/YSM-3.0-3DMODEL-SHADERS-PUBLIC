package com.elfmcys.ysm.format.schema.file;

import com.elfmcys.ysm.natives.image.ImageSource;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/**
 * @param uvBc7 the BC7 copy of the uv image that converted caches carry beside it, or null
 * @param specularBc7 the same for the specular map
 */
public record PBRImageSources(ImageSource uv, @Nullable ImageSource normal, @Nullable ImageSource specular,
    @Nullable Bc7TextureChunk.Source uvBc7, @Nullable Bc7TextureChunk.Source specularBc7) {
    public PBRImageSources {
        Objects.requireNonNull(uv, "uv");
        if (specularBc7 != null && specular == null) {
            throw new IllegalArgumentException("BC7 copy of an absent specular map");
        }
    }

    public PBRImageSources(ImageSource uv, @Nullable ImageSource normal, @Nullable ImageSource specular) {
        this(uv, normal, specular, null, null);
    }
}
