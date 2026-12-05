package cn.star.lumen.light.engine;

import cn.star.lumen.light.LumenConstants;
import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.runtime.RuntimeLightChangeBuffer;
import cn.star.lumen.light.util.IntBucketQueue;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LumenSkyLightEngineTest {
    private static final int WIDTH = 48;
    private static final int HEIGHT = 32;
    private static final int ROOF_Y = 24;
    private static final int ROOF_MIN = 8;
    private static final int ROOF_MAX = 39;
    private static final int CENTER = 24;
    private static final int DEEP_Y = 10;
    private static final int LEAF_Y = 12;

    @Test
    void runtimeSolidRoofRepairClearsStaleSkylightBelowShallowBand() {
        RegionLightData data = newRegionData();
        LumenSkyLightEngine engine = new LumenSkyLightEngine();
        engine.compute(data);
        data.clearDirty();

        RuntimeLightChangeBuffer changes = applyRoofOpacity(data, LumenConstants.MAX_LIGHT);

        engine.applyRuntimeChanges(data, changes);

        assertEquals(0, sky(data, CENTER, ROOF_Y - 1, CENTER));
        assertEquals(0, sky(data, CENTER, DEEP_Y, CENTER));
        assertTrue(data.dirtySkySections.get(data.sectionLinearIndexLocal(CENTER, DEEP_Y, CENTER)));
    }

    @Test
    void runtimePartialOpacityRepairPreservesFilteredSkylight() {
        RegionLightData data = newRegionData();
        LumenSkyLightEngine engine = new LumenSkyLightEngine();
        engine.compute(data);

        RuntimeLightChangeBuffer changes = applyRoofOpacity(data, 1);

        engine.applyRuntimeChanges(data, changes);

        assertEquals(14, sky(data, CENTER, ROOF_Y, CENTER));
        assertEquals(13, sky(data, CENTER, ROOF_Y - 1, CENTER));
        assertEquals(0, sky(data, CENTER, DEEP_Y, CENTER));
    }

    @Test
    void computeStopsDirectSkySourceAtLeavesLikeVanilla() {
        RegionLightData data = newRegionData();
        for (int z = CENTER - 2; z <= CENTER + 2; z++) {
            for (int x = CENTER - 2; x <= CENTER + 2; x++) {
                data.opacity[data.localIndex(x, LEAF_Y, z)] = 1;
            }
        }

        new LumenSkyLightEngine().compute(data);

        assertEquals(15, sky(data, CENTER, LEAF_Y + 1, CENTER));
        assertEquals(14, sky(data, CENTER, LEAF_Y, CENTER));
        assertEquals(13, sky(data, CENTER, LEAF_Y - 1, CENTER));
        assertEquals(12, sky(data, CENTER, LEAF_Y - 2, CENTER));
    }

    @Test
    void runtimeGlassMaterialChangePublishesSkySectionWhenLevelIsUnchanged() {
        RegionLightData data = newRegionData();
        LumenSkyLightEngine engine = new LumenSkyLightEngine();
        engine.compute(data);
        data.clearDirty();

        int index = data.localIndex(CENTER, LEAF_Y, CENTER);
        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer(1);
        changes.addMaterial(index,
                LightMaterial.pack(0, 0, LightMaterial.FLAG_AIR | LightMaterial.FLAG_SKYLIGHT_DOWN),
                LightMaterial.pack(0, 0, LightMaterial.FLAG_GLASS | LightMaterial.FLAG_SKYLIGHT_DOWN));

        engine.applyRuntimeChanges(data, changes);

        assertEquals(15, sky(data, CENTER, LEAF_Y, CENTER));
        assertTrue(data.dirtySkySections.get(data.sectionLinearIndexLocal(CENTER, LEAF_Y, CENTER)));
    }

    @Test
    void runtimeSolidRoofRepairDoesNotReseedFromStaleCoveredLeavesOutsideRepairBox() {
        RegionLightData data = newRegionData();
        for (int z = ROOF_MIN; z <= ROOF_MAX; z++) {
            for (int x = ROOF_MIN; x <= ROOF_MAX; x++) {
                data.opacity[data.localIndex(x, LEAF_Y, z)] = 1;
            }
        }

        LumenSkyLightEngine engine = new LumenSkyLightEngine();
        engine.compute(data);

        for (int z = ROOF_MIN; z <= ROOF_MAX; z++) {
            for (int x = ROOF_MIN; x <= ROOF_MAX; x++) {
                data.opacity[data.localIndex(x, ROOF_Y, z)] = LumenConstants.MAX_LIGHT_BYTE;
            }
        }

        RuntimeLightChangeBuffer changes = applyRoofOpacity(data, 20, 21, 20, 21, LumenConstants.MAX_LIGHT);

        engine.applyRuntimeChanges(data, changes);

        assertEquals(0, sky(data, 21, LEAF_Y, 21));
        assertEquals(0, sky(data, 21, DEEP_Y, 21));
        assertEquals(0, sky(data, 35, LEAF_Y, 35));
        assertEquals(0, sky(data, 35, DEEP_Y, 35));
    }

    @Test
    void runtimeLargeRoofSliceClearsDeepLeafSections() {
        int width = 16;
        int height = 128;
        int roofY = 112;
        int leafY = 24;
        int deepY = 10;
        RegionLightData data = new RegionLightData(new RegionBounds(0, 0, 1, 0, width, width,
                0, height, 0, height / 16, height, width * width, width * width * height));
        for (int z = 0; z < width; z++) {
            for (int x = 0; x < width; x++) {
                data.opacity[data.localIndex(x, leafY, z)] = 1;
            }
        }

        LumenSkyLightEngine engine = new LumenSkyLightEngine();
        engine.compute(data);
        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer(width * width);
        for (int z = 0; z < width; z++) {
            for (int x = 0; x < width; x++) {
                int index = data.localIndex(x, roofY, z);
                data.opacity[index] = LumenConstants.MAX_LIGHT_BYTE;
                changes.addLight(index, LightMaterial.packLight(0, 0),
                        LightMaterial.packLight(LumenConstants.MAX_LIGHT, 0));
            }
        }

        engine.applyRuntimeChanges(data, changes);

        assertEquals(0, sky(data, 8, leafY, 8));
        assertEquals(0, sky(data, 8, deepY, 8));
    }

    @Test
    void runtimeFullDepthRepairClearsRegionBeyondSeedRadius() {
        int width = 64;
        int height = 64;
        int roofY = 48;
        int leafY = 18;
        int deepY = 8;
        int roofMin = 8;
        int roofMax = 55;
        RegionLightData data = new RegionLightData(new RegionBounds(0, 0, 4, 0, width, width,
                0, height, 0, height / 16, height, width * width, width * width * height));
        for (int z = roofMin; z <= roofMax; z++) {
            for (int x = roofMin; x <= roofMax; x++) {
                data.opacity[data.localIndex(x, leafY, z)] = 1;
            }
        }

        LumenSkyLightEngine engine = new LumenSkyLightEngine();
        engine.compute(data);
        for (int z = roofMin; z <= roofMax; z++) {
            for (int x = roofMin; x <= roofMax; x++) {
                data.opacity[data.localIndex(x, roofY, z)] = LumenConstants.MAX_LIGHT_BYTE;
            }
        }

        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer(4);
        for (int z = 31; z <= 32; z++) {
            for (int x = 31; x <= 32; x++) {
                int index = data.localIndex(x, roofY, z);
                changes.addLight(index, LightMaterial.packLight(0, 0),
                        LightMaterial.packLight(LumenConstants.MAX_LIGHT, 0));
            }
        }

        engine.applyRuntimeChanges(data, changes);

        assertEquals(0, sky(data, 52, leafY, 52));
        assertEquals(0, sky(data, 52, deepY, 52));
    }

    @Test
    void removingRoofRestoresDirectSkyAcrossClearedGround() {
        RegionLightData data = newRegionData();
        applyRoofOpacity(data, 15);
        LumenSkyLightEngine engine = new LumenSkyLightEngine();
        engine.compute(data);
        assertEquals(0, sky(data, CENTER, DEEP_Y, CENTER));
        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer(1024);
        for (int z = ROOF_MIN; z <= ROOF_MAX; z++) {
            for (int x = ROOF_MIN; x <= ROOF_MAX; x++) {
                int index = data.localIndex(x, ROOF_Y, z);
                data.opacity[index] = 0;
                changes.addLight(index, LightMaterial.packLight(15, 0), LightMaterial.packLight(0, 0));
            }
        }
        engine.applyRuntimeChanges(data, changes);
        for (int z = ROOF_MIN; z <= ROOF_MAX; z++) {
            for (int x = ROOF_MIN; x <= ROOF_MAX; x++) {
                for (int y = 0; y < HEIGHT; y++) {
                    assertEquals(15, sky(data, x, y, z), x + "," + y + "," + z);
                }
            }
        }
    }

    @Test
    void columnHeightFrontierMatchesReferenceBruteForce() {
        LumenSkyLightEngine engine = new LumenSkyLightEngine();
        int width = 16;
        int height = 32;
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, width, width,
                0, height, 0, height / 16, height, width * width, width * width * height);
        Random random = new Random(0x5EED1234L);
        for (int trial = 0; trial < 12; trial++) {
            RegionLightData actual = new RegionLightData(bounds);
            RegionLightData reference = new RegionLightData(bounds);
            for (int z = 0; z < width; z++) {
                for (int x = 0; x < width; x++) {
                    if (trial % 3 == 0 && x < 2) {
                        continue; // 保留全空虚空列
                    }
                    int groundY = 2 + random.nextInt(6);
                    for (int y = 0; y <= groundY; y++) {
                        actual.opacity[actual.localIndex(x, y, z)] = 15;
                    }
                    if (random.nextInt(4) == 0) {
                        int roofY = 12 + random.nextInt(14);
                        byte op = random.nextBoolean() ? (byte) 15 : (byte) (1 + random.nextInt(14));
                        actual.opacity[actual.localIndex(x, roofY, z)] = op;
                    }
                    if (random.nextInt(5) == 0) {
                        int y = 8 + random.nextInt(height - 10);
                        actual.opacity[actual.localIndex(x, y, z)] = (byte) (1 + random.nextInt(14));
                    }
                }
            }
            System.arraycopy(actual.opacity, 0, reference.opacity, 0, actual.opacity.length);
            engine.compute(actual);
            referenceComputeSky(reference);
            assertArrayEquals(reference.skyLight, actual.skyLight, "trial=" + trial);
        }
    }

    private static void referenceComputeSky(RegionLightData data) {
        RegionBounds bounds = data.bounds;
        int width = bounds.widthBlocks();
        int depth = bounds.depthBlocks();
        int area = bounds.area();
        int height = bounds.heightBlocks();
        Arrays.fill(data.skyLight, (byte) 0);
        for (int z = 0; z < depth; z++) {
            for (int x = 0; x < width; x++) {
                int col = z * width + x;
                for (int y = height - 1; y >= 0; y--) {
                    int idx = col + y * area;
                    int op = data.opacity[idx] & 0xF;
                    if (op == 0) {
                        data.skyLight[idx] = 15;
                    } else {
                        int l = 15 - op;
                        data.skyLight[idx] = (byte) Math.max(0, l);
                        break;
                    }
                }
            }
        }
        IntBucketQueue queue = new IntBucketQueue(16, 4096);
        for (int y = 0; y < height; y++) {
            for (int z = 0; z < depth; z++) {
                for (int x = 0; x < width; x++) {
                    int idx = data.localIndex(x, y, z);
                    int cur = data.skyLight[idx] & 0xF;
                    if (cur > 1) {
                        queue.enqueue(cur, idx);
                    }
                }
            }
        }
        int idx;
        int[] dxs = {1, -1, 0, 0, 0, 0};
        int[] dzs = {0, 0, 1, -1, 0, 0};
        int[] dys = {0, 0, 0, 0, 1, -1};
        while ((idx = queue.poll()) >= 0) {
            int cur = data.skyLight[idx] & 0xF;
            if (cur <= 1) continue;
            int y = idx / area;
            int rem = idx - y * area;
            int z = rem / width;
            int x = rem - z * width;
            for (int dir = 0; dir < 6; dir++) {
                int nx = x + dxs[dir], ny = y + dys[dir], nz = z + dzs[dir];
                if (nx < 0 || nx >= width || nz < 0 || nz >= depth || ny < 0 || ny >= height) continue;
                int nIdx = data.localIndex(nx, ny, nz);
                int op = data.opacity[nIdx] & 0xF;
                int cand = cur - (op <= 0 ? 1 : op);
                if (cand > (data.skyLight[nIdx] & 0xF)) {
                    data.skyLight[nIdx] = (byte) cand;
                    if (cand > 1) queue.enqueue(cand, nIdx);
                }
            }
        }
    }

    private static RegionLightData newRegionData() {
        RegionBounds bounds = new RegionBounds(0, 0, 3, 0, WIDTH, WIDTH,
                0, HEIGHT, 0, HEIGHT / 16, HEIGHT, WIDTH * WIDTH, WIDTH * WIDTH * HEIGHT);
        return new RegionLightData(bounds);
    }

    private static RuntimeLightChangeBuffer applyRoofOpacity(RegionLightData data, int opacity) {
        return applyRoofOpacity(data, ROOF_MIN, ROOF_MAX, ROOF_MIN, ROOF_MAX, opacity);
    }

    private static RuntimeLightChangeBuffer applyRoofOpacity(RegionLightData data, int minX, int maxX, int minZ, int maxZ,
                                                             int opacity) {
        RuntimeLightChangeBuffer changes = new RuntimeLightChangeBuffer((maxX - minX + 1) * (maxZ - minZ + 1));
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) {
                int index = data.localIndex(x, ROOF_Y, z);
                data.opacity[index] = (byte) opacity;
                changes.addLight(index, LightMaterial.packLight(0, 0), LightMaterial.packLight(opacity, 0));
            }
        }
        return changes;
    }

    private static int sky(RegionLightData data, int x, int y, int z) {
        return data.skyLight[data.localIndex(x, y, z)] & 0xF;
    }
}
