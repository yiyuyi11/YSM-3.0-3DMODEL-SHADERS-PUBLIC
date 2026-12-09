package com.elfmcys.ysm.format.schema.model;

import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.schema.file.AssetFileConstant;
import com.elfmcys.ysm.format.schema.file.Bc7TextureChunk;
import com.elfmcys.ysm.format.schema.model.views.RenderTargetView;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Trusted metadata defines the smallest complete target preparation input: the target's definition, its selected
 * texture set with the BC7 copies a converted container carries beside the base and specular images
 * ({@link Bc7TextureChunk}), the strings and the sounds. A client fetches the copies whether or not its GPU samples BC7
 * (the server does not know): with BC7 it uploads them and never decodes those images. The images themselves stay in
 * the plan for clients without BC7, for a copy that fails to read (the load decodes the image instead) and for bakes,
 * which read the decoded base's alpha.
 */
public final class RenderTargetChunkPlan {
    private RenderTargetChunkPlan() {}

    public static List<AssetContainerView.ChunkInfo> chunks(ModelFileView view, String targetId, String textureName)
        throws IOException {
        var target = view.requireRenderTarget(targetId);
        var selected = ModelManifestLookup.chooseTexture(view.getManifest(), target.descriptor(), textureName);
        return chunksForTexture(view, target, target.textureDescriptor(selected));
    }

    public static List<AssetContainerView.ChunkInfo> chunksForTexture(ModelFileView view, RenderTargetView target,
        PBRTextureSetProto components) throws IOException {
        var descriptors = new LinkedHashMap<String, AssetContainerView.ChunkInfo>();
        addBlob(descriptors, view, target.descriptor().blobId());
        addBlob(descriptors, view, components.uv().blobId());
        addBc7(descriptors, view, components.uv().blobId());
        if (components.hasNormal())
            addBlob(descriptors, view, components.normalUnsafe().blobId());
        if (components.hasSpecular()) {
            addBlob(descriptors, view, components.specularUnsafe().blobId());
            addBc7(descriptors, view, components.specularUnsafe().blobId());
        }
        var common = view.getManifest().commonAssets();
        if (common.stringsBlobId() > 0)
            addBlob(descriptors, view, common.stringsBlobId());
        for (var sound : view.getCommon().sounds().values())
            add(descriptors, sound.chunkInfos().get(0));
        return descriptors.values().stream().sorted(Comparator.comparing(AssetContainerView.ChunkInfo::type)).toList();
    }

    private static void addBlob(Map<String, AssetContainerView.ChunkInfo> descriptors, ModelFileView view, int blobId)
        throws IOException {
        var name = AssetFileConstant.BLOB_CHUNK_PREFIX + blobId;
        var chunk = view.getFileView().getAssetView().getChunkInfo(name);
        if (chunk == null)
            throw AssetLoadException.content("Target chunk is missing: " + name);
        add(descriptors, chunk);
    }

    private static void addBc7(Map<String, AssetContainerView.ChunkInfo> descriptors, ModelFileView view, int blobId)
        throws IOException {
        var chunk = Bc7TextureChunk.find(view.getFileView().getAssetView(), blobId);
        if (chunk != null)
            add(descriptors, chunk);
    }

    private static void add(Map<String, AssetContainerView.ChunkInfo> descriptors, AssetContainerView.ChunkInfo chunk)
        throws IOException {
        var previous = descriptors.putIfAbsent(chunk.type(), chunk);
        if (previous != null && (previous.offset() != chunk.offset() || previous.size() != chunk.size()
            || previous.decodeSize() != chunk.decodeSize() || !previous.encoding().equals(chunk.encoding())
            || !Arrays.equals(previous.hash(), chunk.hash()))) {
            throw AssetLoadException.content("Conflicting target chunk: " + chunk.type());
        }
    }
}
