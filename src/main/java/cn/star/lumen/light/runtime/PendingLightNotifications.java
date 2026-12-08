package cn.star.lumen.light.runtime;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LightChunkGetter;

public final class PendingLightNotifications {
    private static final int INITIAL_CAPACITY = 256;
    private static final int TRIM_THRESHOLD = 4096;
    private static final int TRIM_SIZE = 512;

    private final LongOpenHashSet blockSet = new LongOpenHashSet(INITIAL_CAPACITY);
    private final LongArrayList blockOrder = new LongArrayList(INITIAL_CAPACITY);
    private final LongOpenHashSet skySet = new LongOpenHashSet(INITIAL_CAPACITY);
    private final LongArrayList skyOrder = new LongArrayList(INITIAL_CAPACITY);

    public void queueSection(LightLayer layer, SectionPos sectionPos) {
        queueSection(layer, sectionPos.x(), sectionPos.y(), sectionPos.z());
    }

    public void queueSection(LightLayer layer, int sx, int sy, int sz) {
        boolean sky = layer == LightLayer.SKY;
        LongOpenHashSet set = sky ? skySet : blockSet;
        LongArrayList order = sky ? skyOrder : blockOrder;
        long packed = SectionPos.asLong(sx, sy, sz);
        if (set.add(packed)) {
            order.add(packed);
        }
    }

    public void queueAffected(LightLayer layer, SectionPos sectionPos) {
        queueAffected(layer, sectionPos.x(), sectionPos.y(), sectionPos.z());
    }

    public void queueAffected(LightLayer layer, int sx, int sy, int sz) {
        boolean sky = layer == LightLayer.SKY;
        LongOpenHashSet set = sky ? skySet : blockSet;
        LongArrayList order = sky ? skyOrder : blockOrder;
        for (int offsetX = -1; offsetX <= 1; offsetX++) {
            for (int offsetY = -1; offsetY <= 1; offsetY++) {
                for (int offsetZ = -1; offsetZ <= 1; offsetZ++) {
                    long packed = SectionPos.asLong(sx + offsetX, sy + offsetY, sz + offsetZ);
                    if (set.add(packed)) {
                        order.add(packed);
                    }
                }
            }
        }
    }

    public void drain(LightChunkGetter chunkSource) {
        try {
            drainLayer(LightLayer.BLOCK, blockOrder, chunkSource);
            drainLayer(LightLayer.SKY, skyOrder, chunkSource);
        } finally {
            clear();
        }
    }

    private static void drainLayer(LightLayer layer, LongArrayList order, LightChunkGetter chunkSource) {
        long[] elements = order.elements();
        int size = order.size();
        for (int i = 0; i < size; i++) {
            chunkSource.onLightUpdate(layer, SectionPos.of(elements[i]));
        }
    }

    public void clear() {
        clearPair(blockSet, blockOrder);
        clearPair(skySet, skyOrder);
    }

    private static void clearPair(LongOpenHashSet set, LongArrayList order) {
        if (set.size() > TRIM_THRESHOLD) {
            set.clear();
            set.trim(TRIM_SIZE);
        } else {
            set.clear();
        }
        if (order.elements().length > TRIM_THRESHOLD) {
            order.clear();
            order.trim(TRIM_SIZE);
        } else {
            order.clear();
        }
    }

    public boolean isEmpty() {
        return blockOrder.isEmpty() && skyOrder.isEmpty();
    }

    public int size() {
        return blockOrder.size() + skyOrder.size();
    }
}
