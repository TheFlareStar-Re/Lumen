package cn.star.lumen.light.engine;

import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.runtime.RuntimeLightChangeBuffer;
import cn.star.lumen.light.util.IntBucketQueue;
import cn.star.lumen.light.util.IntRingQueue;

import java.util.Arrays;
import java.util.BitSet;

public final class LumenBlockLightEngine {
    private static final int REMOVAL_LEVEL_BITS = 4;
    private static final int REMOVAL_LEVEL_MASK = (1 << REMOVAL_LEVEL_BITS) - 1;

    public void compute(RegionLightData data) {
        LumenEngineScratch scratch = LumenEngineScratch.get();
        IntBucketQueue queue = scratch.lightQueue;
        queue.clear();
        data.clearDefinitelyZeroBlockSections();

        RegionBounds bounds = data.bounds;
        byte[] emissionArray = data.emission;
        byte[] blockLight = data.blockLight;
        byte[] opacityArray = data.opacity;
        int area = bounds.area();
        int width = bounds.widthBlocks();
        int depth = bounds.depthBlocks();
        int height = bounds.heightBlocks();
        int sectionWidth = data.sectionWidth;
        int sectionsPerPlane = data.sectionsPerPlane;
        BitSet litSections = scratch.litSections;
        litSections.clear();

        if (data.isEmissionTrackingActive()) {
            Arrays.fill(blockLight, (byte) 0);
            if (!data.hasAnyEmission()) {
                data.markAllCoreBlockSectionsDefinitelyZero();
                data.markCoreBlockSectionsDirty();
                return;
            }
            BitSet emitting = data.emittingSections;
            for (int linear = emitting.nextSetBit(0); linear >= 0; linear = emitting.nextSetBit(linear + 1)) {
                int sectionY = linear / sectionsPerPlane;
                int rem = linear - sectionY * sectionsPerPlane;
                int localChunkZ = rem / sectionWidth;
                int localChunkX = rem - localChunkZ * sectionWidth;
                int minLocalY = sectionY << 4;
                int maxLocalY = Math.min(height, minLocalY + 16);
                int baseX = localChunkX << 4;
                int baseZ = localChunkZ << 4;
                for (int ly = minLocalY; ly < maxLocalY; ly++) {
                    int yBase = ly * area;
                    for (int dz = 0; dz < 16; dz++) {
                        int row = yBase + (baseZ + dz) * width + baseX;
                        for (int dx = 0; dx < 16; dx++) {
                            int index = row + dx;
                            int emission = emissionArray[index] & 0xF;
                            if (emission > 0) {
                                blockLight[index] = (byte) emission;
                                litSections.set(linear);
                                if (emission > 1) {
                                    queue.enqueueUnchecked(emission, index);
                                }
                            }
                        }
                    }
                }
            }
        } else {
            for (int ly = 0; ly < height; ly++) {
                int yBase = ly * area;
                int syBase = (ly >> 4) * sectionsPerPlane;
                for (int lz = 0; lz < depth; lz++) {
                    int row = yBase + lz * width;
                    int szBase = syBase + (lz >> 4) * sectionWidth;
                    for (int lx = 0; lx < width; lx++) {
                        int index = row + lx;
                        int emission = emissionArray[index] & 0xF;
                        blockLight[index] = (byte) emission;
                        if (emission > 0) {
                            litSections.set(szBase + (lx >> 4));
                            if (emission > 1) {
                                queue.enqueueUnchecked(emission, index);
                            }
                        }
                    }
                }
            }
        }

        int offsetPosX = data.offsetPosX;
        int offsetNegX = data.offsetNegX;
        int offsetPosZ = data.offsetPosZ;
        int offsetNegZ = data.offsetNegZ;
        int offsetPosY = data.offsetPosY;
        int offsetNegY = data.offsetNegY;
        int index;
        while ((index = queue.poll()) >= 0) {
            int current = blockLight[index] & 0xF;
            if (current <= 1) {
                continue;
            }

            int y = index / area;
            int rem = index - y * area;
            int z = rem / width;
            int x = rem - z * width;

            if (x + 1 < width) spreadComputeTo(blockLight, opacityArray, queue, litSections, sectionWidth, sectionsPerPlane, current, x + 1, y, z, index + offsetPosX);
            if (x > 0) spreadComputeTo(blockLight, opacityArray, queue, litSections, sectionWidth, sectionsPerPlane, current, x - 1, y, z, index + offsetNegX);
            if (z + 1 < depth) spreadComputeTo(blockLight, opacityArray, queue, litSections, sectionWidth, sectionsPerPlane, current, x, y, z + 1, index + offsetPosZ);
            if (z > 0) spreadComputeTo(blockLight, opacityArray, queue, litSections, sectionWidth, sectionsPerPlane, current, x, y, z - 1, index + offsetNegZ);
            if (y + 1 < height) spreadComputeTo(blockLight, opacityArray, queue, litSections, sectionWidth, sectionsPerPlane, current, x, y + 1, z, index + offsetPosY);
            if (y > 0) spreadComputeTo(blockLight, opacityArray, queue, litSections, sectionWidth, sectionsPerPlane, current, x, y - 1, z, index + offsetNegY);
        }

        int regionChunks = bounds.regionChunks();
        for (int sy = 0; sy < bounds.sectionCount(); sy++) {
            int sectionBase = sy * sectionsPerPlane;
            for (int cz = data.coreLocalChunkStart; cz < data.coreLocalChunkEnd; cz++) {
                int rowStart = sectionBase + cz * sectionWidth + data.coreLocalChunkStart;
                for (int cx = 0; cx < regionChunks; cx++) {
                    int linear = rowStart + cx;
                    if (!litSections.get(linear)) {
                        data.markDefinitelyZeroBlockSection(linear);
                    }
                }
            }
        }
        data.markCoreBlockSectionsDirty();
    }

    public void applyRuntimeChanges(RegionLightData data, RuntimeLightChangeBuffer changes) {
        LumenEngineScratch queues = LumenEngineScratch.get();
        IntBucketQueue queue = queues.lightQueue;
        IntRingQueue removals = queues.removals;
        queue.clear();
        removals.clear();
        data.clearDefinitelyZeroBlockSections();

        for (int i = 0; i < changes.size(); i++) {
            long change = changes.get(i);
            int index = RuntimeLightChangeBuffer.localIndex(change);
            int oldLight = data.blockLight[index] & 0xF;
            int oldOpacity = RuntimeLightChangeBuffer.oldOpacity(change);
            int newOpacity = RuntimeLightChangeBuffer.newOpacity(change);
            int oldEmission = RuntimeLightChangeBuffer.oldEmission(change);
            int newEmission = RuntimeLightChangeBuffer.newEmission(change);

            data.blockLight[index] = (byte) newEmission;
            if (oldLight != newEmission) {
                data.markDirtyBlockIndex(index);
            }

            if (oldLight > 0 && (newEmission < oldEmission || newOpacity > oldOpacity)) {
                enqueueRemoval(removals, index, oldLight);
            }

            if (newEmission > 1) {
                queue.enqueueUnchecked(newEmission, index);
            }

            enqueueNeighborAdds(data, queue, index);
        }

        processRemovals(data, queue, removals);
        processAdds(data, queue);
    }

    public void applyRuntimeChangesFast(RegionLightData data, RuntimeLightChangeBuffer changes) {
        if (!changes.blockFastEligible()) {
            applyRuntimeChanges(data, changes);
            return;
        }

        applyRuntimeChangesFastEligible(data, changes);
    }

    public void applyRuntimeChangesFastEligible(RegionLightData data, RuntimeLightChangeBuffer changes) {
        IntBucketQueue queue = LumenEngineScratch.get().lightQueue;
        queue.clear();
        data.clearDefinitelyZeroBlockSections();
        for (int i = 0; i < changes.size(); i++) {
            long change = changes.get(i);
            int index = RuntimeLightChangeBuffer.localIndex(change);
            int emission = RuntimeLightChangeBuffer.newEmission(change);
            int oldLight = data.blockLight[index] & 0xF;
            if (emission <= oldLight) {
                continue;
            }
            data.blockLight[index] = (byte) emission;
            data.markDirtyBlockIndex(index);
            if (emission > 1) {
                queue.enqueueUnchecked(emission, index);
            }
        }

        processAdds(data, queue);
    }

    private void clearImmediateNeighbors(RegionLightData data, int index) {
        int x = data.localX(index);
        int y = data.localY(index);
        int z = data.localZ(index);
        setNeighborLight(data, 0, x + 1, y, z, index + data.offsetPosX);
        setNeighborLight(data, 0, x - 1, y, z, index + data.offsetNegX);
        setNeighborLight(data, 0, x, y, z + 1, index + data.offsetPosZ);
        setNeighborLight(data, 0, x, y, z - 1, index + data.offsetNegZ);
        setNeighborLight(data, 0, x, y + 1, z, index + data.offsetPosY);
        setNeighborLight(data, 0, x, y - 1, z, index + data.offsetNegY);
    }

    private void lightImmediateNeighbors(RegionLightData data, int index, int light) {
        int x = data.localX(index);
        int y = data.localY(index);
        int z = data.localZ(index);
        trySetNeighborLight(data, light, x + 1, y, z, index + data.offsetPosX);
        trySetNeighborLight(data, light, x - 1, y, z, index + data.offsetNegX);
        trySetNeighborLight(data, light, x, y, z + 1, index + data.offsetPosZ);
        trySetNeighborLight(data, light, x, y, z - 1, index + data.offsetNegZ);
        trySetNeighborLight(data, light, x, y + 1, z, index + data.offsetPosY);
        trySetNeighborLight(data, light, x, y - 1, z, index + data.offsetNegY);
    }

    private void trySetNeighborLight(RegionLightData data, int light, int nextX, int nextY, int nextZ, int nextIndex) {
        if (nextX < 0 || nextX >= data.bounds.widthBlocks() || nextZ < 0 || nextZ >= data.bounds.depthBlocks()
                || nextY < 0 || nextY >= data.bounds.heightBlocks()) {
            return;
        }
        int candidate = light - propagationCost(data.opacity[nextIndex] & 0xF);
        if (candidate > (data.blockLight[nextIndex] & 0xF)) {
            setNeighborLight(data, candidate, nextX, nextY, nextZ, nextIndex);
        }
    }

    private void setNeighborLight(RegionLightData data, int light, int nextX, int nextY, int nextZ, int nextIndex) {
        if (nextX < 0 || nextX >= data.bounds.widthBlocks() || nextZ < 0 || nextZ >= data.bounds.depthBlocks()
                || nextY < 0 || nextY >= data.bounds.heightBlocks()) {
            return;
        }
        if ((data.blockLight[nextIndex] & 0xF) != light) {
            data.blockLight[nextIndex] = (byte) light;
            data.markDirtyBlockLocal(nextX, nextY, nextZ);
        }
    }

    private void enqueueRemoval(IntRingQueue removals, int index, int lightLevel) {
        if (lightLevel <= 0) {
            return;
        }
        assert index >= 0 && index < (1 << (Integer.SIZE - REMOVAL_LEVEL_BITS));
        assert lightLevel <= REMOVAL_LEVEL_MASK;
        removals.enqueue((index << REMOVAL_LEVEL_BITS) | lightLevel);
    }

    private void processRemovals(RegionLightData data, IntBucketQueue queue, IntRingQueue removals) {
        int packed;
        while ((packed = removals.poll()) != Integer.MIN_VALUE) {
            int index = packed >>> REMOVAL_LEVEL_BITS;
            int removedLevel = packed & REMOVAL_LEVEL_MASK;
            int x = data.localX(index);
            int y = data.localY(index);
            int z = data.localZ(index);

            tryRemoveNeighbor(data, queue, removals, removedLevel, x + 1, y, z, index + data.offsetPosX);
            tryRemoveNeighbor(data, queue, removals, removedLevel, x - 1, y, z, index + data.offsetNegX);
            tryRemoveNeighbor(data, queue, removals, removedLevel, x, y, z + 1, index + data.offsetPosZ);
            tryRemoveNeighbor(data, queue, removals, removedLevel, x, y, z - 1, index + data.offsetNegZ);
            tryRemoveNeighbor(data, queue, removals, removedLevel, x, y + 1, z, index + data.offsetPosY);
            tryRemoveNeighbor(data, queue, removals, removedLevel, x, y - 1, z, index + data.offsetNegY);

            int emission = data.emission[index] & 0xF;
            if (emission > 0) {
                data.blockLight[index] = (byte) emission;
                if (emission > 1) {
                    queue.enqueueUnchecked(emission, index);
                }
            }
        }
    }

    private void tryRemoveNeighbor(RegionLightData data, IntBucketQueue queue, IntRingQueue removals,
                                   int removedLevel, int nextX, int nextY, int nextZ, int nextIndex) {
        RegionBounds bounds = data.bounds;
        if (nextX < 0 || nextX >= bounds.widthBlocks() || nextZ < 0 || nextZ >= bounds.depthBlocks() || nextY < 0 || nextY >= bounds.heightBlocks()) {
            return;
        }

        int neighborLight = data.blockLight[nextIndex] & 0xF;
        if (neighborLight == 0) {
            return;
        }

        if (neighborLight < removedLevel) {
            data.blockLight[nextIndex] = 0;
            data.markDirtyBlockIndex(nextIndex);
            enqueueRemoval(removals, nextIndex, neighborLight);
        } else {
            if (neighborLight > 1) {
                queue.enqueueUnchecked(neighborLight, nextIndex);
            }
        }
    }

    private void processAdds(RegionLightData data, IntBucketQueue queue) {
        RegionBounds bounds = data.bounds;
        int area = bounds.area();
        int width = bounds.widthBlocks();
        int depth = bounds.depthBlocks();
        int height = bounds.heightBlocks();
        int index;
        while ((index = queue.poll()) >= 0) {
            int current = data.blockLight[index] & 0xF;
            if (current <= 1) {
                continue;
            }

            int y = index / area;
            int rem = index - y * area;
            int z = rem / width;
            int x = rem - z * width;

            if (x + 1 < width) spreadTo(data, queue, current, x + 1, y, z, index + data.offsetPosX);
            if (x > 0) spreadTo(data, queue, current, x - 1, y, z, index + data.offsetNegX);
            if (z + 1 < depth) spreadTo(data, queue, current, x, y, z + 1, index + data.offsetPosZ);
            if (z > 0) spreadTo(data, queue, current, x, y, z - 1, index + data.offsetNegZ);
            if (y + 1 < height) spreadTo(data, queue, current, x, y + 1, z, index + data.offsetPosY);
            if (y > 0) spreadTo(data, queue, current, x, y - 1, z, index + data.offsetNegY);
        }
    }

    private void enqueueNeighborAdds(RegionLightData data, IntBucketQueue queue, int index) {
        int x = data.localX(index);
        int y = data.localY(index);
        int z = data.localZ(index);
        enqueueIfLit(data, queue, x + 1, y, z, index + data.offsetPosX);
        enqueueIfLit(data, queue, x - 1, y, z, index + data.offsetNegX);
        enqueueIfLit(data, queue, x, y, z + 1, index + data.offsetPosZ);
        enqueueIfLit(data, queue, x, y, z - 1, index + data.offsetNegZ);
        enqueueIfLit(data, queue, x, y + 1, z, index + data.offsetPosY);
        enqueueIfLit(data, queue, x, y - 1, z, index + data.offsetNegY);
    }

    private void enqueueIfLit(RegionLightData data, IntBucketQueue queue, int nextX, int nextY, int nextZ, int nextIndex) {
        RegionBounds bounds = data.bounds;
        if (nextX < 0 || nextX >= bounds.widthBlocks() || nextZ < 0 || nextZ >= bounds.depthBlocks() || nextY < 0 || nextY >= bounds.heightBlocks()) {
            return;
        }
        int light = data.blockLight[nextIndex] & 0xF;
        if (light > 1) {
            queue.enqueueUnchecked(light, nextIndex);
        }
    }

    private void spreadComputeTo(byte[] blockLight, byte[] opacityArray, IntBucketQueue queue, BitSet litSections,
                                 int sectionWidth, int sectionsPerPlane,
                                 int current, int nextX, int nextY, int nextZ, int nextIndex) {
        int candidate = current - propagationCost(opacityArray[nextIndex] & 0xF);
        if (candidate > (blockLight[nextIndex] & 0xF)) {
            blockLight[nextIndex] = (byte) candidate;
            litSections.set((nextX >> 4) + (nextZ >> 4) * sectionWidth + (nextY >> 4) * sectionsPerPlane);
            if (candidate > 1) {
                queue.enqueueUnchecked(candidate, nextIndex);
            }
        }
    }

    private void spreadTo(RegionLightData data, IntBucketQueue queue, int current, int nextX, int nextY, int nextZ, int nextIndex) {
        int candidate = current - propagationCost(data.opacity[nextIndex] & 0xF);
        if (candidate > (data.blockLight[nextIndex] & 0xF)) {
            data.blockLight[nextIndex] = (byte) candidate;
            data.markDirtyBlockLocal(nextX, nextY, nextZ);
            if (candidate > 1) {
                queue.enqueueUnchecked(candidate, nextIndex);
            }
        }
    }

    private static int propagationCost(int opacity) {
        return opacity <= 0 ? 1 : opacity;
    }
}
