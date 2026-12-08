package net.minecraft.world.level.lighting;

import cn.star.lumen.config.LumenConfig;
import cn.star.lumen.light.runtime.PendingLightNotifications;
import cn.star.lumen.light.storage.DataLayerContentEquals;
import cn.star.lumen.light.storage.PublishedSectionMatcher;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LightPublishDeduplicationTest {
    private static final BlockGetter HEIGHT_LEVEL = new BlockGetter() {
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

    private static final LightChunkGetter NOOP_GETTER = new LightChunkGetter() {
        @Override
        public LightChunk getChunkForLighting(int x, int z) {
            return null;
        }

        @Override
        public BlockGetter getLevel() {
            return HEIGHT_LEVEL;
        }
    };

    @Test
    void singleLayerMatchesWithoutRequiringOppositeLayerActiveSection() {
        BlockLightSectionStorage blockStorage = new BlockLightSectionStorage(NOOP_GETTER);
        SkyLightSectionStorage skyStorage = new SkyLightSectionStorage(NOOP_GETTER);

        long undergroundSec = SectionPos.asLong(2, -2, 3);
        blockStorage.setLightEnabled(SectionPos.getZeroNode(undergroundSec), true);
        byte[] torchBytes = new byte[DataLayer.SIZE];
        torchBytes[0] = 0x0E;
        blockStorage.queueSectionData(undergroundSec, new DataLayer(torchBytes.clone()));
        blockStorage.updateSectionStatus(undergroundSec, false);
        blockStorage.markNewInconsistencies(null);
        blockStorage.swapSectionMap();

        assertEquals(0, skyStorage.sectionStates.get(undergroundSec) & 32);
        assertTrue(matchesBlock(blockStorage, undergroundSec, new DataLayer(torchBytes.clone())));
        byte[] brighterBytes = torchBytes.clone();
        brighterBytes[1] = 0x0F;
        assertFalse(matchesBlock(blockStorage, undergroundSec, new DataLayer(brighterBytes)));
        assertFalse(matchesBlock(blockStorage, undergroundSec, new DataLayer()));

        long highSkySec = SectionPos.asLong(-3, 12, 4);
        skyStorage.setLightEnabled(SectionPos.getZeroNode(highSkySec), true);
        DataLayer uniform15 = new DataLayer(15);
        skyStorage.queueSectionData(highSkySec, uniform15);
        skyStorage.updateSectionStatus(highSkySec, false);
        skyStorage.markNewInconsistencies(null);
        skyStorage.swapSectionMap();

        assertEquals(0, blockStorage.sectionStates.get(highSkySec) & 32);
        assertTrue(matchesSky(skyStorage, highSkySec, new DataLayer(15)));
        byte[] allFF = new byte[DataLayer.SIZE];
        Arrays.fill(allFF, (byte) 0xFF);
        assertTrue(matchesSky(skyStorage, highSkySec, new DataLayer(allFF)));
        assertFalse(matchesSky(skyStorage, highSkySec, new DataLayer(12)));
        assertTrue(uniform15.isDefinitelyHomogenous());
    }

    @Test
    void handlesEmptyAndZeroBoundaryTransitionsAndQueuedOrPendingRemovalGuards() {
        BlockLightSectionStorage blockStorage = new BlockLightSectionStorage(NOOP_GETTER);
        SkyLightSectionStorage skyStorage = new SkyLightSectionStorage(NOOP_GETTER);

        long missingSec = SectionPos.asLong(10, 1, 10);
        assertTrue(matchesBlock(blockStorage, missingSec, new DataLayer()));
        assertTrue(matchesBlock(blockStorage, missingSec, new DataLayer(new byte[DataLayer.SIZE])));
        byte[] litBytes = new byte[DataLayer.SIZE];
        litBytes[10] = 0x09;
        assertFalse(matchesBlock(blockStorage, missingSec, new DataLayer(litBytes)));

        blockStorage.setLightEnabled(SectionPos.getZeroNode(missingSec), true);
        blockStorage.queueSectionData(missingSec, new DataLayer(litBytes.clone()));
        blockStorage.updateSectionStatus(missingSec, false);
        blockStorage.markNewInconsistencies(null);
        blockStorage.swapSectionMap();
        assertFalse(matchesBlock(blockStorage, missingSec, new DataLayer()));
        assertFalse(matchesBlock(blockStorage, missingSec, new DataLayer(new byte[DataLayer.SIZE])));

        assertFalse(matchesSky(skyStorage, missingSec, new DataLayer(15)));
        skyStorage.setLightEnabled(SectionPos.getZeroNode(missingSec), true);
        DataLayer incoming15 = new DataLayer(15);
        assertTrue(matchesSky(skyStorage, missingSec, incoming15));
        assertFalse(matchesSky(skyStorage, missingSec, new DataLayer(0)));
        assertTrue(incoming15.isDefinitelyHomogenous());

        skyStorage.queueSectionData(missingSec, new DataLayer(7));
        assertFalse(matchesSky(skyStorage, missingSec, new DataLayer(7)));
        skyStorage.updateSectionStatus(missingSec, false);
        skyStorage.markNewInconsistencies(null);
        skyStorage.updateSectionStatus(missingSec, true);
        assertFalse(matchesSky(skyStorage, missingSec, new DataLayer(7)));

        DataLayer empty = new DataLayer();
        assertTrue(DataLayerContentEquals.isAllZero(empty));
        assertTrue(DataLayerContentEquals.isAllLevel(incoming15, 15));
        assertFalse(DataLayerContentEquals.isAllLevel(incoming15, 14));
        assertTrue(empty.isDefinitelyHomogenous());
        assertTrue(incoming15.isDefinitelyHomogenous());
    }

    @Test
    void deduplicationCutsRedundantLightNotificationsWhilePreservingSaveAndCrossChunkUpdates() {
        boolean prevDebug = LumenConfig.debug;
        LumenConfig.debug = true;
        LumenBenchmarkSupport.reset();
        try {
            BlockLightSectionStorage blockStorage = new BlockLightSectionStorage(NOOP_GETTER);
            SkyLightSectionStorage skyStorage = new SkyLightSectionStorage(NOOP_GETTER);
            ChunkPos worldgenChunk = new ChunkPos(5, 5);
            ChunkPos loadedNeighbor = new ChunkPos(6, 5);
            blockStorage.setLightEnabled(SectionPos.getZeroNode(worldgenChunk.x, worldgenChunk.z), true);
            skyStorage.setLightEnabled(SectionPos.getZeroNode(worldgenChunk.x, worldgenChunk.z), true);
            blockStorage.setLightEnabled(SectionPos.getZeroNode(loadedNeighbor.x, loadedNeighbor.z), true);
            skyStorage.setLightEnabled(SectionPos.getZeroNode(loadedNeighbor.x, loadedNeighbor.z), true);

            long neighborSky = SectionPos.asLong(loadedNeighbor.x, 10, loadedNeighbor.z);
            skyStorage.queueSectionData(neighborSky, new DataLayer(15));
            skyStorage.updateSectionStatus(neighborSky, false);
            skyStorage.markNewInconsistencies(null);
            skyStorage.swapSectionMap();

            AtomicInteger legacyNotifications = new AtomicInteger();
            AtomicInteger newNotifications = new AtomicInteger();
            AtomicBoolean worldgenUnsaved = new AtomicBoolean(false);
            AtomicInteger neighborBlockUpdates = new AtomicInteger();
            PendingLightNotifications legacyPending = new PendingLightNotifications();
            PendingLightNotifications newPending = new PendingLightNotifications();

            LightChunkGetter legacyGetter = countingGetter(legacyNotifications, null, loadedNeighbor);
            LightChunkGetter newGetter = countingGetter(newNotifications, neighborBlockUpdates, loadedNeighbor);

            for (int sy = -4; sy < 20; sy++) {
                SectionPos pos = SectionPos.of(worldgenChunk, sy);
                DataLayer blockData = sy == -2 ? nonZeroData((byte) 0x0D) : new DataLayer();
                DataLayer skyData = sy < 0 ? new DataLayer(0) : new DataLayer(15);

                legacyPending.queueAffected(LightLayer.BLOCK, pos);
                legacyPending.queueAffected(LightLayer.SKY, pos);

                if (matchesBlock(blockStorage, pos.asLong(), blockData)) {
                    LumenBenchmarkSupport.count("lumen.publish_direct.skippedUnchanged");
                } else {
                    worldgenUnsaved.set(true);
                }
                if (matchesSky(skyStorage, pos.asLong(), skyData)) {
                    LumenBenchmarkSupport.count("lumen.publish_direct.skippedUnchanged");
                } else {
                    worldgenUnsaved.set(true);
                }
            }

            SectionPos crossBoundary = SectionPos.of(loadedNeighbor, 2);
            DataLayer crossTorch = nonZeroData((byte) 0x0B);
            legacyPending.queueAffected(LightLayer.BLOCK, crossBoundary);
            assertFalse(matchesBlock(blockStorage, crossBoundary.asLong(), crossTorch));
            newPending.queueSection(LightLayer.BLOCK, crossBoundary);

            assertTrue(matchesSky(skyStorage, neighborSky, new DataLayer(15)));
            LumenBenchmarkSupport.count("lumen.publish_direct.skippedUnchanged");

            legacyPending.drain(legacyGetter);
            newPending.drain(newGetter);

            long skipped = LumenBenchmarkSupport.snapshot().counters()
                    .getOrDefault("lumen.publish_direct.skippedUnchanged", 0L);
            System.out.printf("LightPublishDeduplication comparison: skippedUnchanged=%d, legacyOnLightUpdate=%d, newOnLightUpdate=%d%n",
                    skipped, legacyNotifications.get(), newNotifications.get());

            assertTrue(worldgenUnsaved.get(), "Worldgen modified chunk must retain unsaved flag");
            assertEquals(1, neighborBlockUpdates.get(), "Cross-chunk real light change must trigger neighbor onLightUpdate");
            assertEquals(1, newNotifications.get());
            assertTrue(skipped >= 44, "Expected all unchanged block/sky sections to be skipped, got " + skipped);
            assertTrue(legacyNotifications.get() > newNotifications.get() * 50);
        } finally {
            LumenBenchmarkSupport.reset();
            LumenConfig.debug = prevDebug;
        }
    }

    private static boolean matchesBlock(BlockLightSectionStorage storage, long sectionPos, DataLayer incoming) {
        return PublishedSectionMatcher.matchesPublished(
                LightLayer.BLOCK,
                storage.sectionStates.get(sectionPos),
                storage.queuedSections.containsKey(sectionPos),
                false,
                storage.updatingSectionData.getLayer(sectionPos),
                incoming,
                false,
                false,
                null);
    }

    private static boolean matchesSky(SkyLightSectionStorage storage, long sectionPos, DataLayer incoming) {
        boolean queued = storage.queuedSections.containsKey(sectionPos);
        byte sectionState = storage.sectionStates.get(sectionPos);
        DataLayer current = storage.updatingSectionData.getLayer(sectionPos);
        boolean pendingRemoval = sectionState == 0 && current != null;
        boolean skyLightEnabled = storage.lightOnInSection(sectionPos);
        boolean skyAboveData = false;
        DataLayer skyInheritedUpper = null;
        if (current == null && skyLightEnabled && !queued && !pendingRemoval) {
            skyAboveData = storage.isAboveData(sectionPos);
            if (!skyAboveData) {
                int topY = storage.getTopSectionY(SectionPos.getZeroNode(sectionPos));
                int sx = SectionPos.x(sectionPos);
                int sz = SectionPos.z(sectionPos);
                for (int y = SectionPos.y(sectionPos) + 1; y < topY; y++) {
                    long upperPos = SectionPos.asLong(sx, y, sz);
                    DataLayer upper = storage.updatingSectionData.getLayer(upperPos);
                    boolean upperPendingRemoval = storage.sectionStates.get(upperPos) == 0 && upper != null;
                    if (storage.queuedSections.containsKey(upperPos) || upperPendingRemoval) {
                        skyInheritedUpper = null;
                        break;
                    }
                    if (upper != null) {
                        skyInheritedUpper = upper;
                        break;
                    }
                }
            }
        }
        return PublishedSectionMatcher.matchesPublished(
                LightLayer.SKY,
                sectionState,
                queued,
                pendingRemoval,
                current,
                incoming,
                skyAboveData,
                skyLightEnabled,
                skyInheritedUpper);
    }

    private static DataLayer nonZeroData(byte firstByte) {
        byte[] bytes = new byte[DataLayer.SIZE];
        bytes[0] = firstByte;
        return new DataLayer(bytes);
    }

    private static LightChunkGetter countingGetter(AtomicInteger totalCount,
                                                   AtomicInteger targetChunkBlockCount,
                                                   ChunkPos targetChunk) {
        return new LightChunkGetter() {
            @Override
            public LightChunk getChunkForLighting(int x, int z) {
                return null;
            }

            @Override
            public BlockGetter getLevel() {
                return HEIGHT_LEVEL;
            }

            @Override
            public void onLightUpdate(LightLayer layer, SectionPos sectionPos) {
                totalCount.incrementAndGet();
                if (targetChunkBlockCount != null
                        && layer == LightLayer.BLOCK
                        && sectionPos.x() == targetChunk.x
                        && sectionPos.z() == targetChunk.z) {
                    targetChunkBlockCount.incrementAndGet();
                }
            }
        };
    }
}
