package cn.star.lumen.light;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

public final class LightMaterialCache {
    private static final VarHandle INT_ARRAY = MethodHandles.arrayElementVarHandle(int[].class);
    private static final int UNCACHED = 0;
    private static final int DYNAMIC_OPACITY = 1 << 31;
    private static final int GENERATION_SHIFT = 16;
    private static final int GENERATION_MASK = 0x7FFF;
    private static final AtomicInteger NEXT_GENERATION = new AtomicInteger(1);

    private static final StateOps<BlockState> BLOCK_STATE_OPS = new StateOps<>() {
        @Override
        public int id(BlockState state) {
            return Block.getId(state);
        }

        @Override
        public int registrySize() {
            return Block.BLOCK_STATE_REGISTRY.size();
        }

        @Override
        public int emission(BlockState state) {
            return clampLight(state.getLightEmission());
        }

        @Override
        public int staticFlags(BlockState state) {
            return LightMaterialCache.staticFlags(state);
        }

        @Override
        public boolean useShapeForLightOcclusion(BlockState state) {
            return state.useShapeForLightOcclusion();
        }

        @Override
        public int lightBlock(BlockState state, BlockGetter level, BlockPos pos) {
            return state.getLightBlock(level, pos);
        }

        @Override
        public boolean propagatesSkylightDown(BlockState state, BlockGetter level, BlockPos pos) {
            return state.propagatesSkylightDown(level, pos);
        }
    };

    private volatile int generation = nextGeneration();
    private volatile int[] fallbackCache;

    public void invalidate() {
        this.generation = nextGeneration();
        int[] fallback = this.fallbackCache;
        if (fallback != null) {
            Arrays.fill(fallback, UNCACHED);
        }
    }

    public int lookupLight(BlockGetter level, BlockState state, BlockPos pos) {
        return lookupLightWithOps(level, state, pos, BLOCK_STATE_OPS);
    }

    public int lookupStaticOrDynamicMarker(BlockGetter level, BlockState state, BlockPos pos) {
        return lookupStaticOrDynamicMarkerWithOps(level, state, pos, BLOCK_STATE_OPS);
    }

    <S> int lookupLightWithOps(BlockGetter level, S state, BlockPos pos, StateOps<S> ops) {
        int gen = this.generation;
        if (state instanceof LumenBlockStateCache cachedState) {
            int cached = cachedState.lumen$getLightMaterial();
            if ((cached >>> GENERATION_SHIFT) == gen) {
                return cached & LightMaterial.MATERIAL_MASK;
            }
            if (((cached & ~DYNAMIC_OPACITY) >>> GENERATION_SHIFT) == gen) {
                return material(level, state, pos, cached & 0xF, (cached >>> 4) & 0xFF, ops);
            }

            int emission = ops.emission(state);
            int staticFlags = ops.staticFlags(state);
            if (ops.useShapeForLightOcclusion(state)) {
                cachedState.lumen$setLightMaterial(encodeDynamic(gen, emission, staticFlags));
                return material(level, state, pos, emission, staticFlags, ops);
            }
            int packed = material(level, state, pos, emission, staticFlags, ops);
            cachedState.lumen$setLightMaterial(encodeStatic(gen, packed));
            return packed;
        }
        return lookupFallback(level, state, pos, gen, ops);
    }

    <S> int lookupStaticOrDynamicMarkerWithOps(BlockGetter level, S state, BlockPos pos, StateOps<S> ops) {
        int gen = this.generation;
        if (state instanceof LumenBlockStateCache cachedState) {
            int cached = cachedState.lumen$getLightMaterial();
            if ((cached >>> GENERATION_SHIFT) == gen) {
                return cached & LightMaterial.MATERIAL_MASK;
            }
            if (((cached & ~DYNAMIC_OPACITY) >>> GENERATION_SHIFT) == gen) {
                return -1;
            }

            int emission = ops.emission(state);
            int staticFlags = ops.staticFlags(state);
            if (ops.useShapeForLightOcclusion(state)) {
                cachedState.lumen$setLightMaterial(encodeDynamic(gen, emission, staticFlags));
                return -1;
            }
            int packed = material(level, state, pos, emission, staticFlags, ops);
            cachedState.lumen$setLightMaterial(encodeStatic(gen, packed));
            return packed;
        }
        if (ops.useShapeForLightOcclusion(state)) {
            return -1;
        }
        return lookupFallback(level, state, pos, gen, ops);
    }

    private <S> int lookupFallback(BlockGetter level, S state, BlockPos pos, int gen, StateOps<S> ops) {
        int[] cache = getOrCreateFallbackCache(ops);
        int id = ops.id(state);
        int cached = (int) INT_ARRAY.getOpaque(cache, id);
        if ((cached >>> GENERATION_SHIFT) == gen) {
            return cached & LightMaterial.MATERIAL_MASK;
        }
        if (((cached & ~DYNAMIC_OPACITY) >>> GENERATION_SHIFT) == gen) {
            return material(level, state, pos, cached & 0xF, (cached >>> 4) & 0xFF, ops);
        }

        int emission = ops.emission(state);
        int staticFlags = ops.staticFlags(state);
        if (ops.useShapeForLightOcclusion(state)) {
            INT_ARRAY.setOpaque(cache, id, encodeDynamic(gen, emission, staticFlags));
            return material(level, state, pos, emission, staticFlags, ops);
        }

        int packed = material(level, state, pos, emission, staticFlags, ops);
        INT_ARRAY.setOpaque(cache, id, encodeStatic(gen, packed));
        return packed;
    }

    private int[] getOrCreateFallbackCache(StateOps<?> ops) {
        int[] cache = this.fallbackCache;
        if (cache == null) {
            cache = new int[ops.registrySize()];
            this.fallbackCache = cache;
        }
        return cache;
    }

    private static int nextGeneration() {
        return NEXT_GENERATION.updateAndGet(current -> current >= GENERATION_MASK ? 1 : current + 1);
    }

    private static <S> int material(BlockGetter level, S state, BlockPos pos, int emission, int staticFlags, StateOps<S> ops) {
        boolean foliage = (staticFlags & LightMaterial.FLAG_FOLIAGE) != 0;
        boolean glass = (staticFlags & LightMaterial.FLAG_GLASS) != 0;
        int opacity = glass ? 0 : clampLight(ops.lightBlock(state, level, pos));
        if (foliage && opacity == 0) {
            opacity = 1;
        }

        int flags = staticFlags;
        if (glass || ops.propagatesSkylightDown(state, level, pos)) {
            flags |= LightMaterial.FLAG_SKYLIGHT_DOWN;
        }
        return LightMaterial.pack(opacity, emission, flags);
    }

    private static int staticFlags(BlockState state) {
        int flags = 0;
        if (state.isAir()) {
            flags |= LightMaterial.FLAG_AIR;
        }
        if (state.canOcclude()) {
            flags |= LightMaterial.FLAG_OCCLUDES;
        }
        if (isTransparentGlass(state)) {
            flags |= LightMaterial.FLAG_GLASS | LightMaterial.FLAG_SKYLIGHT_DOWN;
        }
        if (state.is(BlockTags.LEAVES)) {
            flags |= LightMaterial.FLAG_FOLIAGE;
        }
        return flags;
    }

    private static boolean isTransparentGlass(BlockState state) {
        return state.is(BlockTags.IMPERMEABLE) && !state.is(Blocks.TINTED_GLASS);
    }

    private static int encodeStatic(int generation, int packed) {
        return (generation << GENERATION_SHIFT) | (packed & LightMaterial.MATERIAL_MASK);
    }

    private static int encodeDynamic(int generation, int emission, int flags) {
        return DYNAMIC_OPACITY
                | (generation << GENERATION_SHIFT)
                | ((flags & 0xFF) << 4)
                | (emission & 0xF);
    }

    private static int clampLight(int light) {
        if (light <= 0) {
            return 0;
        }
        return Math.min(light, LumenConstants.MAX_LIGHT);
    }

    interface StateOps<S> {
        int id(S state);

        int registrySize();

        int emission(S state);

        int staticFlags(S state);

        boolean useShapeForLightOcclusion(S state);

        int lightBlock(S state, BlockGetter level, BlockPos pos);

        boolean propagatesSkylightDown(S state, BlockGetter level, BlockPos pos);
    }
}
