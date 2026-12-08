package cn.star.lumen.light.engine;

import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import net.minecraft.core.IdMapper;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WorldgenMaterialRowsTest {
    private final Object air = new Object();
    private final Object stone = new Object();
    private final Object lamp = new Object();
    private final WorldgenMaterialRows<Object> rows = new WorldgenMaterialRows<>(new Object[16]);
    private final AtomicInteger lookups = new AtomicInteger();
    private int dynamicEmission = 3;

    @Test
    void uniformSectionResolvesOnceAndRespectsClippedHeight() {
        var states = states(stone);
        var data = data(0);
        populate(states, data, -13, -4);
        assertEquals(1, lookups.get());
        checkAgainstCells(states, data, -13, -4);
        assertEquals(0, data.packedMaterial(data.index(3, -14, 9)));
        assertEquals(0, data.packedMaterial(data.index(3, -4, 9)));
    }

    @Test
    void overlappingJobsReuseStaticRowsAndDetectSingleCellEdits() {
        var states = states(air);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) states.set(8, y, z, stone);
        }
        var first = data(0);
        populate(states, first, -16, 0);
        assertEquals(16, lookups.get());
        checkAgainstCells(states, first, -16, 0);
        var adjacent = data(1);
        lookups.set(0);
        populate(states, adjacent, -16, 0);
        assertEquals(0, lookups.get());
        checkAgainstCells(states, adjacent, -16, 0);
        // 修改的格子不参与槽位哈希，必须靠完整身份比较发现。
        states.set(3, 6, 9, stone);
        populate(states, adjacent, -16, 0);
        assertTrue(lookups.get() > 0);
        checkAgainstCells(states, adjacent, -16, 0);
        var reloaded = states(stone);
        populate(reloaded, adjacent, -16, 0);
        checkAgainstCells(reloaded, adjacent, -16, 0);
    }

    @Test
    void dynamicMaterialIsResolvedWithCurrentPositionAndContext() {
        var states = states(lamp);
        var data = data(0);
        populate(states, data, -16, 0);
        assertEquals(4096, lookups.get());
        checkAgainstCells(states, data, -16, 0);
        dynamicEmission++;
        states.set(8, 3, 5, stone);
        populate(states, data, -16, 0);
        checkAgainstCells(states, data, -16, 0);
    }

    @Test
    void nullMaterialFlagsModeSkipsFlagsWriteAndPopulatesLightProperties() {
        var states = states(air);
        states.set(4, 5, 6, lamp);
        RegionLightData data = new RegionLightData(new RegionBounds(0, 0, 1, 1, 48, 48,
                -16, 0, -1, 1, 16, 2304, 36864), false);
        assertNull(data.materialFlags);
        data.beginFullPopulate();
        populate(states, data, -16, 0);
        assertTrue(data.emittingSections.get(data.sectionLinearIndex(0, -1, 0)));
        int idx = data.index(4, -11, 6);
        assertEquals(dynamicEmission, data.emission[idx] & 0xF);
    }

    private void populate(PalettedContainer<Object> states, RegionLightData data, int start, int end) {
        rows.populate(states, 0, 0, start, end, data, s -> s == lamp, (s, x, y, z) -> {
            lookups.incrementAndGet();
            return material(s, x, y, z);
        });
    }

    private void checkAgainstCells(PalettedContainer<Object> states, RegionLightData data, int start, int end) {
        for (int y = start; y < end; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int expected = material(states.get(x, y & 15, z), x, y, z);
                    int i = data.index(x, y, z);
                    assertEquals(expected & 0xFFFF, data.packedMaterial(i));
                    assertEquals(LightMaterial.opacity(expected), data.opacity[i]);
                    assertEquals(LightMaterial.emission(expected), data.emission[i]);
                }
            }
        }
    }

    private int material(Object state, int x, int y, int z) {
        if (state == lamp) return LightMaterial.packLight((x + y + z) & 15, dynamicEmission);
        return state == stone ? 15 : 512;
    }

    private PalettedContainer<Object> states(Object initial) {
        IdMapper<Object> registry = new IdMapper<>();
        registry.add(air);
        registry.add(stone);
        registry.add(lamp);
        return new PalettedContainer<>(registry, initial, PalettedContainer.Strategy.SECTION_STATES);
    }

    private static RegionLightData data(int chunkX) {
        return new RegionLightData(new RegionBounds(chunkX, 0, 1, 1, 48, 48,
                -16, 0, -1, 1, 16, 2304, 36864));
    }
}
