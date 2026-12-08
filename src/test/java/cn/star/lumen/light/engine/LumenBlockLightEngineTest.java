package cn.star.lumen.light.engine;

import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.runtime.RuntimeLightChangeBuffer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LumenBlockLightEngineTest {
    @Test
    void haloTorchLightsCoreAcrossChunkEdgeAndRemovalClearsIt() {
        RegionBounds bounds = new RegionBounds(0, 0, 1, 1, 48, 48,
                0, 16, 0, 1, 16, 2304, 36864);
        RegionLightData data = new RegionLightData(bounds);
        int torch = data.index(-1, 8, 8);
        int insideCore = data.index(0, 8, 8);
        data.emission[torch] = 14;
        LumenBlockLightEngine engine = new LumenBlockLightEngine();
        engine.compute(data);
        assertEquals(13, data.blockLight[insideCore] & 0xF);
        assertEquals(1, data.blockLight[data.index(12, 8, 8)] & 0xF);

        data.emission[torch] = 0;
        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer(1);
        changes.addLight(torch, LightMaterial.packLight(0, 14), LightMaterial.packLight(0, 0));
        engine.applyRuntimeChanges(data, changes);
        assertEquals(0, data.blockLight[insideCore] & 0xF);
        assertEquals(0, data.blockLight[data.index(12, 8, 8)] & 0xF);
    }

    @Test
    void fastBatchPropagatesTorchLightBeyondImmediateNeighbors() {
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16,
                0, 16, 0, 1, 16, 256, 4096);
        RegionLightData data = new RegionLightData(bounds);
        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer(2);
        changes.addLight(data.localIndex(8, 8, 8), LightMaterial.packLight(0, 0), LightMaterial.packLight(0, 14));
        changes.addLight(data.localIndex(2, 2, 2), LightMaterial.packLight(0, 0), LightMaterial.packLight(0, 14));

        new LumenBlockLightEngine().applyRuntimeChangesFast(data, changes);

        assertEquals(14, data.blockLight[data.localIndex(8, 8, 8)] & 0xF);
        assertEquals(13, data.blockLight[data.localIndex(9, 8, 8)] & 0xF);
        assertEquals(9, data.blockLight[data.localIndex(13, 8, 8)] & 0xF);
    }

    @Test
    void unchangedDarkCellBlockChangeDoesNotDirtySection() {
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16,
                0, 32, 0, 2, 32, 256, 8192);
        RegionLightData data = new RegionLightData(bounds);
        LumenBlockLightEngine engine = new LumenBlockLightEngine();
        engine.compute(data);
        data.clearDirty();

        // 暗格换透明方块（opacity 15 -> 0, emission 0 -> 0, oldLight == 0）：不应标脏 section
        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer(1);
        changes.addLight(data.localIndex(4, 20, 4), LightMaterial.packLight(15, 0), LightMaterial.packLight(0, 0));
        engine.applyRuntimeChanges(data, changes);

        org.junit.jupiter.api.Assertions.assertTrue(data.dirtyBlockSections.isEmpty());
    }

    @Test
    void emissionTrackingClearsStaleBlockLightAndMarksZeroSections() {
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16,
                0, 32, 0, 2, 32, 256, 8192);
        RegionLightData data = new RegionLightData(bounds);
        java.util.Arrays.fill(data.blockLight, (byte) 9);

        data.beginFullPopulate();
        LumenBlockLightEngine engine = new LumenBlockLightEngine();
        engine.compute(data);

        assertEquals(0, data.blockLight[data.localIndex(5, 5, 5)] & 0xF);
        assertTrue(data.isBlockSectionDefinitelyZero(data.sectionLinearIndexLocal(0, 0, 0)));
        assertTrue(data.isBlockSectionDefinitelyZero(data.sectionLinearIndexLocal(0, 16, 0)));

        data.beginFullPopulate();
        int torch = data.localIndex(8, 2, 8);
        data.emission[torch] = 14;
        data.markEmittingSectionLocal(8, 2, 8);
        engine.compute(data);

        assertEquals(14, data.blockLight[torch] & 0xF);
        assertEquals(0, data.blockLight[data.localIndex(8, 20, 8)] & 0xF);
        org.junit.jupiter.api.Assertions.assertFalse(data.isBlockSectionDefinitelyZero(data.sectionLinearIndexLocal(8, 2, 8)));
        assertTrue(data.isBlockSectionDefinitelyZero(data.sectionLinearIndexLocal(8, 20, 8)));
    }
}
