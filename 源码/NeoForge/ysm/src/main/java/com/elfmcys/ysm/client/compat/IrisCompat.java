package com.elfmcys.ysm.client.compat;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.util.ResourceDiagnostics;
import com.elfmcys.ysm.client.texture.CustomPBRTextureSet;
import com.elfmcys.ysm.client.texture.ResourceTexture;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.info.type.PBRTextureType;
import com.elfmcys.ysm.natives.render.VertexFormatType;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.io.IOException;
import java.util.Optional;
import java.util.function.Consumer;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.pbr.loader.PBRTextureLoader;
import net.irisshaders.iris.pbr.loader.PBRTextureLoaderRegistry;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.vertices.IrisVertexFormats;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.server.packs.resources.ResourceManager;
import net.neoforged.fml.ModList;

import static com.elfmcys.ysm.natives.render.VertexFormatType.IRIS_54;
import static com.elfmcys.ysm.natives.render.VertexFormatType.IRIS_55;
import static com.elfmcys.ysm.natives.render.VertexFormatType.IRIS_56;
import static com.elfmcys.ysm.natives.render.VertexFormatType.IRIS_56_AR;

public class IrisCompat {
    private static final String MOD_ID = "iris";
    private static boolean INSTALLED = false;
    private static VertexFormat ENTITY_FORMAT;

    /**
     * Links against the Iris build present before anything depends on it: the vertex format, the per-draw entity id
     * read and the shadow-pass query are touched once here, so an Iris whose API moved leaves YSM without Iris
     * integration (logged) instead of failing in the render loop.
     */
    public static void init() {
        if (!ModList.get().isLoaded(MOD_ID)) {
            return;
        }
        try {
            var format = IrisVertexFormats.ENTITY;
            getEntityIdModern();
            IrisApi.getInstance().isRenderingShadowPass();
            PBRLoader.register();
            ENTITY_FORMAT = format;
            INSTALLED = true;
        } catch (Throwable e) {
            YesSteveModel.LOGGER.error("Failed to set up Iris compat", e);
            ENTITY_FORMAT = null;
            INSTALLED = false;
        }
    }

    public static Optional<VertexFormatType> determineVertexFormatType(VertexFormat vertexFormat) {
        if (INSTALLED && ENTITY_FORMAT == vertexFormat) {
            if (vertexFormat.getVertexSize() == 56) {
                return Optional.of(ARCompat.isInstalled() ? IRIS_56_AR : IRIS_56);
            }
            if (vertexFormat.getVertexSize() == 55) { // 逆天设计
                return Optional.of(IRIS_55);
            }
            if (vertexFormat.getVertexSize() == 54) {
                return Optional.of(IRIS_54);
            }
            // 低于 1.20 的版本还有 48 字节的格式，暂不做支持
        }
        return Optional.empty();
    }

    public static boolean isInstalled() {
        return INSTALLED;
    }

    public static boolean isRenderingShadow() {
        return INSTALLED && IrisApi.getInstance().isRenderingShadowPass();
    }

    /** Whether a shader pack replaces the host's shaders, including YSM's own toon shader. */
    public static boolean isShaderPackInUse() {
        return INSTALLED && IrisApi.getInstance().isShaderPackInUse();
    }

    public static void requirePbrTextures(CustomPBRTextureSet texture, Consumer<AbstractTexture> hostOwnership) {
        if (!INSTALLED) {
            throw new IllegalStateException("Iris PBR integration is not installed");
        }
        var holder = net.irisshaders.iris.pbr.texture.PBRTextureManager.INSTANCE.getOrLoadHolder(texture.getId());
        requireExpected(texture, holder.normalTexture(), holder.specularTexture(), hostOwnership);
    }

    private static void requireExpected(CustomPBRTextureSet texture, AbstractTexture actualNormal,
        AbstractTexture actualSpecular, Consumer<AbstractTexture> hostOwnership) {
        var normal = texture.getNormal();
        var specular = texture.getSpecular();
        // A holder owns the object in either slot, even if its assignment makes publication invalid.
        if (normal != null && (normal == actualNormal || normal == actualSpecular)) {
            hostOwnership.accept(normal);
        }
        if (specular != null && (specular == actualNormal || specular == actualSpecular)) {
            hostOwnership.accept(specular);
        }
        var normalRejected = normal != null && normal != actualNormal;
        var specularRejected = specular != null && specular != actualSpecular;
        if (normalRejected && specularRejected) {
            throw new IllegalStateException("Iris did not adopt the expected normal and specular textures");
        }
        if (normalRejected) {
            throw new IllegalStateException("Iris did not adopt the expected normal texture");
        }
        if (specularRejected) {
            throw new IllegalStateException("Iris did not adopt the expected specular texture");
        }
    }

    public static long getEntityId() {
        return INSTALLED ? getEntityIdModern() : 0;
    }

    private static long getEntityIdModern() {
        short s0 = (short)CapturedRenderingState.INSTANCE.getCurrentRenderedEntity();
        short s1 = (short)CapturedRenderingState.INSTANCE.getCurrentRenderedBlockEntity();
        short s2 = (short)CapturedRenderingState.INSTANCE.getCurrentRenderedItem();
        return Short.toUnsignedLong(s0) | (Short.toUnsignedLong(s1) << 16) | (Short.toUnsignedLong(s2) << 32); // little endian
    }

    private static class PBRLoader implements PBRTextureLoader<CustomPBRTextureSet> {
        private static final PBRLoader INSTANCE = new PBRLoader();

        private PBRLoader() {}

        @Override
        public void load(CustomPBRTextureSet texture, ResourceManager resourceManager,
            PBRTextureLoader.PBRTextureConsumer pbrTextureConsumer) {
            loadPbr(texture, resourceManager);
            var normalTexture = texture.getPBRTextures().get(PBRTextureType.NORMAL);
            if (normalTexture != null) {
                pbrTextureConsumer.acceptNormalTexture(normalTexture);
                ResourceDiagnostics.track(ResourceDiagnostics.Kind.TEXTURE, normalTexture,
                    "pbr normal parent=" + texture.getId());
                ((ResourceTexture)normalTexture).report(TextureTrace.REGISTERED);
            }
            var specularTexture = texture.getPBRTextures().get(PBRTextureType.SPECULAR);
            if (specularTexture != null) {
                pbrTextureConsumer.acceptSpecularTexture(specularTexture);
                ResourceDiagnostics.track(ResourceDiagnostics.Kind.TEXTURE, specularTexture,
                    "pbr specular parent=" + texture.getId());
                ((ResourceTexture)specularTexture).report(TextureTrace.REGISTERED);
            }
        }

        public static void register() {
            PBRTextureLoaderRegistry.INSTANCE.register(CustomPBRTextureSet.class, INSTANCE);
        }
    }

    private static void loadPbr(CustomPBRTextureSet texture, ResourceManager resourceManager) {
        try {
            texture.loadPbr(resourceManager);
        } catch (IOException error) {
            throw new IllegalStateException("Failed to load model PBR textures", error);
        }
    }
}
