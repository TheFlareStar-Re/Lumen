package cn.star.lumen.light.util;

import cn.star.lumen.light.engine.LumenPublishEngine;
import cn.star.lumen.light.engine.PublishedSectionLookup;
import cn.star.lumen.light.region.RegionBounds;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.light.runtime.LumenRelightResult;
import com.sun.management.ThreadMXBean;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NibblePackerTest {
    @Test
    void returnsNullBytesAndEmptyDataLayerForAllZeroSection() {
        RegionLightData data = new RegionLightData(singleSectionBounds());

        byte[] packed = NibbleSectionPacker.packSectionBytes(data, data.blockLight, 0, 0, 0);
        DataLayer layer = NibblePacker.packSection(data, data.blockLight, 0, 0, 0);

        assertNull(packed);
        assertTrue(layer.isEmpty());
        assertTrue(layer.isDefinitelyHomogenous());
        assertTrue(layer.isDefinitelyFilledWith(0));
    }

    @Test
    void returnsHomogenousUniformDataLayerWithoutBackingArrayForAll15AndUniformSections() {
        RegionLightData data = new RegionLightData(singleSectionBounds());
        Arrays.fill(data.skyLight, (byte) 15);

        DataLayer layer = NibblePacker.packSection(data, data.skyLight, 0, 0, 0);
        byte[] packedBytes = NibbleSectionPacker.packSectionBytes(data, data.skyLight, 0, 0, 0);

        assertFalse(layer.isEmpty());
        assertTrue(layer.isDefinitelyHomogenous());
        assertTrue(layer.isDefinitelyFilledWith(15));
        assertNotNull(packedBytes);
        assertEquals(2048, packedBytes.length);
        for (byte b : packedBytes) {
            assertEquals((byte) 0xFF, b);
        }

        DataLayer copy = layer.copy();
        assertTrue(copy.isDefinitelyHomogenous());
        assertTrue(copy.isDefinitelyFilledWith(15));
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals(15, layer.get(x, y, z));
                    assertEquals(15, copy.get(x, y, z));
                }
            }
        }
        assertTrue(layer.isDefinitelyHomogenous());

        Arrays.fill(data.blockLight, (byte) 7);
        DataLayer uniform7 = NibblePacker.packSection(data, data.blockLight, 0, 0, 0);
        assertTrue(uniform7.isDefinitelyHomogenous());
        assertTrue(uniform7.isDefinitelyFilledWith(7));
        assertEquals(7, uniform7.get(5, 9, 13));
    }

    @Test
    void backfillsUniformPrefixWhenDifferenceAppearsLate() {
        RegionLightData data = new RegionLightData(singleSectionBounds());
        Arrays.fill(data.skyLight, (byte) 15);
        data.skyLight[data.localIndex(14, 15, 15)] = 9;
        data.skyLight[data.localIndex(15, 15, 15)] = 4;

        DataLayer layer = NibblePacker.packSection(data, data.skyLight, 0, 0, 0);

        assertFalse(layer.isDefinitelyHomogenous());
        assertFalse(layer.isEmpty());
        assertEquals(15, layer.get(0, 0, 0));
        assertEquals(15, layer.get(13, 15, 15));
        assertEquals(9, layer.get(14, 15, 15));
        assertEquals(4, layer.get(15, 15, 15));

        byte[] raw = layer.getData();
        for (int i = 0; i < 2047; i++) {
            assertEquals((byte) 0xFF, raw[i]);
        }
        assertEquals((byte) 0x49, raw[2047]);
    }

    @Test
    void packsSparseAndLateValuesIntoExpectedNibbles() {
        RegionLightData data = new RegionLightData(singleSectionBounds());
        data.blockLight[data.localIndex(0, 0, 0)] = 1;
        data.blockLight[data.localIndex(1, 0, 0)] = 2;
        data.blockLight[data.localIndex(14, 15, 15)] = 3;
        data.blockLight[data.localIndex(15, 15, 15)] = 4;

        byte[] packed = NibbleSectionPacker.packSectionBytes(data, data.blockLight, 0, 0, 0);

        assertNotNull(packed);
        assertEquals((byte) 0x21, packed[0]);
        assertEquals((byte) 0x43, packed[2047]);
        byte[] expected = new byte[2048];
        expected[0] = 0x21;
        expected[2047] = 0x43;
        assertArrayEquals(expected, packed);
    }

    @Test
    void uniformSkyPackingAllocationBenchmarkShowsMajorReduction() {
        ThreadMXBean bean = assertInstanceOf(ThreadMXBean.class, ManagementFactory.getThreadMXBean());
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);

        RegionLightData uniform15 = new RegionLightData(singleSectionBounds());
        Arrays.fill(uniform15.skyLight, (byte) 15);
        RegionLightData uniform0 = new RegionLightData(singleSectionBounds());
        RegionLightData mixed = new RegionLightData(singleSectionBounds());
        Arrays.fill(mixed.skyLight, (byte) 15);
        mixed.skyLight[mixed.localIndex(8, 8, 8)] = 12;

        // 模拟主世界 24 段天空光（14 段全 15 + 6 段全 0 + 4 段混合）
        RegionLightData[] sections = new RegionLightData[24];
        for (int i = 0; i < 24; i++) {
            if (i < 6) {
                sections[i] = uniform0;
            } else if (i < 10) {
                sections[i] = mixed;
            } else {
                sections[i] = uniform15;
            }
        }

        int warmup = 100;
        int iterations = 500;
        int blackhole = 0;
        for (int i = 0; i < warmup; i++) {
            blackhole ^= runLegacyPack(sections);
            blackhole ^= runNewPack(sections);
        }

        long tid = Thread.currentThread().getId();
        long start = bean.getThreadAllocatedBytes(tid);
        for (int i = 0; i < iterations; i++) {
            blackhole ^= runLegacyPack(sections);
        }
        long legacyBytes = bean.getThreadAllocatedBytes(tid) - start;

        start = bean.getThreadAllocatedBytes(tid);
        for (int i = 0; i < iterations; i++) {
            blackhole ^= runNewPack(sections);
        }
        long newBytes = bean.getThreadAllocatedBytes(tid) - start;

        assertNotEquals(Integer.MIN_VALUE, blackhole);
        double reduction = 100.0 * (legacyBytes - newBytes) / Math.max(1L, legacyBytes);
        System.out.printf("NibblePacker Benchmark (24 sections x %d): legacy=%d bytes, new=%d bytes (reduction=%.2f%%)%n",
                iterations, legacyBytes, newBytes, reduction);
        assertTrue(newBytes * 100L < legacyBytes * 35L,
                "Expected >= 65% allocation reduction, legacy=" + legacyBytes + ", new=" + newBytes);
    }

    @Test
    void packSectionIfChangedSkipsUnchangedMixedAndUniformSectionsWithoutMutatingOrSharingBuffers() {
        RegionLightData data = new RegionLightData(singleSectionBounds());

        DataLayer existing0 = new DataLayer();
        assertNull(NibblePacker.packSectionIfChanged(data, data.blockLight, 0, 0, 0, existing0));
        assertTrue(existing0.isDefinitelyHomogenous());

        Arrays.fill(data.skyLight, (byte) 15);
        DataLayer existing15 = new DataLayer(15);
        assertNull(NibblePacker.packSectionIfChanged(data, data.skyLight, 0, 0, 0, existing15));
        assertTrue(existing15.isDefinitelyHomogenous());

        byte[] unpacked15 = new byte[2048];
        Arrays.fill(unpacked15, (byte) 0xFF);
        assertNull(NibblePacker.packSectionIfChanged(data, data.skyLight, 0, 0, 0, new DataLayer(unpacked15)));

        data.skyLight[data.localIndex(1, 0, 0)] = 10;
        data.skyLight[data.localIndex(7, 8, 9)] = 6;
        data.skyLight[data.localIndex(15, 15, 15)] = 4;
        DataLayer baselineMixed = NibblePacker.packSection(data, data.skyLight, 0, 0, 0);
        byte[] baselineBytes = baselineMixed.getData();

        assertNull(NibblePacker.packSectionIfChanged(data, data.skyLight, 0, 0, 0, baselineMixed));

        // 测试前缀/中段/尾端最后一个 nibble 差异均能精准捕获并生成独立 byte[]
        int[][] mutations = {
                {0, 0, 0, 14},
                {8, 8, 9, 11},
                {15, 15, 15, 3}
        };
        for (int[] mutation : mutations) {
            RegionLightData mutated = new RegionLightData(singleSectionBounds());
            System.arraycopy(data.skyLight, 0, mutated.skyLight, 0, data.skyLight.length);
            mutated.skyLight[mutated.localIndex(mutation[0], mutation[1], mutation[2])] = (byte) mutation[3];

            DataLayer expected = NibblePacker.packSection(mutated, mutated.skyLight, 0, 0, 0);
            DataLayer actual = NibblePacker.packSectionIfChanged(mutated, mutated.skyLight, 0, 0, 0, baselineMixed);
            assertNotNull(actual);
            assertArrayEquals(expected.getData(), actual.getData());
            assertNotSame(baselineBytes, actual.getData());
        }

        // 均匀段 -> 混合段，混合段 -> 均匀段，均匀 15 -> 均匀 0
        DataLayer fromUniform15ToMixed = NibblePacker.packSectionIfChanged(data, data.skyLight, 0, 0, 0, existing15);
        assertNotNull(fromUniform15ToMixed);
        assertArrayEquals(baselineBytes, fromUniform15ToMixed.getData());

        RegionLightData backTo15 = new RegionLightData(singleSectionBounds());
        Arrays.fill(backTo15.skyLight, (byte) 15);
        DataLayer mixedToUniform15 = NibblePacker.packSectionIfChanged(backTo15, backTo15.skyLight, 0, 0, 0, baselineMixed);
        assertNotNull(mixedToUniform15);
        assertTrue(mixedToUniform15.isDefinitelyHomogenous());
        assertTrue(mixedToUniform15.isDefinitelyFilledWith(15));

        RegionLightData zeroData = new RegionLightData(singleSectionBounds());
        DataLayer uniform15To0 = NibblePacker.packSectionIfChanged(zeroData, zeroData.skyLight, 0, 0, 0, existing15);
        assertNotNull(uniform15To0);
        assertTrue(uniform15To0.isEmpty());
    }

    @Test
    void publishRegionPrePackComparisonBenchmarkEliminatesUnchangedMixedAllocations() {
        ThreadMXBean bean = assertInstanceOf(ThreadMXBean.class, ManagementFactory.getThreadMXBean());
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);

        int sectionsY = 24;
        int height = sectionsY * 16;
        RegionBounds bounds = new RegionBounds(0, 0, 1, 0, 16, 16, 0, height, 0, sectionsY, height, 256, 256 * height);
        RegionLightData data = new RegionLightData(bounds);

        // 模拟运行期 24 个 section：10 段全15天空光，8 段全0，6 段混合光（其中 5 段未变，1 段变化）
        for (int s = 14; s < 24; s++) {
            int start = (s << 4) * 256;
            Arrays.fill(data.skyLight, start, start + 4096, (byte) 15);
        }
        for (int s = 8; s < 14; s++) {
            int baseY = s << 4;
            int start = baseY * 256;
            Arrays.fill(data.skyLight, start, start + 4096, (byte) 15);
            data.skyLight[data.localIndex(4, baseY + 5, 6)] = 10;
            data.skyLight[data.localIndex(12, baseY + 11, 9)] = 7;
            if (s == 10) {
                data.blockLight[data.localIndex(8, baseY + 8, 8)] = 14;
            }
        }
        data.markCoreBlockSectionsDirty();
        data.markCoreSkySectionsDirty();

        LumenPublishEngine engine = new LumenPublishEngine();
        DataLayer[] publishedSky = new DataLayer[sectionsY];
        DataLayer[] publishedBlock = new DataLayer[sectionsY];
        for (int s = 0; s < sectionsY; s++) {
            publishedSky[s] = NibblePacker.packSection(data, data.skyLight, 0, s, 0);
            publishedBlock[s] = NibblePacker.packSection(data, data.blockLight, 0, s, 0);
        }
        // 仅改动第 9 层混合天空光段中的 1 格
        data.skyLight[data.localIndex(6, (9 << 4) + 3, 2)] = 3;

        PublishedSectionLookup lookup = (layer, sectionPosLong) -> {
            int sy = SectionPos.y(sectionPosLong);
            return layer == LightLayer.SKY ? publishedSky[sy] : publishedBlock[sy];
        };

        int warmup = 100;
        int iterations = 500;
        int blackhole = 0;
        for (int i = 0; i < warmup; i++) {
            blackhole ^= countSections(engine.publishRegion(data));
            blackhole ^= countSections(engine.publishRegion(data, lookup));
        }

        long tid = Thread.currentThread().getId();
        long start = bean.getThreadAllocatedBytes(tid);
        for (int i = 0; i < iterations; i++) {
            blackhole ^= countSections(engine.publishRegion(data));
        }
        long legacyBytes = bean.getThreadAllocatedBytes(tid) - start;

        start = bean.getThreadAllocatedBytes(tid);
        for (int i = 0; i < iterations; i++) {
            blackhole ^= countSections(engine.publishRegion(data, lookup));
        }
        long newBytes = bean.getThreadAllocatedBytes(tid) - start;

        assertNotEquals(Integer.MIN_VALUE, blackhole);
        double reduction = 100.0 * (legacyBytes - newBytes) / Math.max(1L, legacyBytes);
        System.out.printf("LumenPublishEngine Pre-Pack Benchmark (full-relight 24x2 sections x %d): legacy=%d bytes, new=%d bytes (reduction=%.2f%%)%n",
                iterations, legacyBytes, newBytes, reduction);
        assertTrue(newBytes * 100L < legacyBytes * 25L,
                "Expected >= 75% allocation reduction, legacy=" + legacyBytes + ", new=" + newBytes);
    }

    private static int countSections(List<LumenRelightResult> results) {
        int total = 0;
        for (LumenRelightResult result : results) {
            total += result.sections().size();
        }
        return total;
    }

    private static int runLegacyPack(RegionLightData[] sections) {
        int sum = 0;
        for (RegionLightData section : sections) {
            byte[] bytes = NibbleSectionPacker.packSectionBytes(section, section.skyLight, 0, 0, 0);
            DataLayer layer = bytes == null ? new DataLayer() : new DataLayer(bytes);
            sum += layer.get(0, 0, 0);
        }
        return sum;
    }

    private static int runNewPack(RegionLightData[] sections) {
        int sum = 0;
        for (RegionLightData section : sections) {
            DataLayer layer = NibblePacker.packSection(section, section.skyLight, 0, 0, 0);
            sum += layer.get(0, 0, 0);
        }
        return sum;
    }

    private static RegionBounds singleSectionBounds() {
        return new RegionBounds(0, 0, 1, 0, 16, 16,
                0, 16, 0, 1, 16, 256, 4096);
    }
}
