package cn.star.lumen.light.engine;

import cn.star.lumen.light.LumenConstants;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.runtime.RuntimeLightChangeBuffer;
import cn.star.lumen.light.util.IntBucketQueue;
import cn.star.lumen.test.LumenBenchmarkSupport;

import java.util.Arrays;

public final class LumenSkyLightEngine {
    private static final int RUNTIME_REPAIR_RADIUS_XZ = Math.max(0, Integer.getInteger("lumen.sky.runtimeRepairRadius", 2));
    private static final int RUNTIME_REPAIR_RADIUS_Y = Math.max(0, Integer.getInteger("lumen.sky.runtimeRepairRadiusY", 4));
    private static final int RUNTIME_OPENING_REPAIR_RADIUS_XZ = Math.max(0,
            Integer.getInteger("lumen.sky.runtimeOpeningRepairRadius", RUNTIME_REPAIR_RADIUS_XZ));
    private static final int RUNTIME_FULL_SKY_RECOMPUTE_COLUMN_PERCENT = Math.max(0,
            Math.min(Integer.getInteger("lumen.sky.runtimeFullRecomputeColumnPercent", 75), 100));

    private final ThreadLocal<RuntimeColumns> runtimeColumns = ThreadLocal.withInitial(RuntimeColumns::new);
    private final ThreadLocal<int[]> columnStopY = ThreadLocal.withInitial(() -> new int[0]);

    public void compute(RegionLightData data) {
        IntBucketQueue queue = LumenEngineScratch.get().lightQueue;
        queue.clear();
        RegionBounds bounds = data.bounds;
        boolean metrics = LumenBenchmarkSupport.enabled();
        int oldSeedCandidates = 0;
        int seeds = 0;
        int width = bounds.widthBlocks();
        int depth = bounds.depthBlocks();
        int area = bounds.area();
        int height = bounds.heightBlocks();
        byte[] skyLight = data.skyLight;
        byte[] opacityArray = data.opacity;
        int[] stopY = columnStopY.get();
        if (stopY.length < area) {
            stopY = new int[area];
            columnStopY.set(stopY);
        }

        Arrays.fill(skyLight, (byte) 0);
        for (int z = 0; z < depth; z++) {
            int columnZBase = z * width;
            for (int x = 0; x < width; x++) {
                int columnBase = columnZBase + x;
                int colStop = -1;
                for (int y = height - 1; y >= 0; y--) {
                    int index = columnBase + y * area;
                    int opacity = opacityArray[index] & 0xF;
                    int light;
                    if (opacity == 0) {
                        light = LumenConstants.MAX_LIGHT;
                    } else {
                        light = propagatedCandidate(LumenConstants.MAX_LIGHT, opacity);
                    }
                    skyLight[index] = (byte) light;
                    if (metrics && light > 1) {
                        oldSeedCandidates++;
                    }
                    if (opacity != 0) {
                        colStop = y;
                        break;
                    }
                }
                stopY[columnBase] = colStop;
            }
        }

        data.markCoreSkySectionsDirty();
        seeds = seedFrontiers(data, queue, stopY);
        int dequeues = spread(data, queue, metrics);
        if (metrics) {
            LumenBenchmarkSupport.count("lumen.sky.old_seed_candidates", oldSeedCandidates);
            LumenBenchmarkSupport.count("lumen.sky.frontier.seeds", seeds);
            LumenBenchmarkSupport.count("lumen.sky.frontier.skipped", oldSeedCandidates - seeds);
            LumenBenchmarkSupport.count("lumen.sky.spread.dequeues", dequeues);
        }
    }

    public void applyRuntimeChanges(RegionLightData data, RuntimeLightChangeBuffer changes) {
        RuntimeColumns columns = runtimeColumns.get();
        collectColumns(data, changes, columns);
        LumenBenchmarkSupport.count("lumen.sky.runtime.columns", columns.count);
        if (columns.count == 0) {
            return;
        }
        if (shouldPromoteToFullSkyRecompute(data, columns)) {
            LumenBenchmarkSupport.count("lumen.sky.runtime.promoted_full_recompute");
            compute(data);
            return;
        }
        recomputeColumnsShallow(data, columns);
        LumenBenchmarkSupport.count("lumen.sky.runtime.shallow");
        repairRuntimeArea(data, columns);
    }

    private boolean shouldPromoteToFullSkyRecompute(RegionLightData data, RuntimeColumns columns) {
        if (RUNTIME_FULL_SKY_RECOMPUTE_COLUMN_PERCENT <= 0 || !columns.opaqueSkyCutAdded || columns.openedSkyPath) {
            return false;
        }
        int totalColumns = data.bounds.widthBlocks() * data.bounds.depthBlocks();
        return columns.count * 100 >= totalColumns * RUNTIME_FULL_SKY_RECOMPUTE_COLUMN_PERCENT;
    }

    private void collectColumns(RegionLightData data, RuntimeLightChangeBuffer changes, RuntimeColumns columns) {
        int width = data.bounds.widthBlocks();
        int area = data.bounds.area();
        columns.reset(width * data.bounds.depthBlocks());
        for (int i = 0; i < changes.size(); i++) {
            long change = changes.get(i);
            if (!RuntimeLightChangeBuffer.hasSkyChange(change)) {
                continue;
            }
            int index = RuntimeLightChangeBuffer.localIndex(change);
            int localY = index / area;
            int column = index - localY * area;
            if (RuntimeLightChangeBuffer.hasSkyMaterialChange(change)) {
                int localZ = column / width;
                int localX = column - localZ * width;
                data.markDirtySkyLocal(localX, localY, localZ);
            }
            columns.add(column, localY, requiresFullDepthRepair(data, change, index, localY),
                    RuntimeLightChangeBuffer.oldOpacity(change), RuntimeLightChangeBuffer.newOpacity(change));
        }
    }

    private boolean requiresFullDepthRepair(RegionLightData data, long change, int index, int localY) {
        if (RuntimeLightChangeBuffer.oldOpacity(change) == RuntimeLightChangeBuffer.newOpacity(change)) {
            return false;
        }
        if ((data.skyLight[index] & 0xF) != 0) {
            return true;
        }
        return localY + 1 >= data.bounds.heightBlocks()
                || (data.skyLight[index + data.offsetPosY] & 0xF) != 0;
    }

    private void recomputeColumnsShallow(RegionLightData data, RuntimeColumns columns) {
        int width = data.bounds.widthBlocks();
        int area = data.bounds.area();
        int maxY = data.bounds.heightBlocks() - 1;
        for (int i = 0; i < columns.count; i++) {
            int column = columns.columns[i];
            int localZ = column / width;
            int localX = column - localZ * width;
            int base = localX + localZ * width;
            int localY = columns.maxY[column];
            if (localY > maxY) {
                localY = maxY;
            }
            int above = localY == maxY ? LumenConstants.MAX_LIGHT : (data.skyLight[base + (localY + 1) * area] & 0xF);
            updateSkyCell(data, localX, localY, localZ, base + localY * area, above);
            if (localY > 0) {
                int index = base + (localY - 1) * area;
                int vertical = data.skyLight[base + localY * area] & 0xF;
                int opacity = data.opacity[index] & 0xF;
                int verticalCandidate = verticalCandidate(vertical, opacity);
                int lateral = lateralCandidate(data, localX, localY - 1, localZ, index);
                setSkyCell(data, localX, localY - 1, localZ, index, verticalCandidate >= lateral ? verticalCandidate : lateral);
            }
        }
    }

    private void repairRuntimeArea(RegionLightData data, RuntimeColumns columns) {
        int width = data.bounds.widthBlocks();
        int depth = data.bounds.depthBlocks();
        int height = data.bounds.heightBlocks();
        int minX = width;
        int minY = height;
        int minZ = depth;
        int maxX = -1;
        int maxY = -1;
        int maxZ = -1;

        for (int i = 0; i < columns.count; i++) {
            int column = columns.columns[i];
            int localZ = column / width;
            int localX = column - localZ * width;
            int localMinY = columns.minY[column];
            int localMaxY = columns.maxY[column];
            if (localX < minX) minX = localX;
            if (localX > maxX) maxX = localX;
            if (localZ < minZ) minZ = localZ;
            if (localZ > maxZ) maxZ = localZ;
            if (localMinY < minY) minY = localMinY;
            if (localMaxY > maxY) maxY = localMaxY;
        }
        if (maxX < 0) {
            return;
        }

        int changedMinY = minY;
        int changedMaxY = maxY;
        boolean useRepairMask = false;
        boolean seedLateral = !columns.fullDepthRepair;
        if (columns.fullDepthRepair) {
            if (columns.opaqueSkyCutAdded && !columns.openedSkyPath) {
                columns.beginRepairMask(width * depth);
                markFullDepthSkyCutColumns(data, columns, changedMinY, changedMaxY);
                if (columns.repairCount > 0) {
                    minX = columns.repairMinX;
                    maxX = columns.repairMaxX;
                    minZ = columns.repairMinZ;
                    maxZ = columns.repairMaxZ;
                    useRepairMask = true;
                }
            } else if (columns.openedSkyPath) {
                minX = Math.max(0, minX - RUNTIME_OPENING_REPAIR_RADIUS_XZ);
                maxX = Math.min(width - 1, maxX + RUNTIME_OPENING_REPAIR_RADIUS_XZ);
                minZ = Math.max(0, minZ - RUNTIME_OPENING_REPAIR_RADIUS_XZ);
                maxZ = Math.min(depth - 1, maxZ + RUNTIME_OPENING_REPAIR_RADIUS_XZ);
                seedLateral = true;
            }
        } else {
            minX = Math.max(0, minX - RUNTIME_REPAIR_RADIUS_XZ);
            maxX = Math.min(width - 1, maxX + RUNTIME_REPAIR_RADIUS_XZ);
            minZ = Math.max(0, minZ - RUNTIME_REPAIR_RADIUS_XZ);
            maxZ = Math.min(depth - 1, maxZ + RUNTIME_REPAIR_RADIUS_XZ);
        }
        minY = columns.fullDepthRepair ? 0 : Math.max(0, minY - RUNTIME_REPAIR_RADIUS_Y);
        maxY = Math.min(height - 1, maxY + RUNTIME_REPAIR_RADIUS_Y);

        int cells = (useRepairMask ? columns.repairCount : (maxX - minX + 1) * (maxZ - minZ + 1))
                * (maxY - minY + 1);
        LumenBenchmarkSupport.count("lumen.sky.runtime.repair.cells", cells);
        int dirtyBefore = columns.fullDepthRepair ? data.dirtySkySections.cardinality() : 0;

        if (useRepairMask) {
            clearRepairColumns(data, columns, minY, maxY);
        } else {
            clearRepairBox(data, minX, maxX, minY, maxY, minZ, maxZ);
        }

        if (columns.fullDepthRepair) {
            LumenBenchmarkSupport.count("lumen.sky.runtime.full_depth_dirty_sections",
                    data.dirtySkySections.cardinality() - dirtyBefore);
        }

        IntBucketQueue queue = LumenEngineScratch.get().lightQueue;
        queue.clear();
        if (useRepairMask) {
            seedRepairColumns(data, queue, columns, minY, maxY);
            seedRepairCells(data, queue, columns, minY, maxY);
            spreadRepair(data, queue, minX, maxX, minY, maxY, minZ, maxZ, columns);
        } else {
            seedRepairColumns(data, queue, minX, maxX, minY, maxY, minZ, maxZ);
            seedRepairOutside(data, minX, maxX, minY, maxY, minZ, maxZ, seedLateral);
            seedRepairCells(data, queue, minX, maxX, minY, maxY, minZ, maxZ);
            spreadRepair(data, queue, minX, maxX, minY, maxY, minZ, maxZ, null);
        }
        LumenBenchmarkSupport.count("lumen.sky.runtime.repair");
    }

    private void markFullDepthSkyCutColumns(RegionLightData data, RuntimeColumns columns, int minY, int maxY) {
        int width = data.bounds.widthBlocks();
        int depth = data.bounds.depthBlocks();
        int area = data.bounds.area();
        for (int z = 0; z < depth; z++) {
            int rowBase = z * width;
            for (int x = 0; x < width; x++) {
                int columnBase = rowBase + x;
                if (hasFullDepthSkyCutBarrier(data, columnBase, area, minY, maxY)) {
                    columns.markRepairColumn(columnBase, x, z);
                }
            }
        }
    }

    private boolean hasFullDepthSkyCutBarrier(RegionLightData data, int columnBase, int area, int minY, int maxY) {
        for (int y = maxY; y >= minY; y--) {
            if ((data.opacity[columnBase + y * area] & 0xF) >= LumenConstants.MAX_LIGHT) {
                return true;
            }
        }
        return false;
    }

    private void clearRepairBox(RegionLightData data, int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        int width = data.bounds.widthBlocks();
        int area = data.bounds.area();
        for (int y = minY; y <= maxY; y++) {
            int yBase = y * area;
            for (int z = minZ; z <= maxZ; z++) {
                int index = yBase + z * width + minX;
                for (int x = minX; x <= maxX; x++, index++) {
                    if ((data.skyLight[index] & 0xF) != 0) {
                        data.skyLight[index] = 0;
                        data.markDirtySkyLocal(x, y, z);
                    }
                }
            }
        }
    }

    private void clearRepairColumns(RegionLightData data, RuntimeColumns columns, int minY, int maxY) {
        int area = data.bounds.area();
        for (int i = 0; i < columns.repairCount; i++) {
            int column = columns.repairColumns[i];
            int x = columns.repairLocalX[i];
            int z = columns.repairLocalZ[i];
            for (int y = minY, index = column + minY * area; y <= maxY; y++, index += area) {
                if ((data.skyLight[index] & 0xF) != 0) {
                    data.skyLight[index] = 0;
                    data.markDirtySkyLocal(x, y, z);
                }
            }
        }
    }

    private void seedRepairColumns(RegionLightData data, IntBucketQueue queue, int minX, int maxX, int minY, int maxY,
                                   int minZ, int maxZ) {
        int height = data.bounds.heightBlocks();
        int width = data.bounds.widthBlocks();
        int area = data.bounds.area();
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) {
                int columnBase = x + z * width;
                int incoming = maxY + 1 >= height ? LumenConstants.MAX_LIGHT
                        : (data.skyLight[columnBase + (maxY + 1) * area] & 0xF);
                for (int y = maxY, index = columnBase + maxY * area; y >= minY; y--, index -= area) {
                    int opacity = data.opacity[index] & 0xF;
                    int next = verticalCandidate(incoming, opacity);
                    setSkyCell(data, x, y, z, index, next);
                    incoming = next;
                    if (incoming <= 0) {
                        break;
                    }
                }
            }
        }
    }

    private void seedRepairColumns(RegionLightData data, IntBucketQueue queue, RuntimeColumns columns, int minY, int maxY) {
        int height = data.bounds.heightBlocks();
        int area = data.bounds.area();
        for (int i = 0; i < columns.repairCount; i++) {
            int column = columns.repairColumns[i];
            int x = columns.repairLocalX[i];
            int z = columns.repairLocalZ[i];
            int incoming = maxY + 1 >= height ? LumenConstants.MAX_LIGHT
                    : (data.skyLight[column + (maxY + 1) * area] & 0xF);
            for (int y = maxY, index = column + maxY * area; y >= minY; y--, index -= area) {
                int opacity = data.opacity[index] & 0xF;
                int next = verticalCandidate(incoming, opacity);
                setSkyCell(data, x, y, z, index, next);
                incoming = next;
                if (incoming <= 0) {
                    break;
                }
            }
        }
    }

    private void seedRepairOutside(RegionLightData data, int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                                   boolean seedLateral) {
        int width = data.bounds.widthBlocks();
        int depth = data.bounds.depthBlocks();
        int height = data.bounds.heightBlocks();
        if (seedLateral) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (minX > 0) {
                        seedRepairFromNeighbor(data, minX, y, z, data.localIndex(minX, y, z), data.offsetNegX);
                    }
                    if (maxX + 1 < width) {
                        seedRepairFromNeighbor(data, maxX, y, z, data.localIndex(maxX, y, z), data.offsetPosX);
                    }
                }
                for (int x = minX; x <= maxX; x++) {
                    if (minZ > 0) {
                        seedRepairFromNeighbor(data, x, y, minZ, data.localIndex(x, y, minZ), data.offsetNegZ);
                    }
                    if (maxZ + 1 < depth) {
                        seedRepairFromNeighbor(data, x, y, maxZ, data.localIndex(x, y, maxZ), data.offsetPosZ);
                    }
                }
            }
        }
        if (minY > 0) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    seedRepairFromNeighbor(data, x, minY, z, data.localIndex(x, minY, z), data.offsetNegY);
                }
            }
        }
        if (maxY + 1 < height) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    seedRepairFromAbove(data, x, maxY, z, data.localIndex(x, maxY, z));
                }
            }
        }
    }

    private void seedRepairFromNeighbor(RegionLightData data, int x, int y, int z, int index, int neighborOffset) {
        int neighbor = data.skyLight[index + neighborOffset] & 0xF;
        int candidate = propagatedCandidate(neighbor, data.opacity[index] & 0xF);
        if (candidate > (data.skyLight[index] & 0xF)) {
            data.skyLight[index] = (byte) candidate;
            data.markDirtySkyLocal(x, y, z);
        }
    }

    private void seedRepairFromAbove(RegionLightData data, int x, int y, int z, int index) {
        int incoming = data.skyLight[index + data.offsetPosY] & 0xF;
        int opacity = data.opacity[index] & 0xF;
        int candidate = verticalCandidate(incoming, opacity);
        if (candidate > (data.skyLight[index] & 0xF)) {
            data.skyLight[index] = (byte) candidate;
            data.markDirtySkyLocal(x, y, z);
        }
    }

    private void seedRepairCells(RegionLightData data, IntBucketQueue queue, int minX, int maxX, int minY, int maxY,
                                 int minZ, int maxZ) {
        int width = data.bounds.widthBlocks();
        int area = data.bounds.area();
        for (int y = minY; y <= maxY; y++) {
            int yBase = y * area;
            for (int z = minZ; z <= maxZ; z++) {
                int index = yBase + z * width + minX;
                for (int x = minX; x <= maxX; x++, index++) {
                    seedRepairCell(data, queue, index);
                }
            }
        }
    }

    private void seedRepairCells(RegionLightData data, IntBucketQueue queue, RuntimeColumns columns, int minY, int maxY) {
        int area = data.bounds.area();
        for (int i = 0; i < columns.repairCount; i++) {
            int column = columns.repairColumns[i];
            for (int y = minY, index = column + minY * area; y <= maxY; y++, index += area) {
                seedRepairCell(data, queue, index);
            }
        }
    }

    private void seedRepairCell(RegionLightData data, IntBucketQueue queue, int index) {
        int current = data.skyLight[index] & 0xF;
        if (current > 1) {
            queue.enqueueUnchecked(current, index);
        }
    }

    private void spreadRepair(RegionLightData data, IntBucketQueue queue, int minX, int maxX, int minY, int maxY,
                              int minZ, int maxZ, RuntimeColumns repairMask) {
        int width = data.bounds.widthBlocks();
        int area = data.bounds.area();
        int index;
        while ((index = queue.poll()) >= 0) {
            int current = data.skyLight[index] & 0xF;
            if (current <= 1) {
                continue;
            }
            int y = index / area;
            int rem = index - y * area;
            int z = rem / width;
            int x = rem - z * width;

            if (x + 1 <= maxX) {
                spreadRepairTo(data, queue, current, x + 1, y, z, index + data.offsetPosX, repairMask);
            }
            if (x - 1 >= minX) {
                spreadRepairTo(data, queue, current, x - 1, y, z, index + data.offsetNegX, repairMask);
            }
            if (z + 1 <= maxZ) {
                spreadRepairTo(data, queue, current, x, y, z + 1, index + data.offsetPosZ, repairMask);
            }
            if (z - 1 >= minZ) {
                spreadRepairTo(data, queue, current, x, y, z - 1, index + data.offsetNegZ, repairMask);
            }
            if (y + 1 <= maxY) {
                spreadRepairTo(data, queue, current, x, y + 1, z, index + data.offsetPosY, repairMask);
            }
            if (y - 1 >= minY) {
                spreadRepairTo(data, queue, current, x, y - 1, z, index + data.offsetNegY, repairMask);
            }
        }
    }

    private void spreadRepairTo(RegionLightData data, IntBucketQueue queue, int current, int nextX, int nextY, int nextZ,
                                int nextIndex, RuntimeColumns repairMask) {
        if (repairMask != null && !repairMask.isRepairColumn(nextX + nextZ * data.bounds.widthBlocks())) {
            return;
        }
        spreadTo(data, queue, current, nextX, nextY, nextZ, nextIndex);
    }

    private void setSkyCell(RegionLightData data, int localX, int localY, int localZ, int index, int next) {
        if ((data.skyLight[index] & 0xF) != next) {
            data.skyLight[index] = (byte) next;
            data.markDirtySkyLocal(localX, localY, localZ);
        }
    }

    private void updateSkyCell(RegionLightData data, int localX, int localY, int localZ, int index, int incoming) {
        int opacity = data.opacity[index] & 0xF;
        int next = verticalCandidate(incoming, opacity);
        if ((data.skyLight[index] & 0xF) != next) {
            data.skyLight[index] = (byte) next;
            data.markDirtySkyLocal(localX, localY, localZ);
        }
    }

    private int lateralCandidate(RegionLightData data, int localX, int localY, int localZ, int index) {
        int opacity = data.opacity[index] & 0xF;
        if (opacity >= LumenConstants.MAX_LIGHT) {
            return 0;
        }
        int best = neighborSky(data, localX + 1, localY, localZ, index + data.offsetPosX);
        int value = neighborSky(data, localX - 1, localY, localZ, index + data.offsetNegX);
        if (value > best) {
            best = value;
        }
        value = neighborSky(data, localX, localY, localZ + 1, index + data.offsetPosZ);
        if (value > best) {
            best = value;
        }
        value = neighborSky(data, localX, localY, localZ - 1, index + data.offsetNegZ);
        if (value > best) {
            best = value;
        }
        return propagatedCandidate(best, opacity);
    }

    private int neighborSky(RegionLightData data, int localX, int localY, int localZ, int index) {
        if (localX < 0 || localX >= data.bounds.widthBlocks() || localZ < 0 || localZ >= data.bounds.depthBlocks()
                || localY < 0 || localY >= data.bounds.heightBlocks()) {
            return 0;
        }
        return data.skyLight[index] & 0xF;
    }

    private int seedFrontiers(RegionLightData data, IntBucketQueue queue, int[] stopY) {
        RegionBounds bounds = data.bounds;
        int width = bounds.widthBlocks();
        int depth = bounds.depthBlocks();
        int area = bounds.area();
        byte[] skyLight = data.skyLight;
        byte[] opacity = data.opacity;
        int offsetPosX = data.offsetPosX;
        int offsetNegX = data.offsetNegX;
        int offsetPosZ = data.offsetPosZ;
        int offsetNegZ = data.offsetNegZ;
        int offsetNegY = data.offsetNegY;
        int seeds = 0;

        for (int z = 0; z < depth; z++) {
            int rowBase = z * width;
            for (int x = 0; x < width; x++) {
                int col = rowBase + x;
                int colStop = stopY[col];
                int westStop = x > 0 ? stopY[col - 1] : -1;
                int eastStop = x + 1 < width ? stopY[col + 1] : -1;
                int northStop = z > 0 ? stopY[col - width] : -1;
                int southStop = z + 1 < depth ? stopY[col + width] : -1;

                int maxNeighborStop = westStop;
                if (eastStop > maxNeighborStop) maxNeighborStop = eastStop;
                if (northStop > maxNeighborStop) maxNeighborStop = northStop;
                if (southStop > maxNeighborStop) maxNeighborStop = southStop;

                int minY = Math.max(0, colStop);
                boolean queuedStopY = false;
                for (int y = minY; y < maxNeighborStop; y++) {
                    int index = col + y * area;
                    int current = skyLight[index] & 0xF;
                    if (current <= 1) {
                        continue;
                    }
                    if ((y < westStop && canImproveZeroSky(current, opacity[index + offsetNegX] & 0xF))
                            || (y < eastStop && canImproveZeroSky(current, opacity[index + offsetPosX] & 0xF))
                            || (y < northStop && canImproveZeroSky(current, opacity[index + offsetNegZ] & 0xF))
                            || (y < southStop && canImproveZeroSky(current, opacity[index + offsetPosZ] & 0xF))) {
                        queue.enqueueUnchecked(current, index);
                        seeds++;
                        if (y == colStop) {
                            queuedStopY = true;
                        }
                    }
                }

                if (colStop > 0 && !queuedStopY) {
                    int stopIndex = col + colStop * area;
                    int current = skyLight[stopIndex] & 0xF;
                    if (current > 1 && canImproveZeroSky(current, opacity[stopIndex + offsetNegY] & 0xF)) {
                        queue.enqueueUnchecked(current, stopIndex);
                        seeds++;
                    }
                }
            }
        }
        return seeds;
    }

    private static boolean canImproveZeroSky(int current, int neighborOpacity) {
        return current > propagationCost(neighborOpacity);
    }

    private int spread(RegionLightData data, IntBucketQueue queue, boolean metrics) {
        RegionBounds bounds = data.bounds;
        int width = bounds.widthBlocks();
        int depth = bounds.depthBlocks();
        int height = bounds.heightBlocks();
        int area = bounds.area();
        byte[] skyLight = data.skyLight;
        byte[] opacity = data.opacity;
        int offsetPosX = data.offsetPosX;
        int offsetNegX = data.offsetNegX;
        int offsetPosZ = data.offsetPosZ;
        int offsetNegZ = data.offsetNegZ;
        int offsetPosY = data.offsetPosY;
        int offsetNegY = data.offsetNegY;
        int dequeues = 0;
        int index;
        while ((index = queue.poll()) >= 0) {
            if (metrics) {
                dequeues++;
            }
            int current = skyLight[index] & 0xF;
            if (current <= 1) {
                continue;
            }

            int y = index / area;
            int rem = index - y * area;
            int z = rem / width;
            int x = rem - z * width;

            if (x + 1 < width) {
                spreadTo(data, skyLight, opacity, queue, current, x + 1, y, z, index + offsetPosX);
            }
            if (x > 0) {
                spreadTo(data, skyLight, opacity, queue, current, x - 1, y, z, index + offsetNegX);
            }
            if (z + 1 < depth) {
                spreadTo(data, skyLight, opacity, queue, current, x, y, z + 1, index + offsetPosZ);
            }
            if (z > 0) {
                spreadTo(data, skyLight, opacity, queue, current, x, y, z - 1, index + offsetNegZ);
            }
            if (y + 1 < height) {
                spreadTo(data, skyLight, opacity, queue, current, x, y + 1, z, index + offsetPosY);
            }
            if (y > 0) {
                spreadTo(data, skyLight, opacity, queue, current, x, y - 1, z, index + offsetNegY);
            }
        }
        return dequeues;
    }

    private void spreadTo(RegionLightData data, byte[] skyLight, byte[] opacity, IntBucketQueue queue,
                          int current, int nextX, int nextY, int nextZ, int nextIndex) {
        int candidate = propagatedCandidate(current, opacity[nextIndex] & 0xF);
        if (candidate > (skyLight[nextIndex] & 0xF)) {
            skyLight[nextIndex] = (byte) candidate;
            data.markDirtySkyLocal(nextX, nextY, nextZ);
            if (candidate > 1) {
                queue.enqueueUnchecked(candidate, nextIndex);
            }
        }
    }

    private void spreadTo(RegionLightData data, IntBucketQueue queue, int current, int nextX, int nextY, int nextZ, int nextIndex) {
        int candidate = propagatedCandidate(current, data.opacity[nextIndex] & 0xF);
        if (candidate > (data.skyLight[nextIndex] & 0xF)) {
            data.skyLight[nextIndex] = (byte) candidate;
            data.markDirtySkyLocal(nextX, nextY, nextZ);
            if (candidate > 1) {
                queue.enqueueUnchecked(candidate, nextIndex);
            }
        }
    }

    private static int verticalCandidate(int incoming, int opacity) {
        if (incoming <= 0) {
            return 0;
        }
        if (incoming == LumenConstants.MAX_LIGHT && opacity == 0) {
            return LumenConstants.MAX_LIGHT;
        }
        return propagatedCandidate(incoming, opacity);
    }

    private static int propagatedCandidate(int incoming, int opacity) {
        int candidate = incoming - propagationCost(opacity);
        return candidate > 0 ? candidate : 0;
    }

    private static int propagationCost(int opacity) {
        return opacity <= 0 ? 1 : opacity;
    }

    private static final class RuntimeColumns {
        private int[] maxY = new int[0];
        private int[] minY = new int[0];
        private int[] stamps = new int[0];
        private int[] columns = new int[0];
        private int[] repairStamps = new int[0];
        private int[] repairColumns = new int[0];
        private int[] repairLocalX = new int[0];
        private int[] repairLocalZ = new int[0];
        private int stamp;
        private int repairStamp;
        private int count;
        private int repairCount;
        private int repairMinX;
        private int repairMinZ;
        private int repairMaxX;
        private int repairMaxZ;
        private boolean fullDepthRepair;
        private boolean opaqueSkyCutAdded;
        private boolean openedSkyPath;

        private void reset(int capacity) {
            ensureCapacity(capacity);
            count = 0;
            fullDepthRepair = false;
            opaqueSkyCutAdded = false;
            openedSkyPath = false;
            stamp++;
            if (stamp == 0) {
                Arrays.fill(stamps, 0);
                stamp = 1;
            }
        }

        private void ensureCapacity(int capacity) {
            if (maxY.length >= capacity) {
                return;
            }
            maxY = new int[capacity];
            minY = new int[capacity];
            stamps = new int[capacity];
            columns = new int[capacity];
            repairStamps = new int[capacity];
            repairColumns = new int[capacity];
            repairLocalX = new int[capacity];
            repairLocalZ = new int[capacity];
        }

        private void add(int column, int localY, boolean fullDepthRepair, int oldOpacity, int newOpacity) {
            if (fullDepthRepair) {
                this.fullDepthRepair = true;
                if (oldOpacity < LumenConstants.MAX_LIGHT && newOpacity >= LumenConstants.MAX_LIGHT) {
                    opaqueSkyCutAdded = true;
                }
                if (newOpacity < oldOpacity) {
                    openedSkyPath = true;
                }
            }
            if (stamps[column] != stamp) {
                stamps[column] = stamp;
                maxY[column] = localY;
                minY[column] = localY;
                columns[count++] = column;
            } else if (localY > maxY[column]) {
                maxY[column] = localY;
            } else if (localY < minY[column]) {
                minY[column] = localY;
            }
        }

        private void beginRepairMask(int capacity) {
            ensureCapacity(capacity);
            repairCount = 0;
            repairMinX = Integer.MAX_VALUE;
            repairMinZ = Integer.MAX_VALUE;
            repairMaxX = -1;
            repairMaxZ = -1;
            repairStamp++;
            if (repairStamp == 0) {
                Arrays.fill(repairStamps, 0);
                repairStamp = 1;
            }
        }

        private void markRepairColumn(int column, int localX, int localZ) {
            if (repairStamps[column] == repairStamp) {
                return;
            }
            repairStamps[column] = repairStamp;
            repairColumns[repairCount] = column;
            repairLocalX[repairCount] = localX;
            repairLocalZ[repairCount] = localZ;
            repairCount++;
            if (localX < repairMinX) repairMinX = localX;
            if (localX > repairMaxX) repairMaxX = localX;
            if (localZ < repairMinZ) repairMinZ = localZ;
            if (localZ > repairMaxZ) repairMaxZ = localZ;
        }

        private boolean isRepairColumn(int column) {
            return repairStamps[column] == repairStamp;
        }
    }
}
