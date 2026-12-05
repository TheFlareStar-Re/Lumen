package cn.star.lumen.light.engine;

import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import net.minecraft.core.IdMapper;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeSectionSnapshotTest {
    @Test
    void uniformSectionResolvesMaterialOnceAndDoesNotReadLiveChanges() {
        Object air = new Object();
        Object stone = new Object();
        var states = states(air, stone);
        AtomicInteger lookups = new AtomicInteger();
        var snapshot = RuntimeSectionSnapshot.capture(states, state -> {
            lookups.incrementAndGet();
            return state == air ? 512 : 15;
        }, (state, index) -> fail("No dynamic materials"));
        states.set(0, 0, 0, stone);
        assertEquals(1, lookups.get());
        assertEquals(512, snapshot.uniform());
        assertEquals(512, snapshot.material(0, 0, 0));
    }

    @Test
    void mixedSectionResolvesStaticMaterialsPerPaletteEntry() {
        Object air = new Object();
        Object torch = new Object();
        var states = states(air, torch);
        states.set(15, 8, 0, torch);
        AtomicInteger lookups = new AtomicInteger();
        var snapshot = RuntimeSectionSnapshot.capture(states, state -> {
            lookups.incrementAndGet();
            return state == torch ? 224 : 512;
        }, (state, index) -> fail("No dynamic materials"));
        states.set(15, 8, 0, air);
        states.set(1, 1, 1, torch);
        assertEquals(2, lookups.get());
        assertEquals(224, snapshot.material(15, 8, 0));
        assertEquals(512, snapshot.material(1, 1, 1));
    }

    @Test
    void dynamicMaterialsAreCapturedAtTheirPositionsBeforeWorkerReads() {
        Object air = new Object();
        Object dynamic = new Object();
        var states = states(air, dynamic);
        states.set(3, 4, 5, dynamic);
        states.set(6, 7, 8, dynamic);
        AtomicInteger calls = new AtomicInteger();
        var snapshot = RuntimeSectionSnapshot.capture(states, state -> state == dynamic ? -1 : 512,
                (state, index) -> {
                    calls.incrementAndGet();
                    return index == ((4 << 8) | (5 << 4) | 3) ? 0x8123 : 15;
                });
        states.set(3, 4, 5, air);
        assertEquals(2, calls.get());
        assertEquals(0x8123, snapshot.material(3, 4, 5));
        assertEquals(15, snapshot.material(6, 7, 8));
        assertEquals(512, snapshot.material(0, 0, 0));
        assertEquals(2, calls.get());
    }

    @Test
    void globalPaletteCapturesEveryUsedState() {
        Object[] values = new Object[300];
        for (int i = 0; i < values.length; i++) {
            values[i] = new Object();
        }
        var states = states(values);
        for (int i = 0; i < values.length; i++) {
            states.set(i & 15, i >> 8, (i >> 4) & 15, values[i]);
        }
        AtomicInteger lookups = new AtomicInteger();
        var snapshot = RuntimeSectionSnapshot.capture(states, state -> {
            lookups.incrementAndGet();
            for (int i = 0; i < values.length; i++) {
                if (state == values[i]) return i;
            }
            throw new AssertionError();
        }, (state, index) -> fail("No dynamic materials"));
        assertEquals(300, lookups.get());
        for (int i = 0; i < values.length; i++) {
            assertEquals(i, snapshot.material(i & 15, i >> 8, (i >> 4) & 15));
        }
    }

    @Test
    void materialUniformMultiStateSectionSkipsContainerCopy() throws Exception {
        Object stone = new Object();
        Object deepslate = new Object();
        var states = states(stone, deepslate);
        states.set(1, 2, 3, deepslate);
        int opaqueMat = LightMaterial.pack(15, 0, LightMaterial.FLAG_OCCLUDES);
        var snapshot = RuntimeSectionSnapshot.capture(states, state -> opaqueMat,
                (state, index) -> fail("No dynamic materials"));
        assertEquals(opaqueMat, snapshot.uniform());
        var statesField = RuntimeSectionSnapshot.class.getDeclaredField("states");
        statesField.setAccessible(true);
        assertNull(statesField.get(snapshot));
    }

    @Test
    void populateWritesStaticAndDynamicSectionsAccurately() {
        Object air = new Object();
        Object stone = new Object();
        Object dynamic = new Object();
        var states = states(air, stone, dynamic);
        states.set(2, 3, 4, stone);
        states.set(5, 6, 7, dynamic);
        int airMat = LightMaterial.pack(0, 0, LightMaterial.FLAG_AIR | LightMaterial.FLAG_SKYLIGHT_DOWN);
        int stoneMat = LightMaterial.pack(15, 0, LightMaterial.FLAG_OCCLUDES);
        int dynMat = LightMaterial.pack(4, 12, LightMaterial.FLAG_OCCLUDES);
        var snapshot = RuntimeSectionSnapshot.capture(states,
                state -> state == dynamic ? -1 : (state == stone ? stoneMat : airMat),
                (state, index) -> dynMat);

        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16, 0, 16, 0, 1, 16, 256, 4096);
        RegionLightData data = new RegionLightData(bounds);
        snapshot.populate(data, 0, 0, 0);

        assertEquals(airMat, data.materials[data.localIndex(0, 0, 0)] & 0xFFFF);
        assertEquals(stoneMat, data.materials[data.localIndex(2, 3, 4)] & 0xFFFF);
        assertEquals(15, data.opacity[data.localIndex(2, 3, 4)] & 0xF);
        assertEquals(dynMat, data.materials[data.localIndex(5, 6, 7)] & 0xFFFF);
        assertEquals(4, data.opacity[data.localIndex(5, 6, 7)] & 0xF);
        assertEquals(12, data.emission[data.localIndex(5, 6, 7)] & 0xF);
    }

    private static PalettedContainer<Object> states(Object... values) {
        IdMapper<Object> registry = new IdMapper<>();
        for (Object value : values) registry.add(value);
        return new PalettedContainer<>(registry, values[0], PalettedContainer.Strategy.SECTION_STATES);
    }
}
