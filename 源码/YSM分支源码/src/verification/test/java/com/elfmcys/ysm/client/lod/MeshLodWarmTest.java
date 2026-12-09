package com.elfmcys.ysm.client.lod;

import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SkinnedMeshProto;
import com.elfmcys.ysm.util.ProtoUtil;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class MeshLodWarmTest {
    @Test
    void warmsMissingLodEvenWhenTheMainBakeAndFirstLodAlreadyExist() throws IOException {
        var main = mesh(0, 1, 2, 2, 3, 0);
        var lod1 = mesh(0, 1, 2);
        var lod2 = mesh(2, 3, 0);
        var source = ModelDataProto.newBuilder().putGeoModels(MeshLodRuntime.GEO_KEY,
            ByteBuffer.wrap(sidecar(lod1, lod2))).build();
        var geometry = GeoModelProto.newBuilder()
            .setProperties(GeoPropertiesProto.newBuilder().setTextureWidth(16).setTextureHeight(16).build())
            .setMesh(ByteBuffer.wrap(main)).build();
        MeshLodRuntime.registerGeo(geometry, source, "main");

        var checked = new ArrayList<String>();
        var baked = MeshLodRuntime.warmLevels(geometry, "player/default/main", (name, level) -> {
            checked.add(name);
            var buffer = level.mesh().duplicate();
            var payload = new byte[buffer.remaining()];
            buffer.get(payload);
            var triangles = SkinnedMeshProto.parseFrom(payload).triangles();
            if (name.endsWith("#lod1")) {
                assertEquals(0, triangles.get(0));
                return false;
            }
            assertEquals(2, triangles.get(0));
            assertEquals(0, triangles.get(2));
            return true;
        });

        assertEquals(List.of("player/default/main#lod1", "player/default/main#lod2"), checked);
        assertEquals(1, baked);
    }

    private static byte[] mesh(int... indices) throws IOException {
        var builder = SkinnedMeshProto.newBuilder();
        for (var index : indices)
            builder.addTriangles(index);
        return ProtoUtil.serializeToArray(builder.build());
    }

    private static byte[] sidecar(byte[] first, byte[] second) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            write(zip, "lod.json",
                "{\"format\":1,\"levels\":[{\"error\":0.1},{\"error\":0.2}]}".getBytes(StandardCharsets.UTF_8));
            write(zip, "lod1.mesh", first);
            write(zip, "lod2.mesh", second);
        }
        return bytes.toByteArray();
    }

    private static void write(ZipOutputStream zip, String name, byte[] value) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(value);
        zip.closeEntry();
    }
}




