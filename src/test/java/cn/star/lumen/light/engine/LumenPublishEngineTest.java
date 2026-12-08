package cn.star.lumen.light.engine;

import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.runtime.LumenRelightResult;
import cn.star.lumen.light.runtime.LumenSectionData;
import cn.star.lumen.light.util.NibblePacker;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LumenPublishEngineTest {
    @Test
    void publishRegionWithLookupSkipsUnchangedSectionsAndEmitsOnlyChangedOnes() {
        int sectionsY = 4;
        int height = sectionsY * 16;
        RegionBounds bounds = new RegionBounds(2, -3, 1, 0, 16, 16,
                0, height, 0, sectionsY, height, 256, 256 * height);
        RegionLightData data = new RegionLightData(bounds);

        // 第 0/1/2 层混合光，第 3 层全 15 天空光
        Arrays.fill(data.skyLight, (byte) 15);
        data.skyLight[data.localIndex(3, 4, 5)] = 9;
        data.skyLight[data.localIndex(7, 20, 8)] = 6;
        data.skyLight[data.localIndex(11, 36, 12)] = 12;
        data.blockLight[data.localIndex(2, 2, 2)] = 10;
        data.markCoreBlockSectionsDirty();
        data.markCoreSkySectionsDirty();

        Map<Long, DataLayer> publishedBlock = new HashMap<>();
        Map<Long, DataLayer> publishedSky = new HashMap<>();
        for (int sy = 0; sy < sectionsY; sy++) {
            long pos = SectionPos.asLong(2, sy, -3);
            publishedBlock.put(pos, NibblePacker.packSection(data, data.blockLight, 32, sy, -48));
            publishedSky.put(pos, NibblePacker.packSection(data, data.skyLight, 32, sy, -48));
        }

        PublishedSectionLookup exactLookup = (layer, sectionPos) ->
                layer == LightLayer.SKY ? publishedSky.get(sectionPos) : publishedBlock.get(sectionPos);

        LumenPublishEngine engine = new LumenPublishEngine();
        assertTrue(engine.publishRegion(data, exactLookup).isEmpty());

        // 修改第 1 层天空光并重测，应仅产出 1 个 SKY section 且字节完全一致
        data.skyLight[data.localIndex(7, 20, 8)] = 13;
        List<LumenRelightResult> diffResults = engine.publishRegion(data, exactLookup);
        assertEquals(1, diffResults.size());
        List<LumenSectionData> sections = diffResults.get(0).sections();
        assertEquals(1, sections.size());
        LumenSectionData changed = sections.get(0);
        assertEquals(LightLayer.SKY, changed.layer());
        assertEquals(SectionPos.of(2, 1, -3), changed.sectionPos());

        DataLayer expected = NibblePacker.packSection(data, data.skyLight, 32, 1, -48);
        assertArrayEquals(expected.getData(), changed.dataLayer().getData());

        // 当 lookup 保守返回 null（例如存在挂起原版任务或缺失可见层）时回退全量发布
        List<LumenRelightResult> fallback = engine.publishRegion(data, (layer, sectionPos) -> null);
        assertEquals(1, fallback.size());
        assertEquals(sectionsY * 2, fallback.get(0).sections().size());
    }

    @Test
    void definitelyZeroBlockSectionsSkipUnchangedZeroAndStillClearRemovedTorches() {
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16,
                0, 32, 0, 2, 32, 256, 8192);
        RegionLightData data = new RegionLightData(bounds);
        data.beginFullPopulate();
        new LumenBlockLightEngine().compute(data);

        DataLayer existingZero = new DataLayer();
        byte[] oldTorchBytes = new byte[2048];
        oldTorchBytes[0] = 0x0E;
        DataLayer existingLit = new DataLayer(oldTorchBytes);
        long sec0 = SectionPos.asLong(0, 0, 0);
        long sec1 = SectionPos.asLong(0, 1, 0);

        PublishedSectionLookup lookup = (layer, sectionPos) -> {
            if (layer == LightLayer.SKY) return null;
            return sectionPos == sec0 ? existingLit : existingZero;
        };

        List<LumenRelightResult> results = new LumenPublishEngine().publishRegion(data, lookup);
        assertEquals(1, results.size());
        assertEquals(1, results.get(0).sections().size());
        LumenSectionData cleared = results.get(0).sections().get(0);
        assertEquals(LightLayer.BLOCK, cleared.layer());
        assertEquals(SectionPos.of(0, 0, 0), cleared.sectionPos());
        assertTrue(cleared.dataLayer().isEmpty());
    }
}
