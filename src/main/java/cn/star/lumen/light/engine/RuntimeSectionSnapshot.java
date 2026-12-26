package cn.star.lumen.light.engine;

import cn.star.lumen.Lumen;
import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.LightMaterialCache;
import cn.star.lumen.light.region.RegionLightData;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;

final class RuntimeSectionSnapshot<T> {
    private static final int SECTION_CELLS = 4096;
    private static final int MAX_SHORT_POOLED = 128;

    private static final int[] LONG_POOL_LENGTHS = {64, 128, 196, 256, 342, 410, 456, 512, 586, 683, 820, 1024};
    private static final int[] LONG_POOL_CAPS = {64, 64, 64, 512, 256, 256, 256, 256, 64, 64, 64, 64};
    @SuppressWarnings("unchecked")
    private static final BoundedArrayPool<long[]>[] LONG_POOLS = new BoundedArrayPool[LONG_POOL_LENGTHS.length];

    private static final int[] INT_POOL_LENGTHS = {16, 32, 64, 128, 256};
    private static final int[] INT_POOL_CAPS = {512, 256, 256, 128, 128};
    @SuppressWarnings("unchecked")
    private static final BoundedArrayPool<int[]>[] INT_POOLS = new BoundedArrayPool[INT_POOL_LENGTHS.length];

    private static final BoundedArrayPool<short[]> SHORT_POOL = new BoundedArrayPool<>(MAX_SHORT_POOLED);

    private static final MethodHandle GET_DATA;
    private static final MethodHandle GET_STORAGE;
    private static final MethodHandle GET_PALETTE;
    private static final boolean DIRECT_ACCESS_AVAILABLE;

    static {
        for (int i = 0; i < LONG_POOL_LENGTHS.length; i++) {
            LONG_POOLS[i] = new BoundedArrayPool<>(LONG_POOL_CAPS[i]);
        }
        for (int i = 0; i < INT_POOL_LENGTHS.length; i++) {
            INT_POOLS[i] = new BoundedArrayPool<>(INT_POOL_CAPS[i]);
        }
        MethodHandle dataGetter = null;
        MethodHandle storageGetter = null;
        MethodHandle paletteGetter = null;
        boolean available = false;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Field dataField = null;
            for (Field field : PalettedContainer.class.getDeclaredFields()) {
                if (field.getType().getName().endsWith("$Data")) {
                    dataField = field;
                    break;
                }
            }
            if (dataField != null) {
                dataField.setAccessible(true);
                Class<?> dataClass = dataField.getType();
                Method storageMethod = null;
                Method paletteMethod = null;
                for (Method method : dataClass.getDeclaredMethods()) {
                    if (method.getParameterCount() != 0) {
                        continue;
                    }
                    if (method.getReturnType() == BitStorage.class) {
                        storageMethod = method;
                    } else if (method.getReturnType() == Palette.class) {
                        paletteMethod = method;
                    }
                }
                if (storageMethod != null && paletteMethod != null) {
                    storageMethod.setAccessible(true);
                    paletteMethod.setAccessible(true);
                    dataGetter = lookup.unreflectGetter(dataField)
                            .asType(MethodType.methodType(Object.class, PalettedContainer.class));
                    storageGetter = lookup.unreflect(storageMethod)
                            .asType(MethodType.methodType(BitStorage.class, Object.class));
                    paletteGetter = lookup.unreflect(paletteMethod)
                            .asType(MethodType.methodType(Palette.class, Object.class));
                    available = true;
                }
            }
        } catch (Throwable throwable) {
            Lumen.LOGGER.warn("Failed to bind direct PalettedContainer accessors; falling back to copy()", throwable);
        }
        GET_DATA = dataGetter;
        GET_STORAGE = storageGetter;
        GET_PALETTE = paletteGetter;
        DIRECT_ACCESS_AVAILABLE = available;
    }

    private final int uniform;
    private long[] rawCopy;
    private final int bits;
    private int[] paletteMaterials;
    private short[] resolvedMaterials;
    private final PalettedContainer<T> fallbackStates;
    private final IdentityHashMap<T, Integer> fallbackMaterials;

    private RuntimeSectionSnapshot(int uniform,
                                   long[] rawCopy,
                                   int bits,
                                   int[] paletteMaterials,
                                   short[] resolvedMaterials,
                                   PalettedContainer<T> fallbackStates,
                                   IdentityHashMap<T, Integer> fallbackMaterials) {
        this.uniform = uniform;
        this.rawCopy = rawCopy;
        this.bits = bits;
        this.paletteMaterials = paletteMaterials;
        this.resolvedMaterials = resolvedMaterials;
        this.fallbackStates = fallbackStates;
        this.fallbackMaterials = fallbackMaterials;
    }

    private static <T> RuntimeSectionSnapshot<T> uniformSnapshot(int uniform) {
        return new RuntimeSectionSnapshot<>(uniform, null, 0, null, null, null, null);
    }

    private static <T> RuntimeSectionSnapshot<T> bitPackedSnapshot(long[] rawCopy, int bits, int[] paletteMaterials) {
        return new RuntimeSectionSnapshot<>(-1, rawCopy, bits, paletteMaterials, null, null, null);
    }

    private static <T> RuntimeSectionSnapshot<T> resolvedSnapshot(short[] resolvedMaterials) {
        return new RuntimeSectionSnapshot<>(-1, null, 0, null, resolvedMaterials, null, null);
    }

    private static <T> RuntimeSectionSnapshot<T> fallbackSnapshot(PalettedContainer<T> states,
                                                                  IdentityHashMap<T, Integer> materials,
                                                                  short[] resolvedMaterials) {
        return new RuntimeSectionSnapshot<>(-1, null, 0, null, resolvedMaterials, states, materials);
    }

    static RuntimeSectionSnapshot<BlockState> capture(PalettedContainer<BlockState> liveStates,
                                                      BlockGetter level,
                                                      LightMaterialCache cache,
                                                      BlockPos.MutableBlockPos pos,
                                                      int sectionX,
                                                      int sectionY,
                                                      int sectionZ) {
        return capture(liveStates, new BlockStateMaterialResolver(level, cache, pos).at(sectionX, sectionY, sectionZ));
    }

    @SuppressWarnings("unchecked")
    static <T> RuntimeSectionSnapshot<T> capture(PalettedContainer<T> liveStates, MaterialResolver<T> resolver) {
        cn.star.lumen.test.LumenBenchmarkSupport.count("lumen.runtime.snapshot.sections");
        if (!DIRECT_ACCESS_AVAILABLE) {
            return captureFallback(liveStates, resolver);
        }

        BitStorage storage;
        Palette<T> palette;
        try {
            Object data = GET_DATA.invokeExact(liveStates);
            storage = (BitStorage) GET_STORAGE.invokeExact(data);
            palette = (Palette<T>) GET_PALETTE.invokeExact(data);
        } catch (Throwable throwable) {
            return captureFallback(liveStates, resolver);
        }

        int storageBits = storage.getBits();
        if (storage instanceof ZeroBitStorage || storageBits == 0) {
            T only = palette.valueFor(0);
            int mat = resolver.staticMaterial(only);
            if (mat >= 0) {
                return uniformSnapshot(mat);
            }
            short[] resolved = borrowShortArray();
            try {
                cn.star.lumen.test.LumenBenchmarkSupport.count("lumen.runtime.snapshot.dynamicBytes", SECTION_CELLS * 2L);
                for (int index = 0; index < SECTION_CELLS; index++) {
                    resolved[index] = (short) resolver.dynamicMaterial(only, index);
                }
                return resolvedSnapshot(resolved);
            } catch (Throwable throwable) {
                returnShortArray(resolved);
                throw throwable;
            }
        }

        if (palette instanceof GlobalPalette) {
            return captureGlobalPalette(storage, palette, resolver);
        }

        int paletteSize = palette.getSize();
        if (paletteSize <= 0) {
            return captureFallback(liveStates, resolver);
        }

        int[] paletteMats = borrowIntArray(paletteSize);
        int uniform = Integer.MIN_VALUE;
        boolean hasDynamic = false;
        try {
            for (int p = 0; p < paletteSize; p++) {
                T state = palette.valueFor(p);
                int mat = resolver.staticMaterial(state);
                paletteMats[p] = mat;
                if (mat < 0) {
                    hasDynamic = true;
                    uniform = -1;
                } else if (uniform == Integer.MIN_VALUE) {
                    uniform = mat;
                } else if (uniform != mat) {
                    uniform = -1;
                }
            }
        } catch (Throwable throwable) {
            returnIntArray(paletteMats);
            throw throwable;
        }

        if (!hasDynamic && uniform >= 0) {
            returnIntArray(paletteMats);
            return uniformSnapshot(uniform);
        }

        if (!hasDynamic && storage instanceof SimpleBitStorage && storageBits >= 1 && storageBits <= 16) {
            long[] raw = storage.getRaw();
            long[] copy = borrowLongArray(raw.length);
            System.arraycopy(raw, 0, copy, 0, raw.length);
            return bitPackedSnapshot(copy, storageBits, paletteMats);
        }

        short[] resolved = borrowShortArray();
        try {
            if (hasDynamic) {
                cn.star.lumen.test.LumenBenchmarkSupport.count("lumen.runtime.snapshot.dynamicBytes", SECTION_CELLS * 2L);
            }
            @SuppressWarnings("unchecked")
            T[] dynamicStates = hasDynamic ? (T[]) new Object[paletteSize] : null;
            if (storage instanceof SimpleBitStorage) {
                long[] raw = storage.getRaw();
                int valuesPerLong = 64 / storageBits;
                long mask = (1L << storageBits) - 1L;
                int idx = 0;
                for (int wordIdx = 0; wordIdx < raw.length && idx < SECTION_CELLS; wordIdx++) {
                    long word = raw[wordIdx];
                    int limit = Math.min(valuesPerLong, SECTION_CELLS - idx);
                    for (int slot = 0; slot < limit; slot++) {
                        int p = (int) (word & mask);
                        word >>>= storageBits;
                        int mat = paletteMats[p];
                        if (mat < 0) {
                            T state = dynamicStates[p];
                            if (state == null) {
                                state = palette.valueFor(p);
                                dynamicStates[p] = state;
                            }
                            mat = resolver.dynamicMaterial(state, idx);
                        }
                        resolved[idx++] = (short) mat;
                    }
                }
            } else {
                for (int idx = 0; idx < SECTION_CELLS; idx++) {
                    int p = storage.get(idx);
                    int mat = paletteMats[p];
                    if (mat < 0) {
                        T state = dynamicStates[p];
                        if (state == null) {
                            state = palette.valueFor(p);
                            dynamicStates[p] = state;
                        }
                        mat = resolver.dynamicMaterial(state, idx);
                    }
                    resolved[idx] = (short) mat;
                }
            }
            return resolvedSnapshot(resolved);
        } catch (Throwable throwable) {
            returnShortArray(resolved);
            throw throwable;
        } finally {
            returnIntArray(paletteMats);
        }
    }

    private static <T> RuntimeSectionSnapshot<T> captureGlobalPalette(BitStorage storage,
                                                                      Palette<T> palette,
                                                                      MaterialResolver<T> resolver) {
        Int2IntOpenHashMap idCache = new Int2IntOpenHashMap(64);
        idCache.defaultReturnValue(Integer.MIN_VALUE);
        short[] resolved = borrowShortArray();
        int uniform = Integer.MIN_VALUE;
        boolean hasDynamic = false;

        try {
            if (storage instanceof SimpleBitStorage) {
                int storageBits = storage.getBits();
                long[] raw = storage.getRaw();
                int valuesPerLong = 64 / storageBits;
                long mask = (1L << storageBits) - 1L;
                int idx = 0;
                for (int wordIdx = 0; wordIdx < raw.length && idx < SECTION_CELLS; wordIdx++) {
                    long word = raw[wordIdx];
                    int limit = Math.min(valuesPerLong, SECTION_CELLS - idx);
                    for (int slot = 0; slot < limit; slot++) {
                        int globalId = (int) (word & mask);
                        word >>>= storageBits;
                        int mat = resolveGlobalCell(globalId, idx, palette, idCache, resolver);
                        if (mat < 0) {
                            hasDynamic = true;
                            uniform = -1;
                            resolved[idx] = (short) (-mat - 1);
                        } else {
                            if (uniform == Integer.MIN_VALUE) {
                                uniform = mat;
                            } else if (uniform != mat) {
                                uniform = -1;
                            }
                            resolved[idx] = (short) mat;
                        }
                        idx++;
                    }
                }
            } else {
                for (int idx = 0; idx < SECTION_CELLS; idx++) {
                    int globalId = storage.get(idx);
                    int mat = resolveGlobalCell(globalId, idx, palette, idCache, resolver);
                    if (mat < 0) {
                        hasDynamic = true;
                        uniform = -1;
                        resolved[idx] = (short) (-mat - 1);
                    } else {
                        if (uniform == Integer.MIN_VALUE) {
                            uniform = mat;
                        } else if (uniform != mat) {
                            uniform = -1;
                        }
                        resolved[idx] = (short) mat;
                    }
                }
            }

            if (!hasDynamic && uniform >= 0) {
                returnShortArray(resolved);
                return uniformSnapshot(uniform);
            }
            if (hasDynamic) {
                cn.star.lumen.test.LumenBenchmarkSupport.count("lumen.runtime.snapshot.dynamicBytes", SECTION_CELLS * 2L);
            }
            return resolvedSnapshot(resolved);
        } catch (Throwable throwable) {
            returnShortArray(resolved);
            throw throwable;
        }
    }

    // 返回非负值为静态材质；负值 (-resolvedDyn - 1) 编码动态材质以保持单一返回通道。
    private static <T> int resolveGlobalCell(int globalId,
                                             int idx,
                                             Palette<T> palette,
                                             Int2IntOpenHashMap idCache,
                                             MaterialResolver<T> resolver) {
        int cached = idCache.get(globalId);
        if (cached == Integer.MIN_VALUE) {
            T state = palette.valueFor(globalId);
            cached = resolver.staticMaterial(state);
            idCache.put(globalId, cached);
        }
        if (cached < 0) {
            T state = palette.valueFor(globalId);
            int dyn = resolver.dynamicMaterial(state, idx) & 0xFFFF;
            return -dyn - 1;
        }
        return cached;
    }

    private static <T> RuntimeSectionSnapshot<T> captureFallback(PalettedContainer<T> liveStates,
                                                                 MaterialResolver<T> resolver) {
        UniformProbe<T> probe = new UniformProbe<>(resolver);
        boolean globalPalette = liveStates.maybeHas(probe);
        if (!globalPalette && probe.uniform >= 0) {
            return uniformSnapshot(probe.uniform);
        }

        PalettedContainer<T> states = liveStates.copy();
        IdentityHashMap<T, Integer> materials = probe.materials;
        if (materials == null) {
            materials = new IdentityHashMap<>(globalPalette ? 32 : 8);
            if (probe.firstState != null) {
                materials.put(probe.firstState, probe.firstMaterial);
            }
        }
        int uniform = probe.uniform;
        boolean hasDynamic = probe.hasDynamic;
        if (globalPalette) {
            for (int index = 0; index < SECTION_CELLS; index++) {
                T state = states.get(index & 15, index >> 8, (index >> 4) & 15);
                Integer resolved = materials.get(state);
                if (resolved == null) {
                    int mat = resolver.staticMaterial(state);
                    materials.put(state, mat);
                    if (mat < 0) {
                        hasDynamic = true;
                        uniform = -1;
                    } else if (uniform == Integer.MIN_VALUE) {
                        uniform = mat;
                    } else if (uniform != mat) {
                        uniform = -1;
                    }
                }
            }
            if (uniform >= 0) {
                return uniformSnapshot(uniform);
            }
        }

        short[] dynamic = null;
        if (hasDynamic) {
            dynamic = borrowShortArray();
            try {
                cn.star.lumen.test.LumenBenchmarkSupport.count("lumen.runtime.snapshot.dynamicBytes", SECTION_CELLS * 2L);
                for (int index = 0; index < SECTION_CELLS; index++) {
                    T state = states.get(index & 15, index >> 8, (index >> 4) & 15);
                    if (materials.get(state) == -1) {
                        dynamic[index] = (short) resolver.dynamicMaterial(state, index);
                    }
                }
            } catch (Throwable throwable) {
                returnShortArray(dynamic);
                throw throwable;
            }
        }
        return fallbackSnapshot(states, materials, dynamic);
    }

    private static final class UniformProbe<T> implements Predicate<T> {
        private final MaterialResolver<T> resolver;
        private T firstState;
        private int firstMaterial;
        private int uniform = Integer.MIN_VALUE;
        private boolean hasDynamic;
        private IdentityHashMap<T, Integer> materials;

        private UniformProbe(MaterialResolver<T> resolver) {
            this.resolver = resolver;
        }

        @Override
        public boolean test(T state) {
            if (firstState == null) {
                firstState = state;
                firstMaterial = resolver.staticMaterial(state);
                if (firstMaterial < 0) {
                    hasDynamic = true;
                    uniform = -1;
                } else {
                    uniform = firstMaterial;
                }
                return false;
            }
            if (state == firstState) {
                return false;
            }
            if (materials == null) {
                materials = new IdentityHashMap<>(8);
                materials.put(firstState, firstMaterial);
            }
            Integer existing = materials.get(state);
            if (existing == null) {
                int mat = resolver.staticMaterial(state);
                materials.put(state, mat);
                if (mat < 0) {
                    hasDynamic = true;
                    uniform = -1;
                } else if (uniform != mat) {
                    uniform = -1;
                }
            }
            return false;
        }
    }

    interface MaterialResolver<T> {
        int staticMaterial(T state);

        int dynamicMaterial(T state, int index);
    }

    static final class BlockStateMaterialResolver implements MaterialResolver<BlockState> {
        private final BlockGetter level;
        private final LightMaterialCache cache;
        private final BlockPos.MutableBlockPos pos;
        private int sectionX;
        private int sectionY;
        private int sectionZ;

        BlockStateMaterialResolver(BlockGetter level, LightMaterialCache cache, BlockPos.MutableBlockPos pos) {
            this.level = level;
            this.cache = cache;
            this.pos = pos;
        }

        BlockStateMaterialResolver at(int sectionX, int sectionY, int sectionZ) {
            this.sectionX = sectionX;
            this.sectionY = sectionY;
            this.sectionZ = sectionZ;
            return this;
        }

        @Override
        public int staticMaterial(BlockState state) {
            return cache.lookupStaticOrDynamicMarker(level, state, pos.set(sectionX, sectionY, sectionZ));
        }

        @Override
        public int dynamicMaterial(BlockState state, int index) {
            pos.set(sectionX + (index & 15), sectionY + (index >> 8), sectionZ + ((index >> 4) & 15));
            return cache.lookupLight(level, state, pos);
        }
    }

    int uniform() {
        return uniform;
    }

    int material(int x, int y, int z) {
        if (uniform >= 0) {
            return uniform;
        }
        int idx = (y << 8) | (z << 4) | x;
        if (rawCopy != null) {
            int valuesPerLong = 64 / bits;
            int wordIdx = idx / valuesPerLong;
            int shift = (idx - wordIdx * valuesPerLong) * bits;
            int p = (int) ((rawCopy[wordIdx] >>> shift) & ((1L << bits) - 1L));
            return paletteMaterials[p];
        }
        if (fallbackStates == null) {
            return resolvedMaterials[idx] & 0xFFFF;
        }
        int material = fallbackMaterials.get(fallbackStates.get(x, y, z));
        return material < 0 ? resolvedMaterials[idx] & 0xFFFF : material;
    }

    void populate(RegionLightData data, int sectionX, int sectionY, int sectionZ) {
        int minDy = Math.max(0, data.bounds.minBuildY() - sectionY);
        int maxDy = Math.min(16, data.bounds.maxBuildY() - sectionY);
        if (minDy >= maxDy) {
            return;
        }

        byte[] opacityOut = data.opacity;
        byte[] emissionOut = data.emission;
        byte[] flagsOut = data.materialFlags;
        int sectionLinear = data.sectionLinearIndex(sectionX, sectionY >> 4, sectionZ);

        if (uniform >= 0) {
            byte op = LightMaterial.opacity(uniform);
            byte em = LightMaterial.emission(uniform);
            byte fl = LightMaterial.flags(uniform);
            for (int dy = minDy; dy < maxDy; dy++) {
                int y = sectionY + dy;
                for (int dz = 0; dz < 16; dz++) {
                    int row = data.index(sectionX, y, sectionZ + dz);
                    Arrays.fill(opacityOut, row, row + 16, op);
                    Arrays.fill(emissionOut, row, row + 16, em);
                    if (flagsOut != null) {
                        Arrays.fill(flagsOut, row, row + 16, fl);
                    }
                }
            }
            if (em != 0) {
                data.markEmittingSectionLinear(sectionLinear);
            }
            return;
        }

        boolean hasEmission = false;
        if (rawCopy != null) {
            int[] paletteMats = this.paletteMaterials;
            long[] raw = this.rawCopy;
            if (bits == 4) {
                for (int dy = minDy; dy < maxDy; dy++) {
                    int y = sectionY + dy;
                    int wordRow = dy << 4;
                    for (int dz = 0; dz < 16; dz++) {
                        int row = data.index(sectionX, y, sectionZ + dz);
                        long word = raw[wordRow | dz];
                        for (int dx = 0; dx < 16; dx++) {
                            int mat = paletteMats[(int) (word & 0xFL)];
                            word >>>= 4;
                            int outIdx = row + dx;
                            opacityOut[outIdx] = (byte) (mat & 0xF);
                            byte em = (byte) ((mat >>> 4) & 0xF);
                            emissionOut[outIdx] = em;
                            if (em != 0) {
                                hasEmission = true;
                            }
                            if (flagsOut != null) {
                                flagsOut[outIdx] = (byte) (mat >>> 8);
                            }
                        }
                    }
                }
            } else {
                int bitsLocal = this.bits;
                int valuesPerLong = 64 / bitsLocal;
                long mask = (1L << bitsLocal) - 1L;
                int startCell = minDy << 8;
                int wordIdx = startCell / valuesPerLong;
                int slot = startCell - wordIdx * valuesPerLong;
                long word = raw[wordIdx] >>> (slot * bitsLocal);
                for (int dy = minDy; dy < maxDy; dy++) {
                    int y = sectionY + dy;
                    for (int dz = 0; dz < 16; dz++) {
                        int row = data.index(sectionX, y, sectionZ + dz);
                        for (int dx = 0; dx < 16; dx++) {
                            int mat = paletteMats[(int) (word & mask)];
                            word >>>= bitsLocal;
                            if (++slot == valuesPerLong) {
                                slot = 0;
                                if (++wordIdx < raw.length) {
                                    word = raw[wordIdx];
                                }
                            }
                            int outIdx = row + dx;
                            opacityOut[outIdx] = (byte) (mat & 0xF);
                            byte em = (byte) ((mat >>> 4) & 0xF);
                            emissionOut[outIdx] = em;
                            if (em != 0) {
                                hasEmission = true;
                            }
                            if (flagsOut != null) {
                                flagsOut[outIdx] = (byte) (mat >>> 8);
                            }
                        }
                    }
                }
            }
            if (hasEmission) {
                data.markEmittingSectionLinear(sectionLinear);
            }
            return;
        }

        if (fallbackStates == null) {
            short[] resolved = this.resolvedMaterials;
            for (int dy = minDy; dy < maxDy; dy++) {
                int y = sectionY + dy;
                int dyBase = dy << 8;
                for (int dz = 0; dz < 16; dz++) {
                    int row = data.index(sectionX, y, sectionZ + dz);
                    int dzBase = dyBase | (dz << 4);
                    for (int dx = 0; dx < 16; dx++) {
                        int mat = resolved[dzBase | dx] & 0xFFFF;
                        int outIdx = row + dx;
                        opacityOut[outIdx] = (byte) (mat & 0xF);
                        byte em = (byte) ((mat >>> 4) & 0xF);
                        emissionOut[outIdx] = em;
                        if (em != 0) {
                            hasEmission = true;
                        }
                        if (flagsOut != null) {
                            flagsOut[outIdx] = (byte) (mat >>> 8);
                        }
                    }
                }
            }
            if (hasEmission) {
                data.markEmittingSectionLinear(sectionLinear);
            }
            return;
        }

        T lastState = null;
        int lastStaticMaterial = 0;
        if (resolvedMaterials == null) {
            for (int dy = minDy; dy < maxDy; dy++) {
                int y = sectionY + dy;
                for (int dz = 0; dz < 16; dz++) {
                    int row = data.index(sectionX, y, sectionZ + dz);
                    for (int dx = 0; dx < 16; dx++) {
                        T state = fallbackStates.get(dx, dy, dz);
                        int material;
                        if (state == lastState) {
                            material = lastStaticMaterial;
                        } else {
                            material = fallbackMaterials.get(state);
                            lastState = state;
                            lastStaticMaterial = material;
                        }
                        int outIdx = row + dx;
                        opacityOut[outIdx] = LightMaterial.opacity(material);
                        byte em = LightMaterial.emission(material);
                        emissionOut[outIdx] = em;
                        if (em != 0) {
                            hasEmission = true;
                        }
                        if (flagsOut != null) {
                            flagsOut[outIdx] = LightMaterial.flags(material);
                        }
                    }
                }
            }
        } else {
            for (int dy = minDy; dy < maxDy; dy++) {
                int y = sectionY + dy;
                int dyBase = dy << 8;
                for (int dz = 0; dz < 16; dz++) {
                    int row = data.index(sectionX, y, sectionZ + dz);
                    int dzBase = dyBase | (dz << 4);
                    for (int dx = 0; dx < 16; dx++) {
                        T state = fallbackStates.get(dx, dy, dz);
                        int staticMat;
                        if (state == lastState) {
                            staticMat = lastStaticMaterial;
                        } else {
                            staticMat = fallbackMaterials.get(state);
                            lastState = state;
                            lastStaticMaterial = staticMat;
                        }
                        int material = staticMat < 0 ? resolvedMaterials[dzBase | dx] & 0xFFFF : staticMat;
                        int outIdx = row + dx;
                        opacityOut[outIdx] = LightMaterial.opacity(material);
                        byte em = LightMaterial.emission(material);
                        emissionOut[outIdx] = em;
                        if (em != 0) {
                            hasEmission = true;
                        }
                        if (flagsOut != null) {
                            flagsOut[outIdx] = LightMaterial.flags(material);
                        }
                    }
                }
            }
        }
        if (hasEmission) {
            data.markEmittingSectionLinear(sectionLinear);
        }
    }

    void release() {
        long[] longs = this.rawCopy;
        if (longs != null) {
            this.rawCopy = null;
            returnLongArray(longs);
        }
        int[] ints = this.paletteMaterials;
        if (ints != null) {
            this.paletteMaterials = null;
            returnIntArray(ints);
        }
        short[] shorts = this.resolvedMaterials;
        if (shorts != null) {
            this.resolvedMaterials = null;
            returnShortArray(shorts);
        }
    }

    private static int longPoolIndex(int length) {
        return switch (length) {
            case 64 -> 0;
            case 128 -> 1;
            case 196 -> 2;
            case 256 -> 3;
            case 342 -> 4;
            case 410 -> 5;
            case 456 -> 6;
            case 512 -> 7;
            case 586 -> 8;
            case 683 -> 9;
            case 820 -> 10;
            case 1024 -> 11;
            default -> -1;
        };
    }

    // Vyukov 无锁有界 MPMC 环形缓冲区，避免 ConcurrentLinkedQueue 的节点分配。
    private static final class BoundedArrayPool<T> {
        private final AtomicReferenceArray<T> buffer;
        private final AtomicLongArray sequences;
        private final AtomicLong enqueuePos = new AtomicLong();
        private final AtomicLong dequeuePos = new AtomicLong();
        private final int mask;

        private BoundedArrayPool(int capacity) {
            if (capacity <= 0 || (capacity & (capacity - 1)) != 0) {
                throw new IllegalArgumentException("capacity must be a positive power of two: " + capacity);
            }
            this.buffer = new AtomicReferenceArray<>(capacity);
            this.sequences = new AtomicLongArray(capacity);
            this.mask = capacity - 1;
            for (int i = 0; i < capacity; i++) {
                this.sequences.set(i, i);
            }
        }

        boolean offer(T item) {
            AtomicLongArray seqs = this.sequences;
            int m = this.mask;
            long pos = enqueuePos.get();
            for (;;) {
                int idx = (int) (pos & m);
                long seq = seqs.get(idx);
                long diff = seq - pos;
                if (diff == 0) {
                    if (enqueuePos.compareAndSet(pos, pos + 1L)) {
                        buffer.lazySet(idx, item);
                        seqs.set(idx, pos + 1L);
                        return true;
                    }
                    pos = enqueuePos.get();
                } else if (diff < 0) {
                    return false;
                } else {
                    pos = enqueuePos.get();
                }
            }
        }

        T poll() {
            AtomicLongArray seqs = this.sequences;
            int m = this.mask;
            long pos = dequeuePos.get();
            for (;;) {
                int idx = (int) (pos & m);
                long seq = seqs.get(idx);
                long diff = seq - (pos + 1L);
                if (diff == 0) {
                    if (dequeuePos.compareAndSet(pos, pos + 1L)) {
                        T item = buffer.get(idx);
                        buffer.lazySet(idx, null);
                        seqs.set(idx, pos + m + 1L);
                        return item;
                    }
                    pos = dequeuePos.get();
                } else if (diff < 0) {
                    return null;
                } else {
                    pos = dequeuePos.get();
                }
            }
        }
    }

    private static long[] borrowLongArray(int length) {
        int bucket = longPoolIndex(length);
        if (bucket >= 0) {
            long[] pooled = LONG_POOLS[bucket].poll();
            if (pooled != null) {
                return pooled;
            }
        }
        return new long[length];
    }

    private static void returnLongArray(long[] array) {
        int bucket = longPoolIndex(array.length);
        if (bucket >= 0) {
            LONG_POOLS[bucket].offer(array);
        }
    }

    private static int intPoolIndexForMinSize(int minLength) {
        if (minLength <= 16) return 0;
        if (minLength <= 32) return 1;
        if (minLength <= 64) return 2;
        if (minLength <= 128) return 3;
        if (minLength <= 256) return 4;
        return -1;
    }

    private static int intPoolIndexExact(int length) {
        return switch (length) {
            case 16 -> 0;
            case 32 -> 1;
            case 64 -> 2;
            case 128 -> 3;
            case 256 -> 4;
            default -> -1;
        };
    }

    private static int[] borrowIntArray(int minLength) {
        int bucket = intPoolIndexForMinSize(minLength);
        if (bucket >= 0) {
            int[] pooled = INT_POOLS[bucket].poll();
            if (pooled != null) {
                return pooled;
            }
            return new int[INT_POOL_LENGTHS[bucket]];
        }
        return new int[minLength];
    }

    private static void returnIntArray(int[] array) {
        int bucket = intPoolIndexExact(array.length);
        if (bucket >= 0) {
            INT_POOLS[bucket].offer(array);
        }
    }

    private static short[] borrowShortArray() {
        short[] pooled = SHORT_POOL.poll();
        if (pooled != null) {
            return pooled;
        }
        return new short[SECTION_CELLS];
    }

    private static void returnShortArray(short[] array) {
        if (array.length == SECTION_CELLS) {
            SHORT_POOL.offer(array);
        }
    }
}
