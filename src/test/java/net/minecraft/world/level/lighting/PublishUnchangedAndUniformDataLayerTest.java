package net.minecraft.world.level.lighting;

import cn.star.lumen.light.storage.DataLayerContentEquals;
import cn.star.lumen.light.storage.IncrementalSectionStorageSync;
import cn.star.lumen.light.storage.SharedUniformDataLayer;
import cn.star.lumen.light.storage.UniformDataLayerBytes;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.BitSet;

import static org.junit.jupiter.api.Assertions.*;

class PublishUnchangedAndUniformDataLayerTest {
    private static final BlockGetter HEIGHT_ONLY_LEVEL = new BlockGetter() {
        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return Blocks.AIR.defaultBlockState();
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
            return -64;
        }
    };

    private static final LightChunkGetter TEST_CHUNK_GETTER = new LightChunkGetter() {
        @Override
        public LightChunk getChunkForLighting(int x, int z) {
            return null;
        }

        @Override
        public BlockGetter getLevel() {
            return HEIGHT_ONLY_LEVEL;
        }
    };

    @Test
    void dataLayerContentEqualsHandlesAllCombinationsWithoutExpandingHomogenousLayers() {
        DataLayer uniform15A = new DataLayer(15);
        DataLayer uniform15B = new DataLayer(15);
        DataLayer uniform0 = new DataLayer();

        byte[] allFF = new byte[2048];
        Arrays.fill(allFF, (byte) 0xFF);
        DataLayer materialized15 = new DataLayer(allFF);

        byte[] mostlyFF = allFF.clone();
        mostlyFF[2047] = (byte) 0xEF;
        DataLayer diffTail = new DataLayer(mostlyFF);

        assertTrue(DataLayerContentEquals.equalsContent(uniform15A, uniform15A));
        assertTrue(DataLayerContentEquals.equalsContent(uniform15A, uniform15B));
        assertTrue(DataLayerContentEquals.equalsContent(uniform15A, materialized15));
        assertTrue(DataLayerContentEquals.equalsContent(materialized15, uniform15A));
        assertFalse(DataLayerContentEquals.equalsContent(uniform15A, uniform0));
        assertFalse(DataLayerContentEquals.equalsContent(uniform15A, diffTail));
        assertFalse(DataLayerContentEquals.equalsContent(diffTail, uniform15A));
        assertFalse(DataLayerContentEquals.equalsContent(uniform15A, null));
        assertFalse(DataLayerContentEquals.equalsContent(null, uniform15A));
        assertTrue(DataLayerContentEquals.equalsContent(null, null));

        // 验证比较过程绝不展开同质 DataLayer。
        assertTrue(uniform15A.isDefinitelyHomogenous());
        assertTrue(uniform15B.isDefinitelyHomogenous());
        assertTrue(uniform0.isDefinitelyHomogenous());
    }

    @Test
    void uniform15DataLayerIntegratesCleanlyWithPacketSerializationAndVanillaStorage() {
        LevelLightEngine engine = new LevelLightEngine(TEST_CHUNK_GETTER, true, true);
        ChunkPos chunkPos = new ChunkPos(0, 0);
        SectionPos skySec = SectionPos.of(chunkPos, 5);
        SectionPos emptySec = SectionPos.of(chunkPos, 4);

        DataLayer sharedSky15 = new DataLayer(15);
        DataLayer emptySky = new DataLayer();

        engine.setLightEnabled(chunkPos, true);
        engine.queueSectionData(LightLayer.SKY, skySec, sharedSky15);
        engine.queueSectionData(LightLayer.SKY, emptySec, emptySky);
        engine.updateSectionStatus(skySec, false);
        engine.updateSectionStatus(emptySec, false);
        engine.runLightUpdates();

        ClientboundLightUpdatePacketData packet = new ClientboundLightUpdatePacketData(chunkPos, engine, null, null);
        int skySecIdx = skySec.y() - engine.getMinLightSection();
        int emptySecIdx = emptySec.y() - engine.getMinLightSection();

        assertTrue(packet.getSkyYMask().get(skySecIdx));
        assertFalse(packet.getEmptySkyYMask().get(skySecIdx));
        assertFalse(packet.getSkyYMask().get(emptySecIdx));
        assertTrue(packet.getEmptySkyYMask().get(emptySecIdx));

        // 邻居空缓冲 section（如 skySec 上方 Y=6）在原版 SkyLightSectionStorage 初始化时也会生成 DataLayer(15)。
        assertFalse(packet.getSkyUpdates().isEmpty());
        for (byte[] serialized : packet.getSkyUpdates()) {
            assertEquals(2048, serialized.length);
            for (byte b : serialized) {
                assertEquals((byte) 0xFF, b);
            }
        }

        // 发包仅 copy 后展开，原可见层里的 DataLayer(15) 仍应保持同质未展开。
        assertTrue(sharedSky15.isDefinitelyHomogenous());
        assertNotSame(IncrementalSectionStorageSync.FALLBACK_TO_VANILLA, sharedSky15);
    }

    @Test
    void storageStateChecksGuardSkipConditionsCorrectly() {
        SkyLightSectionStorage storage = new SkyLightSectionStorage(TEST_CHUNK_GETTER);
        long section = SectionPos.asLong(1, 3, -2);

        // 初始状态未标记有数据，不可跳过。
        assertEquals(0, storage.sectionStates.get(section) & 32);

        DataLayer initial = new DataLayer(15);
        storage.setLightEnabled(SectionPos.getZeroNode(section), true);
        storage.queueSectionData(section, initial);
        storage.updateSectionStatus(section, false);
        storage.markNewInconsistencies(null);
        storage.swapSectionMap();

        assertNotEquals(0, storage.sectionStates.get(section) & 32);
        assertFalse(storage.queuedSections.containsKey(section));
        assertTrue(DataLayerContentEquals.equalsContent(storage.updatingSectionData.getLayer(section), new DataLayer(15)));

        // 若有待处理 queuedSections，不能跳过（必须覆盖）。
        DataLayer queuedOverride = new DataLayer(10);
        storage.queueSectionData(section, queuedOverride);
        assertTrue(storage.queuedSections.containsKey(section));
        assertFalse(DataLayerContentEquals.equalsContent(queuedOverride, new DataLayer(15)));
    }

    @Test
    void uniform15DataLayerWorksWithIncrementalSectionStorageSyncAndCow() {
        SkyLightSectionStorage storage = new SkyLightSectionStorage(TEST_CHUNK_GETTER);
        IncrementalSectionStorageSync sync = IncrementalSectionStorageSync.create(
                storage.updatingSectionData, storage.visibleSectionData);
        // 测试环境中无 Mixin 注入时使用手动桥接等价验证 DataLayer(15) 在增量表中的语义。
        long sec = SectionPos.asLong(0, 5, 0);
        DataLayer uniform15 = new DataLayer(15);
        storage.setLightEnabled(SectionPos.getZeroNode(sec), true);
        storage.queueSectionData(sec, uniform15);
        storage.updateSectionStatus(sec, false);
        storage.markNewInconsistencies(null);
        storage.swapSectionMap();

        DataLayer visible = storage.visibleSectionData.getLayer(sec);
        assertNotNull(visible);
        assertTrue(visible.isDefinitelyHomogenous());
        assertEquals(15, visible.get(8, 8, 8));

        // 写路径 COW 复制 DataLayer(15) 仍为 0 数组分配的 DataLayer(15)，写入后只展开写侧副本。
        storage.setStoredLevel(BlockPos.asLong(8, 88, 8), 7);
        assertEquals(15, visible.get(8, 8, 8));
        assertTrue(visible.isDefinitelyHomogenous());
        assertEquals(7, storage.updatingSectionData.getLayer(sec).get(8, 8, 8));
        assertFalse(storage.updatingSectionData.getLayer(sec).isDefinitelyHomogenous());
        assertNotNull(sync);
    }

    @Test
    void sharedUniformDataLayerMatchesContentAndIsolatesWrites() {
        DataLayer shared0 = UniformDataLayerBytes.sharedLayer(0);
        DataLayer shared15 = UniformDataLayerBytes.sharedLayer(15);
        assertSame(SharedUniformDataLayer.of(0), shared0);
        assertSame(SharedUniformDataLayer.of(15), shared15);
        assertTrue(DataLayerContentEquals.equalsContent(shared0, new DataLayer()));
        assertTrue(DataLayerContentEquals.equalsContent(shared15, new DataLayer(15)));
        assertFalse(DataLayerContentEquals.equalsContent(shared0, shared15));

        DataLayer mutable = shared15.copy();
        mutable.set(0, 0, 0, 4);
        assertEquals(4, mutable.get(0, 0, 0));
        assertEquals(15, shared15.get(0, 0, 0));
        assertTrue(shared15.isDefinitelyHomogenous());
    }
}
