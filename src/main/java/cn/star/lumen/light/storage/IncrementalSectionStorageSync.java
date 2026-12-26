package cn.star.lumen.light.storage;

import cn.star.lumen.config.LumenConfig;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;

import javax.annotation.Nullable;
import java.util.concurrent.locks.StampedLock;

/**
 * Maintains an incrementally synchronized visible section map guarded by a StampedLock.
 * Readers take a lock-free optimistic fast path and fall back to readLock on contention.
 */
public final class IncrementalSectionStorageSync {
    public static final DataLayer FALLBACK_TO_VANILLA = new DataLayer();
    private static final int DIRTY_SET_TRIM_THRESHOLD = 1024;
    private static final int DIRTY_SET_TRIM_SIZE = 256;

    public interface MapAccess {
        boolean supportsIncremental(DataLayerStorageMap<?> updating, DataLayerStorageMap<?> visible);

        boolean isSky(DataLayerStorageMap<?> map);

        void attachDirtyTracker(DataLayerStorageMap<?> updating, LongOpenHashSet dirtySections);

        void convertToOptimistic(DataLayerStorageMap<?> visible);

        Long2ObjectOpenHashMap<DataLayer> getLayerMap(DataLayerStorageMap<?> map);

        @Nullable
        Long2IntOpenHashMap getTopSections(DataLayerStorageMap<?> map);

        int getCurrentLowestY(DataLayerStorageMap<?> map);

        void setCurrentLowestY(DataLayerStorageMap<?> map, int lowestY);
    }

    private static final class BridgeMapAccess implements MapAccess {
        private static final BridgeMapAccess INSTANCE = new BridgeMapAccess();

        @Override
        public boolean supportsIncremental(DataLayerStorageMap<?> updating, DataLayerStorageMap<?> visible) {
            return (updating instanceof LumenBlockStorageMapBridge && visible instanceof LumenBlockStorageMapBridge)
                    || (updating instanceof LumenSkyStorageMapBridge && visible instanceof LumenSkyStorageMapBridge);
        }

        @Override
        public boolean isSky(DataLayerStorageMap<?> map) {
            return map instanceof LumenSkyStorageMapBridge;
        }

        @Override
        public void attachDirtyTracker(DataLayerStorageMap<?> updating, LongOpenHashSet dirtySections) {
            ((LumenDataLayerStorageMapBridge) updating).lumen$attachDirtyTracker(dirtySections);
        }

        @Override
        public void convertToOptimistic(DataLayerStorageMap<?> visible) {
            if (visible instanceof LumenSkyStorageMapBridge skyBridge) {
                skyBridge.lumen$convertSkyMapsToOptimistic();
            } else {
                ((LumenDataLayerStorageMapBridge) visible).lumen$convertMapToOptimistic();
            }
        }

        @Override
        public Long2ObjectOpenHashMap<DataLayer> getLayerMap(DataLayerStorageMap<?> map) {
            return ((LumenDataLayerStorageMapBridge) map).lumen$getMap();
        }

        @Override
        public @Nullable Long2IntOpenHashMap getTopSections(DataLayerStorageMap<?> map) {
            return map instanceof LumenSkyStorageMapBridge skyBridge ? skyBridge.lumen$getTopSections() : null;
        }

        @Override
        public int getCurrentLowestY(DataLayerStorageMap<?> map) {
            return map instanceof LumenSkyStorageMapBridge skyBridge ? skyBridge.lumen$getCurrentLowestY() : Integer.MAX_VALUE;
        }

        @Override
        public void setCurrentLowestY(DataLayerStorageMap<?> map, int lowestY) {
            if (map instanceof LumenSkyStorageMapBridge skyBridge) {
                skyBridge.lumen$setCurrentLowestY(lowestY);
            }
        }
    }

    private final MapAccess access;
    private final boolean supportsIncremental;
    private final boolean skyStorage;
    private final StampedLock lock = new StampedLock();
    private final LongOpenHashSet dirtySections = new LongOpenHashSet();
    private final LongOpenHashSet dirtySkyColumns = new LongOpenHashSet();

    @Nullable
    private volatile DataLayerStorageMap<?> activeVisibleMap;
    @Nullable
    private volatile OptimisticLong2ObjectOpenHashMap<DataLayer> visibleLayers;
    @Nullable
    private volatile OptimisticLong2IntOpenHashMap visibleTopSections;
    private volatile int visibleLowestY = Integer.MAX_VALUE;

    private IncrementalSectionStorageSync(MapAccess access, DataLayerStorageMap<?> updating, DataLayerStorageMap<?> visible) {
        this.access = access;
        this.supportsIncremental = access.supportsIncremental(updating, visible);
        this.skyStorage = this.supportsIncremental && access.isSky(updating);
        if (this.supportsIncremental) {
            // 仅追踪写侧 updatingSectionData 的变更，visibleSectionData 不挂载脏集。
            access.attachDirtyTracker(updating, this.dirtySections);
            if (LumenConfig.incrementalSectionSwap) {
                activateVisibleMap(visible, access.getCurrentLowestY(updating));
            }
        }
    }

    public static IncrementalSectionStorageSync create(DataLayerStorageMap<?> updating, DataLayerStorageMap<?> visible) {
        return new IncrementalSectionStorageSync(BridgeMapAccess.INSTANCE, updating, visible);
    }

    public static IncrementalSectionStorageSync forTesting(MapAccess access, DataLayerStorageMap<?> updating, DataLayerStorageMap<?> visible) {
        return new IncrementalSectionStorageSync(access, updating, visible);
    }

    public boolean isIncrementalActive(DataLayerStorageMap<?> currentVisible) {
        return this.supportsIncremental
                && LumenConfig.incrementalSectionSwap
                && currentVisible != null
                && currentVisible == this.activeVisibleMap;
    }

    public void markDirtySection(long sectionPos) {
        if (this.supportsIncremental) {
            this.dirtySections.add(sectionPos);
        }
    }

    public void markDirtySkyColumn(long columnNode) {
        if (this.skyStorage) {
            this.dirtySkyColumns.add(columnNode);
        }
    }

    @Nullable
    public DataLayer getVisibleLayer(DataLayerStorageMap<?> currentVisible, long sectionPos) {
        if (!isIncrementalActive(currentVisible)) {
            return FALLBACK_TO_VANILLA;
        }
        long stamp = this.lock.tryOptimisticRead();
        if (stamp != 0L) {
            OptimisticLong2ObjectOpenHashMap<DataLayer> layers = this.visibleLayers;
            if (layers != null && this.activeVisibleMap == currentVisible) {
                Object rawLayer = layers.getOptimistic(sectionPos, this.lock, stamp);
                if (rawLayer != OptimisticLong2ObjectOpenHashMap.RETRY && this.lock.validate(stamp)) {
                    return (DataLayer) rawLayer;
                }
            }
        }

        long readStamp = this.lock.readLock();
        try {
            OptimisticLong2ObjectOpenHashMap<DataLayer> layers = this.visibleLayers;
            if (layers == null || this.activeVisibleMap != currentVisible) {
                return FALLBACK_TO_VANILLA;
            }
            return layers.get(sectionPos);
        } finally {
            this.lock.unlockRead(readStamp);
        }
    }

    public int getVisibleSkyLightValue(DataLayerStorageMap<?> currentVisible, long blockPos) {
        if (!this.skyStorage || !isIncrementalActive(currentVisible)) {
            return -1;
        }
        long stamp = this.lock.tryOptimisticRead();
        if (stamp != 0L) {
            OptimisticLong2IntOpenHashMap topMap = this.visibleTopSections;
            OptimisticLong2ObjectOpenHashMap<DataLayer> layerMap = this.visibleLayers;
            int lowestY = this.visibleLowestY;
            if (topMap != null && layerMap != null && this.activeVisibleMap == currentVisible) {
                long sectionPos = SectionPos.blockToSection(blockPos);
                int sectionY = SectionPos.y(sectionPos);
                long rawTop = topMap.getOptimistic(SectionPos.getZeroNode(sectionPos), this.lock, stamp);
                if (rawTop != OptimisticLong2IntOpenHashMap.RETRY) {
                    int topY = (int) rawTop;
                    if (topY == lowestY || sectionY >= topY) {
                        if (this.lock.validate(stamp)) {
                            return 15;
                        }
                    } else {
                        int light = readSkyLightOptimistic(blockPos, sectionPos, sectionY, topY, layerMap, stamp);
                        if (light >= 0) {
                            return light;
                        }
                    }
                }
            }
        }

        long readStamp = this.lock.readLock();
        try {
            OptimisticLong2IntOpenHashMap topMap = this.visibleTopSections;
            OptimisticLong2ObjectOpenHashMap<DataLayer> layerMap = this.visibleLayers;
            if (topMap == null || layerMap == null || this.activeVisibleMap != currentVisible) {
                return -1;
            }
            int lowestY = this.visibleLowestY;
            long sectionPos = SectionPos.blockToSection(blockPos);
            int sectionY = SectionPos.y(sectionPos);
            int topY = topMap.get(SectionPos.getZeroNode(sectionPos));
            if (topY == lowestY || sectionY >= topY) {
                return 15;
            }
            DataLayer layer = layerMap.get(sectionPos);
            long samplePos = blockPos;
            if (layer == null) {
                samplePos = BlockPos.getFlatIndex(blockPos);
                while (layer == null) {
                    sectionY++;
                    if (sectionY >= topY) {
                        return 15;
                    }
                    sectionPos = SectionPos.offset(sectionPos, Direction.UP);
                    layer = layerMap.get(sectionPos);
                }
            }
            return layer.get(
                    SectionPos.sectionRelative(BlockPos.getX(samplePos)),
                    SectionPos.sectionRelative(BlockPos.getY(samplePos)),
                    SectionPos.sectionRelative(BlockPos.getZ(samplePos))
            );
        } finally {
            this.lock.unlockRead(readStamp);
        }
    }

    private int readSkyLightOptimistic(long blockPos, long sectionPos, int sectionY, int topY,
                                       OptimisticLong2ObjectOpenHashMap<DataLayer> layerMap, long stamp) {
        Object rawLayer = layerMap.getOptimistic(sectionPos, this.lock, stamp);
        if (rawLayer == OptimisticLong2ObjectOpenHashMap.RETRY) {
            return -1;
        }
        DataLayer layer = (DataLayer) rawLayer;
        long samplePos = blockPos;
        if (layer == null) {
            samplePos = BlockPos.getFlatIndex(blockPos);
            int steps = 0;
            while (layer == null) {
                sectionY++;
                if (sectionY >= topY) {
                    return this.lock.validate(stamp) ? 15 : -1;
                }
                sectionPos = SectionPos.offset(sectionPos, Direction.UP);
                rawLayer = layerMap.getOptimistic(sectionPos, this.lock, stamp);
                if (rawLayer == OptimisticLong2ObjectOpenHashMap.RETRY) {
                    return -1;
                }
                layer = (DataLayer) rawLayer;
                if ((++steps & 15) == 0 && !this.lock.validate(stamp)) {
                    return -1;
                }
            }
        }
        int light = layer.get(
                SectionPos.sectionRelative(BlockPos.getX(samplePos)),
                SectionPos.sectionRelative(BlockPos.getY(samplePos)),
                SectionPos.sectionRelative(BlockPos.getZ(samplePos))
        );
        return this.lock.validate(stamp) ? light : -1;
    }

    @SuppressWarnings("unchecked")
    public <M extends DataLayerStorageMap<M>> M swapSectionMap(M updating, M visible, LongSet changedSections) {
        if (!this.supportsIncremental || !LumenConfig.incrementalSectionSwap) {
            deactivate();
            if (!this.dirtySections.isEmpty()) {
                changedSections.addAll(this.dirtySections);
                clearSetBounded(this.dirtySections);
            }
            clearSetBounded(this.dirtySkyColumns);
            return visible;
        }

        if (visible == null || visible != this.activeVisibleMap) {
            M rebuilt = updating.copy();
            rebuilt.disableCache();
            long writeStamp = this.lock.writeLock();
            try {
                activateVisibleMap(rebuilt, this.access.getCurrentLowestY(updating));
                changedSections.clear();
                clearSetBounded(this.dirtySections);
                clearSetBounded(this.dirtySkyColumns);
                return rebuilt;
            } finally {
                this.lock.unlockWrite(writeStamp);
            }
        }

        int updatingLowestY = this.skyStorage ? this.access.getCurrentLowestY(updating) : Integer.MAX_VALUE;
        boolean lowestYChanged = this.skyStorage && updatingLowestY != this.visibleLowestY;
        if (changedSections.isEmpty()
                && this.dirtySections.isEmpty()
                && this.dirtySkyColumns.isEmpty()
                && !lowestYChanged) {
            return visible;
        }

        Long2ObjectOpenHashMap<DataLayer> updatingLayers = this.access.getLayerMap(updating);
        Long2IntOpenHashMap updatingTop = this.skyStorage ? this.access.getTopSections(updating) : null;

        long writeStamp = this.lock.writeLock();
        try {
            OptimisticLong2ObjectOpenHashMap<DataLayer> targetLayers = this.visibleLayers;
            if (targetLayers == null) {
                return visible;
            }
            if (this.skyStorage && lowestYChanged) {
                this.visibleLowestY = updatingLowestY;
                this.access.setCurrentLowestY(visible, updatingLowestY);
                if (this.visibleTopSections != null) {
                    this.visibleTopSections.defaultReturnValue(updatingLowestY);
                }
            }

            boolean removedLayers = false;
            LongIterator changedIt = changedSections.iterator();
            while (changedIt.hasNext()) {
                removedLayers |= syncSectionKey(changedIt.nextLong(), updatingLayers, targetLayers);
            }
            if (!this.dirtySections.isEmpty()) {
                LongIterator dirtyIt = this.dirtySections.iterator();
                while (dirtyIt.hasNext()) {
                    long key = dirtyIt.nextLong();
                    if (!changedSections.contains(key)) {
                        removedLayers |= syncSectionKey(key, updatingLayers, targetLayers);
                    }
                }
            }

            boolean removedColumns = false;
            if (this.skyStorage && updatingTop != null && this.visibleTopSections != null && !this.dirtySkyColumns.isEmpty()) {
                OptimisticLong2IntOpenHashMap targetTop = this.visibleTopSections;
                LongIterator colIt = this.dirtySkyColumns.iterator();
                while (colIt.hasNext()) {
                    long columnNode = colIt.nextLong();
                    if (updatingTop.containsKey(columnNode)) {
                        targetTop.put(columnNode, updatingTop.get(columnNode));
                    } else {
                        int prevSize = targetTop.size();
                        targetTop.remove(columnNode);
                        if (targetTop.size() < prevSize) {
                            removedColumns = true;
                        }
                    }
                }
            }

            if (removedLayers) {
                targetLayers.maybeTrim();
            }
            if (removedColumns && this.visibleTopSections != null) {
                this.visibleTopSections.maybeTrim();
            }

            changedSections.clear();
            clearSetBounded(this.dirtySections);
            clearSetBounded(this.dirtySkyColumns);
            return visible;
        } finally {
            this.lock.unlockWrite(writeStamp);
        }
    }

    private void activateVisibleMap(DataLayerStorageMap<?> visible, int lowestY) {
        this.access.convertToOptimistic(visible);
        this.visibleLayers = (OptimisticLong2ObjectOpenHashMap<DataLayer>) this.access.getLayerMap(visible);
        if (this.visibleLayers != null && !this.visibleLayers.isEmpty()) {
            ObjectIterator<Long2ObjectMap.Entry<DataLayer>> it = this.visibleLayers.long2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                Long2ObjectMap.Entry<DataLayer> entry = it.next();
                DataLayer layer = entry.getValue();
                if (layer != null && layer.isDefinitelyHomogenous() && !(layer instanceof SharedUniformDataLayer)) {
                    entry.setValue(UniformDataLayerBytes.sharedLayer(layer.get(0, 0, 0)));
                }
            }
        }
        if (this.skyStorage) {
            this.visibleTopSections = (OptimisticLong2IntOpenHashMap) this.access.getTopSections(visible);
            this.visibleLowestY = lowestY;
            this.access.setCurrentLowestY(visible, lowestY);
            if (this.visibleTopSections != null) {
                this.visibleTopSections.defaultReturnValue(lowestY);
            }
        } else {
            this.visibleTopSections = null;
            this.visibleLowestY = Integer.MAX_VALUE;
        }
        this.activeVisibleMap = visible;
    }

    private void deactivate() {
        if (this.activeVisibleMap == null) {
            return;
        }
        long writeStamp = this.lock.writeLock();
        try {
            this.activeVisibleMap = null;
            this.visibleLayers = null;
            this.visibleTopSections = null;
            this.visibleLowestY = Integer.MAX_VALUE;
        } finally {
            this.lock.unlockWrite(writeStamp);
        }
    }

    private static boolean syncSectionKey(long sectionPos, Long2ObjectOpenHashMap<DataLayer> updatingLayers,
                                          OptimisticLong2ObjectOpenHashMap<DataLayer> targetLayers) {
        DataLayer layer = updatingLayers.get(sectionPos);
        if (layer != null) {
            DataLayer visibleLayer = layer.isDefinitelyHomogenous()
                    ? UniformDataLayerBytes.sharedLayer(layer.get(0, 0, 0))
                    : layer;
            targetLayers.put(sectionPos, visibleLayer);
            return false;
        }
        return targetLayers.remove(sectionPos) != null;
    }

    private static void clearSetBounded(LongOpenHashSet set) {
        if (set.size() > DIRTY_SET_TRIM_THRESHOLD) {
            set.clear();
            set.trim(DIRTY_SET_TRIM_SIZE);
        } else {
            set.clear();
        }
    }
}
