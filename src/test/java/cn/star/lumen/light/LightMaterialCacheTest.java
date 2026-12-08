package cn.star.lumen.light;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LightMaterialCacheTest {
    private static final LightMaterialCache.StateOps<TestState> TEST_OPS = new LightMaterialCache.StateOps<>() {
        @Override
        public int id(TestState state) {
            return state.id;
        }

        @Override
        public int registrySize() {
            return 8;
        }

        @Override
        public int emission(TestState state) {
            return state.emission;
        }

        @Override
        public int staticFlags(TestState state) {
            return state.flags;
        }

        @Override
        public boolean useShapeForLightOcclusion(TestState state) {
            return state.dynamic;
        }

        @Override
        public int lightBlock(TestState state, BlockGetter level, BlockPos pos) {
            return state.opacityFn.opacity(level, pos);
        }

        @Override
        public boolean propagatesSkylightDown(TestState state, BlockGetter level, BlockPos pos) {
            return state.skyDownFn.skyDown(level, pos);
        }
    };

    @Test
    void cachesStaticMaterialsHandlesDynamicStatesAndResetsOnInvalidate() {
        LightMaterialCache cache = new LightMaterialCache();
        BlockPos posA = new BlockPos(0, 64, 0);
        BlockPos posB = new BlockPos(5, 70, -3);
        BlockGetter levelA = testLevel(-64);
        BlockGetter levelB = testLevel(15);

        AtomicInteger staticOpacityCalls = new AtomicInteger();
        CachedTestState staticTorch = new CachedTestState(0, 14, LightMaterial.FLAG_OCCLUDES, false,
                (level, pos) -> {
                    staticOpacityCalls.incrementAndGet();
                    return 2;
                },
                (level, pos) -> false);
        CachedTestState foliageZero = new CachedTestState(1, 0, LightMaterial.FLAG_FOLIAGE, false,
                (level, pos) -> 0,
                (level, pos) -> false);
        CachedTestState glass = new CachedTestState(2, 0, LightMaterial.FLAG_GLASS | LightMaterial.FLAG_SKYLIGHT_DOWN, false,
                (level, pos) -> 15,
                (level, pos) -> false);
        CachedTestState dynamicBlock = new CachedTestState(3, 5, LightMaterial.FLAG_OCCLUDES, true,
                (level, pos) -> level.getMinBuildHeight() > 0 || pos.getY() >= 70 ? 12 : 1,
                (level, pos) -> pos.getY() < 70);

        // 静态方块仅计算一次并写入单字段缓存，后续查询命中不再调用 lightBlock。
        int expectedTorch = LightMaterial.pack(2, 14, LightMaterial.FLAG_OCCLUDES);
        assertEquals(expectedTorch, cache.lookupLightWithOps(levelA, staticTorch, posA, TEST_OPS));
        assertEquals(expectedTorch, cache.lookupLightWithOps(levelB, staticTorch, posB, TEST_OPS));
        assertEquals(expectedTorch, cache.lookupStaticOrDynamicMarkerWithOps(levelA, staticTorch, posA, TEST_OPS));
        assertEquals(1, staticOpacityCalls.get());

        // 树叶 opacity==0 自动修正为 1；玻璃强制 opacity==0 且透天光。
        assertEquals(LightMaterial.pack(1, 0, LightMaterial.FLAG_FOLIAGE),
                cache.lookupLightWithOps(levelA, foliageZero, posA, TEST_OPS));
        assertEquals(LightMaterial.pack(0, 0, LightMaterial.FLAG_GLASS | LightMaterial.FLAG_SKYLIGHT_DOWN),
                cache.lookupLightWithOps(levelA, glass, posA, TEST_OPS));

        // 动态方块标记为 -1，且每次按 BlockGetter / BlockPos 实时重算不串台。
        assertEquals(-1, cache.lookupStaticOrDynamicMarkerWithOps(levelA, dynamicBlock, posA, TEST_OPS));
        int matA = cache.lookupLightWithOps(levelA, dynamicBlock, posA, TEST_OPS);
        int matB = cache.lookupLightWithOps(levelB, dynamicBlock, posB, TEST_OPS);
        int matALevelB = cache.lookupLightWithOps(levelB, dynamicBlock, posA, TEST_OPS);
        assertEquals(LightMaterial.pack(1, 5, LightMaterial.FLAG_OCCLUDES | LightMaterial.FLAG_SKYLIGHT_DOWN), matA);
        assertEquals(LightMaterial.pack(12, 5, LightMaterial.FLAG_OCCLUDES), matB);
        assertEquals(LightMaterial.pack(12, 5, LightMaterial.FLAG_OCCLUDES | LightMaterial.FLAG_SKYLIGHT_DOWN), matALevelB);
        assertEquals(-1, cache.lookupStaticOrDynamicMarkerWithOps(levelB, dynamicBlock, posB, TEST_OPS));

        // invalidate 递增世代号后，静态缓存必须失效并重算一次。
        cache.invalidate();
        assertEquals(expectedTorch, cache.lookupLightWithOps(levelA, staticTorch, posA, TEST_OPS));
        assertEquals(2, staticOpacityCalls.get());
        assertEquals(matA, cache.lookupLightWithOps(levelA, dynamicBlock, posA, TEST_OPS));
        assertEquals(matB, cache.lookupLightWithOps(levelB, dynamicBlock, posB, TEST_OPS));

        // 降级路径（未实现 LumenBlockStateCache 的状态走 fallbackCache）。
        AtomicInteger fallbackCalls = new AtomicInteger();
        TestState plainStatic = new TestState(4, 9, 0, false,
                (level, pos) -> {
                    fallbackCalls.incrementAndGet();
                    return 3;
                },
                (level, pos) -> true);
        int expectedPlain = LightMaterial.pack(3, 9, LightMaterial.FLAG_SKYLIGHT_DOWN);
        assertEquals(expectedPlain, cache.lookupLightWithOps(levelA, plainStatic, posA, TEST_OPS));
        assertEquals(expectedPlain, cache.lookupLightWithOps(levelB, plainStatic, posB, TEST_OPS));
        assertEquals(1, fallbackCalls.get());
        cache.invalidate();
        assertEquals(expectedPlain, cache.lookupLightWithOps(levelA, plainStatic, posA, TEST_OPS));
        assertEquals(2, fallbackCalls.get());
    }

    private static BlockGetter testLevel(int minBuildHeight) {
        return new BlockGetter() {
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return null;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return Fluids.EMPTY.defaultFluidState();
            }

            @Override
            public int getHeight() {
                return 384;
            }

            @Override
            public int getMinBuildHeight() {
                return minBuildHeight;
            }
        };
    }

    @FunctionalInterface
    private interface OpacityFn {
        int opacity(BlockGetter level, BlockPos pos);
    }

    @FunctionalInterface
    private interface SkyDownFn {
        boolean skyDown(BlockGetter level, BlockPos pos);
    }

    private static class TestState {
        final int id;
        final int emission;
        final int flags;
        final boolean dynamic;
        final OpacityFn opacityFn;
        final SkyDownFn skyDownFn;

        TestState(int id, int emission, int flags, boolean dynamic, OpacityFn opacityFn, SkyDownFn skyDownFn) {
            this.id = id;
            this.emission = emission;
            this.flags = flags;
            this.dynamic = dynamic;
            this.opacityFn = opacityFn;
            this.skyDownFn = skyDownFn;
        }
    }

    private static final class CachedTestState extends TestState implements LumenBlockStateCache {
        private int encoded;

        CachedTestState(int id, int emission, int flags, boolean dynamic, OpacityFn opacityFn, SkyDownFn skyDownFn) {
            super(id, emission, flags, dynamic, opacityFn, skyDownFn);
        }

        @Override
        public int lumen$getLightMaterial() {
            return encoded;
        }

        @Override
        public void lumen$setLightMaterial(int encoded) {
            this.encoded = encoded;
        }
    }
}
