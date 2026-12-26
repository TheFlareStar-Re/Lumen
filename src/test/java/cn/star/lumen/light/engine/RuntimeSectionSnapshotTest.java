package cn.star.lumen.light.engine;

import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import net.minecraft.core.IdMapper;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeSectionSnapshotTest {
    private static final MethodHandle BORROW_SHORT;
    private static final MethodHandle RETURN_SHORT;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Method borrowShortMethod = RuntimeSectionSnapshot.class.getDeclaredMethod("borrowShortArray");
            Method returnShortMethod = RuntimeSectionSnapshot.class.getDeclaredMethod("returnShortArray", short[].class);
            borrowShortMethod.setAccessible(true);
            returnShortMethod.setAccessible(true);
            BORROW_SHORT = lookup.unreflect(borrowShortMethod).asType(MethodType.methodType(short[].class));
            RETURN_SHORT = lookup.unreflect(returnShortMethod).asType(MethodType.methodType(void.class, short[].class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Test
    void uniformSectionResolvesMaterialOnceAndDoesNotReadLiveChanges() {
        Object air = new Object();
        Object stone = new Object();
        var states = states(air, stone);
        AtomicInteger lookups = new AtomicInteger();
        var snapshot = RuntimeSectionSnapshot.capture(states, new RuntimeSectionSnapshot.MaterialResolver<>() {
            @Override
            public int staticMaterial(Object state) {
                lookups.incrementAndGet();
                return state == air ? 512 : 15;
            }

            @Override
            public int dynamicMaterial(Object state, int index) {
                return fail("No dynamic materials");
            }
        });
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
        var snapshot = RuntimeSectionSnapshot.capture(states, new RuntimeSectionSnapshot.MaterialResolver<>() {
            @Override
            public int staticMaterial(Object state) {
                lookups.incrementAndGet();
                return state == torch ? 224 : 512;
            }

            @Override
            public int dynamicMaterial(Object state, int index) {
                return fail("No dynamic materials");
            }
        });
        states.set(15, 8, 0, air);
        states.set(1, 1, 1, torch);
        assertEquals(2, lookups.get());
        assertEquals(224, snapshot.material(15, 8, 0));
        assertEquals(512, snapshot.material(1, 1, 1));
        snapshot.release();
    }

    @Test
    void dynamicMaterialsAreCapturedAtTheirPositionsBeforeWorkerReads() {
        Object air = new Object();
        Object dynamic = new Object();
        var states = states(air, dynamic);
        states.set(3, 4, 5, dynamic);
        states.set(6, 7, 8, dynamic);
        AtomicInteger calls = new AtomicInteger();
        var snapshot = RuntimeSectionSnapshot.capture(states, new RuntimeSectionSnapshot.MaterialResolver<>() {
            @Override
            public int staticMaterial(Object state) {
                return state == dynamic ? -1 : 512;
            }

            @Override
            public int dynamicMaterial(Object state, int index) {
                calls.incrementAndGet();
                return index == ((4 << 8) | (5 << 4) | 3) ? 0x8123 : 15;
            }
        });
        states.set(3, 4, 5, air);
        assertEquals(2, calls.get());
        assertEquals(0x8123, snapshot.material(3, 4, 5));
        assertEquals(15, snapshot.material(6, 7, 8));
        assertEquals(512, snapshot.material(0, 0, 0));
        assertEquals(2, calls.get());
        snapshot.release();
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
        var snapshot = RuntimeSectionSnapshot.capture(states, new RuntimeSectionSnapshot.MaterialResolver<>() {
            @Override
            public int staticMaterial(Object state) {
                lookups.incrementAndGet();
                for (int i = 0; i < values.length; i++) {
                    if (state == values[i]) return i;
                }
                throw new AssertionError();
            }

            @Override
            public int dynamicMaterial(Object state, int index) {
                return fail("No dynamic materials");
            }
        });
        assertEquals(300, lookups.get());
        for (int i = 0; i < values.length; i++) {
            assertEquals(i, snapshot.material(i & 15, i >> 8, (i >> 4) & 15));
        }
        snapshot.release();
    }

    @Test
    void materialUniformMultiStateSectionSkipsContainerCopy() throws Exception {
        Object stone = new Object();
        Object deepslate = new Object();
        var states = states(stone, deepslate);
        states.set(1, 2, 3, deepslate);
        int opaqueMat = LightMaterial.pack(15, 0, LightMaterial.FLAG_OCCLUDES);
        var snapshot = RuntimeSectionSnapshot.capture(states, new RuntimeSectionSnapshot.MaterialResolver<>() {
            @Override
            public int staticMaterial(Object state) {
                return opaqueMat;
            }

            @Override
            public int dynamicMaterial(Object state, int index) {
                return fail("No dynamic materials");
            }
        });
        assertEquals(opaqueMat, snapshot.uniform());
        for (String fieldName : new String[]{"rawCopy", "paletteMaterials", "resolvedMaterials", "fallbackStates"}) {
            var field = RuntimeSectionSnapshot.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            assertNull(field.get(snapshot), fieldName + " should be null for uniform snapshot");
        }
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
        var snapshot = RuntimeSectionSnapshot.capture(states, new RuntimeSectionSnapshot.MaterialResolver<>() {
            @Override
            public int staticMaterial(Object state) {
                return state == dynamic ? -1 : (state == stone ? stoneMat : airMat);
            }

            @Override
            public int dynamicMaterial(Object state, int index) {
                return dynMat;
            }
        });

        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16, 0, 16, 0, 1, 16, 256, 4096);
        RegionLightData data = new RegionLightData(bounds);
        snapshot.populate(data, 0, 0, 0);

        assertEquals(airMat, data.packedMaterial(data.localIndex(0, 0, 0)));
        assertEquals(stoneMat, data.packedMaterial(data.localIndex(2, 3, 4)));
        assertEquals(15, data.opacity[data.localIndex(2, 3, 4)] & 0xF);
        assertEquals(dynMat, data.packedMaterial(data.localIndex(5, 6, 7)));
        assertEquals(4, data.opacity[data.localIndex(5, 6, 7)] & 0xF);
        assertEquals(12, data.emission[data.localIndex(5, 6, 7)] & 0xF);
        assertTrue(data.emittingSections.get(data.sectionLinearIndexLocal(5, 6, 7)));
        snapshot.release();
    }

    @Test
    void directAccessBitUnpackingHandlesLocalAndGlobalPalettesUpTo16BitsAndReleasesPools() throws Exception {
        var directField = RuntimeSectionSnapshot.class.getDeclaredField("DIRECT_ACCESS_AVAILABLE");
        directField.setAccessible(true);
        assertTrue((boolean) directField.get(null));

        // 覆盖 LinearPalette (bits=4), HashMapPalette (bits=5, 8) 与 GlobalPalette (300/1200/4096 状态 -> bits=9..16)。
        for (int distinctStates : new int[]{3, 20, 130, 300, 1200, 4096}) {
            Object[] values = new Object[distinctStates];
            for (int i = 0; i < distinctStates; i++) {
                values[i] = new Object();
            }
            var states = states(values);
            java.util.IdentityHashMap<Object, Integer> expectedMap = new java.util.IdentityHashMap<>(distinctStates);
            for (int i = 0; i < distinctStates; i++) {
                int emission = (i % 7 == 0) ? (i % 15) : 0;
                expectedMap.put(values[i], LightMaterial.pack(i & 15, emission, (i & 31)));
            }
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int cell = (y << 8) | (z << 4) | x;
                        int pick = distinctStates >= 4096 ? cell : (x + z * 3 + y * 7) % distinctStates;
                        states.set(x, y, z, values[pick]);
                    }
                }
            }
            var snapshot = RuntimeSectionSnapshot.capture(states, new RuntimeSectionSnapshot.MaterialResolver<>() {
                @Override
                public int staticMaterial(Object state) {
                    return expectedMap.get(state);
                }

                @Override
                public int dynamicMaterial(Object state, int index) {
                    return fail("No dynamic materials");
                }
            });

            RegionBounds clipped = new RegionBounds(0, 0, 1, 0, 16, 16,
                    3, 13, 0, 1, 10, 256, 2560);
            RegionLightData data = new RegionLightData(clipped);
            snapshot.populate(data, 0, 0, 0);
            for (int y = 3; y < 13; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int cell = (y << 8) | (z << 4) | x;
                        int pick = distinctStates >= 4096 ? cell : (x + z * 3 + y * 7) % distinctStates;
                        int expected = expectedMap.get(values[pick]);
                        assertEquals(expected, data.packedMaterial(data.localIndex(x, y - 3, z)));
                    }
                }
            }
            snapshot.release();
            snapshot.release();
        }
    }

    @Test
    void globalPaletteWithDynamicStatesCapturesAndPopulatesAccurately() {
        Object[] values = new Object[300];
        for (int i = 0; i < values.length; i++) {
            values[i] = new Object();
        }
        var states = states(values);
        for (int i = 0; i < values.length; i++) {
            states.set(i & 15, i >> 8, (i >> 4) & 15, values[i]);
        }
        var snapshot = RuntimeSectionSnapshot.capture(states, new RuntimeSectionSnapshot.MaterialResolver<>() {
            @Override
            public int staticMaterial(Object state) {
                return state == values[5] ? -1 : LightMaterial.pack(1, 0, LightMaterial.FLAG_GLASS);
            }

            @Override
            public int dynamicMaterial(Object state, int index) {
                return LightMaterial.pack(7, 11, LightMaterial.FLAG_OCCLUDES);
            }
        });

        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16, 0, 16, 0, 1, 16, 256, 4096);
        RegionLightData data = new RegionLightData(bounds);
        snapshot.populate(data, 0, 0, 0);
        assertEquals(LightMaterial.pack(7, 11, LightMaterial.FLAG_OCCLUDES),
                data.packedMaterial(data.localIndex(5, 0, 0)));
        assertEquals(LightMaterial.pack(1, 0, LightMaterial.FLAG_GLASS),
                data.packedMaterial(data.localIndex(6, 0, 0)));
        snapshot.release();
    }

    @Test
    void boundedPoolBorrowReturnAllocatesZeroBytesInSteadyState() throws Throwable {
        Field shortPoolField = RuntimeSectionSnapshot.class.getDeclaredField("SHORT_POOL");
        shortPoolField.setAccessible(true);
        Object pool = shortPoolField.get(null);
        Method offer = pool.getClass().getDeclaredMethod("offer", Object.class);
        Method poll = pool.getClass().getDeclaredMethod("poll");
        offer.setAccessible(true);
        poll.setAccessible(true);

        short[] item = new short[4096];
        for (int i = 0; i < 1024; i++) {
            Object existing = poll.invoke(pool);
            if (existing == null) {
                break;
            }
        }
        assertTrue((boolean) offer.invoke(pool, (Object) item));

        com.sun.management.ThreadMXBean mxBean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        boolean supported = mxBean.isThreadAllocatedMemorySupported();
        if (supported && !mxBean.isThreadAllocatedMemoryEnabled()) {
            mxBean.setThreadAllocatedMemoryEnabled(true);
        }

        // 固定预热满 40,000 次以跨过 HotSpot Tier 4 编译阈值，再对同一静态方法采样。
        for (int warm = 0; warm < 20; warm++) {
            measureShortPoolCycles(supported ? mxBean : null, item, 2_000);
        }

        if (supported) {
            long minAllocated = Long.MAX_VALUE;
            for (int attempt = 0; attempt < 3; attempt++) {
                long allocated = measureShortPoolCycles(mxBean, item, 2_000);
                if (allocated < minAllocated) {
                    minAllocated = allocated;
                }
                if (minAllocated == 0L) {
                    break;
                }
            }
            assertEquals(0L, minAllocated, "Steady-state pool borrow/return should allocate zero bytes");
        } else {
            measureShortPoolCycles(null, item, 2_000);
        }
    }

    private static long measureShortPoolCycles(com.sun.management.ThreadMXBean mxBean,
                                               short[] expected,
                                               int iterations) throws Throwable {
        long before = mxBean != null ? mxBean.getCurrentThreadAllocatedBytes() : 0L;
        for (int i = 0; i < iterations; i++) {
            short[] s = (short[]) BORROW_SHORT.invokeExact();
            if (s != expected) {
                throw new AssertionError("Unexpected array instance in steady state");
            }
            RETURN_SHORT.invokeExact(s);
        }
        return mxBean != null ? mxBean.getCurrentThreadAllocatedBytes() - before : 0L;
    }

    @Test
    void boundedPoolPreventsDuplicateHandoffAndEnforcesCapacityUnderContention() throws Exception {
        Class<?> poolClass = null;
        for (Class<?> nested : RuntimeSectionSnapshot.class.getDeclaredClasses()) {
            if ("BoundedArrayPool".equals(nested.getSimpleName())) {
                poolClass = nested;
                break;
            }
        }
        assertNotNull(poolClass);
        Constructor<?> ctor = poolClass.getDeclaredConstructor(int.class);
        ctor.setAccessible(true);
        Method offer = poolClass.getDeclaredMethod("offer", Object.class);
        Method poll = poolClass.getDeclaredMethod("poll");
        offer.setAccessible(true);
        poll.setAccessible(true);

        int capacity = 64;
        Object pool = ctor.newInstance(capacity);
        Set<Object> unique = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int i = 0; i < capacity; i++) {
            short[] arr = new short[4];
            unique.add(arr);
            assertTrue((boolean) offer.invoke(pool, (Object) arr));
        }
        assertFalse((boolean) offer.invoke(pool, (Object) new short[4]));

        int threads = 8;
        int opsPerThread = 2000;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger dropped = new AtomicInteger();
        Set<Object> inFlight = Collections.newSetFromMap(new IdentityHashMap<>());
        Object lock = new Object();

        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < opsPerThread; i++) {
                        short[] item = (short[]) poll.invoke(pool);
                        if (item != null) {
                            synchronized (lock) {
                                if (!unique.contains(item)) {
                                    throw new AssertionError("Foreign array returned from pool");
                                }
                                if (!inFlight.add(item)) {
                                    throw new AssertionError("Duplicate array handoff detected");
                                }
                            }
                            Thread.yield();
                            synchronized (lock) {
                                inFlight.remove(item);
                            }
                            if (!(boolean) offer.invoke(pool, (Object) item)) {
                                dropped.incrementAndGet();
                            }
                        }
                    }
                } catch (Throwable throwable) {
                    failure.compareAndSet(null, throwable);
                } finally {
                    done.countDown();
                }
            }).start();
        }

        start.countDown();
        done.await();
        if (failure.get() != null) {
            throw new AssertionError("Concurrent pool stress test failed", failure.get());
        }

        Set<Object> drained = Collections.newSetFromMap(new IdentityHashMap<>());
        while (true) {
            Object item = poll.invoke(pool);
            if (item == null) {
                break;
            }
            assertTrue(unique.contains(item));
            assertTrue(drained.add(item));
        }
        assertEquals(capacity - dropped.get(), drained.size());
    }

    private static PalettedContainer<Object> states(Object... values) {
        IdMapper<Object> registry = new IdMapper<>();
        for (Object value : values) registry.add(value);
        return new PalettedContainer<>(registry, values[0], PalettedContainer.Strategy.SECTION_STATES);
    }
}
