package com.elfmcys.ysm.format.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

class MaterialOpacityTest {
    private static HumanoidSource.Material material(String name, float a) {
        return new HumanoidSource.Material(name, null, 1f, 1f, 1f, a, HumanoidSource.BLEND, 0.5f, null);
    }

    @Test
    void wutheringWavesSeeThroughMaterialsGetHalfTheirOpacity() throws Exception {
        try (var source = new HumanoidSource()) {
            source.materials.add(material("MI_Alpha1", 1f));
            source.materials.add(material("MI_Transparent1", 0.8f));
            source.materials.add(material("MI_Cloth1", 1f));
            source.materials.add(material("MI_Alphabet", 1f));
            assertEquals(2, MaterialOpacity.apply(source));
            assertEquals(MaterialOpacity.SHEER_OPACITY, source.materials.get(0).a(), 1e-6f);
            assertEquals(0.8f * MaterialOpacity.SHEER_OPACITY, source.materials.get(1).a(), 1e-6f);
            assertEquals(1f, source.materials.get(2).a());
            assertEquals(1f, source.materials.get(3).a());
        }
    }

    @Test
    void humanoidJsonSetsAMaterialsOpacityOutright() throws Exception {
        try (var source = new HumanoidSource()) {
            source.materials.add(material("MI_Alpha1", 1f));
            source.materials.add(material("Cloth2B", 1f));
            source.materialAlpha = Map.of("MI_Alpha1", 0.3f, "Cloth2B", 0.6f);
            assertEquals(2, MaterialOpacity.apply(source));
            assertEquals(0.3f, source.materials.get(0).a(), 1e-6f);
            assertEquals(0.6f, source.materials.get(1).a(), 1e-6f);
        }
    }
}
