package com.ysmguard.pack;

import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;

/**
 * Server side of the pack (no Minecraft types, so the offline test runs the same code): which published models go into
 * it, and the bytes of their chunks, exactly what YSM's server sends for a chunk request
 * ({@code chunks().readStoredVerified}), so the client's {@code ChunkDecoding.validateStored} accepts them.
 */
public final class PackExporter {
    private PackExporter() {}

    /**
     * Every published model whose content the server serves from a managed container, except built-in models (they ship
     * inside the YSM jar) and the intrinsic default; one per container, ordered by model id.
     */
    public static List<ModelContent> exportable(CatalogSnapshot catalog) {
        var intrinsic = catalog.intrinsicDefault();
        var intrinsicId = intrinsic == null ? null : intrinsic.entry().modelId();
        var containers = new HashSet<Hash256>();
        var models = new ArrayList<ModelContent>();
        for (var entry : new TreeMap<>(catalog.byModelId()).entrySet()) {
            var record = entry.getValue();
            if (record.location().rootKind() == CatalogRootKind.BUILTIN || entry.getKey().equals(intrinsicId))
                continue;
            if (record.binding().content() instanceof ManagedContainer content
                && containers.add(content.representation().containerId()))
                models.add(content);
        }
        return models;
    }

    /**
     * Writes every chunk of every model's chunk table into {@code target} (atomically, see {@link PackWriter}), except
     * the container's {@code verification} chunk: it is the container signature (all-zero hash), never a remote chunk,
     * and YSM skips it whenever it verifies all chunks.
     */
    public static PackWriter.Result export(List<? extends ModelContent> models, PackWriter.KeySource keys, Path target)
        throws IOException {
        var containers = new ArrayList<PackWriter.Container>(models.size());
        for (var content : models) {
            var identity = content.representation().identity();
            var table = new ArrayList<>(content.modelFile().getFileView().getAssetView().getChunkTable().values());
            table.removeIf(chunk -> chunk.type().equals(AssetContainerConstant.VERIFICATION_CHUNK_TYPE));
            table.sort(Comparator.comparing(AssetContainerView.ChunkInfo::type));
            var chunks = new ArrayList<PackWriter.Chunk>(table.size());
            for (var chunk : table)
                chunks.add(new PackWriter.Chunk(chunk.type(), chunk.size(),
                    () -> content.chunks().readStoredVerifiedBytes(chunk)));
            if (!chunks.isEmpty())
                containers.add(new PackWriter.Container(identity.containerId().bytes(), identity.modelId().toString(),
                    List.copyOf(chunks)));
        }
        return PackWriter.write(target, containers, keys);
    }
}
