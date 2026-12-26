package cn.star.lumen.light.storage;

import net.minecraft.world.level.chunk.DataLayer;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class UniformDataLayerBytesTest {
    @Test
    void returnsSharedReadOnlyUniformArraysWithoutMutatingHomogenousDataLayer() {
        for (int level = 0; level < 16; level++) {
            byte expected = (byte) (level | (level << 4));
            byte[] bytes = UniformDataLayerBytes.forLevel(level);
            assertEquals(DataLayer.SIZE, bytes.length);
            for (byte b : bytes) {
                assertEquals(expected, b);
            }
        }
        assertSame(UniformDataLayerBytes.forLevel(15), UniformDataLayerBytes.forLevel(15));
    }

    @Test
    void compactsLoadedUniformLayersAndDetectsZeroBuffers() {
        byte[] allZero = new byte[DataLayer.SIZE];
        DataLayer loadedZero = new DataLayer(allZero);
        DataLayer compactedZero = UniformDataLayerBytes.compactIfUniform(loadedZero);
        assertTrue(compactedZero.isEmpty());
        assertTrue(compactedZero.isDefinitelyHomogenous());
        assertTrue(UniformDataLayerBytes.isAllZero(allZero));

        byte[] all15 = new byte[DataLayer.SIZE];
        Arrays.fill(all15, (byte) 0xFF);
        DataLayer loaded15 = new DataLayer(all15);
        DataLayer compacted15 = UniformDataLayerBytes.compactIfUniform(loaded15);
        assertTrue(compacted15.isDefinitelyHomogenous());
        assertTrue(compacted15.isDefinitelyFilledWith(15));
        assertFalse(UniformDataLayerBytes.isAllZero(all15));

        byte[] mixed = all15.clone();
        mixed[1024] = (byte) 0xAF;
        DataLayer loadedMixed = new DataLayer(mixed);
        assertSame(loadedMixed, UniformDataLayerBytes.compactIfUniform(loadedMixed));
        assertFalse(UniformDataLayerBytes.isAllZero(mixed));
    }

    @Test
    void sharedUniformDataLayerIsSingletonImmutableAndIsolatesCopyAndGetData() {
        for (int level = 0; level < 16; level++) {
            SharedUniformDataLayer singleton = SharedUniformDataLayer.of(level);
            assertSame(singleton, SharedUniformDataLayer.of(level));
            assertSame(singleton, UniformDataLayerBytes.sharedLayer(level));
            assertSame(singleton, UniformDataLayerBytes.compactIfUniform(singleton));
            assertSame(singleton, UniformDataLayerBytes.compactIfUniform(new DataLayer(level)));

            assertTrue(singleton.isDefinitelyHomogenous());
            assertTrue(singleton.isDefinitelyFilledWith(level));
            assertEquals(level == 0, singleton.isEmpty());
            assertEquals(level, singleton.get(0, 0, 0));
            assertEquals(level, singleton.get(15, 15, 15));

            assertThrows(UnsupportedOperationException.class, () -> singleton.set(1, 2, 3, 5));
            assertThrows(UnsupportedOperationException.class, () -> singleton.fill(5));

            DataLayer mutableCopy = singleton.copy();
            assertNotSame(singleton, mutableCopy);
            assertFalse(mutableCopy instanceof SharedUniformDataLayer);
            int nextLevel = (level + 1) & 0xF;
            mutableCopy.set(3, 4, 5, nextLevel);
            assertEquals(nextLevel, mutableCopy.get(3, 4, 5));
            assertEquals(level, singleton.get(3, 4, 5));

            byte[] dataCopy = singleton.getData();
            byte expected = (byte) (level | (level << 4));
            assertEquals(DataLayer.SIZE, dataCopy.length);
            assertEquals(expected, dataCopy[0]);
            assertNotSame(UniformDataLayerBytes.forLevel(level), dataCopy);
            dataCopy[0] = (byte) ~expected;
            assertEquals(expected, UniformDataLayerBytes.forLevel(level)[0]);
            assertEquals(expected, singleton.getData()[0]);
        }

        byte[] all15 = new byte[DataLayer.SIZE];
        Arrays.fill(all15, (byte) 0xFF);
        assertSame(SharedUniformDataLayer.of(15), UniformDataLayerBytes.compactIfUniform(new DataLayer(all15)));
        assertSame(SharedUniformDataLayer.of(0), UniformDataLayerBytes.compactIfUniform(new DataLayer(new byte[DataLayer.SIZE])));
    }
}
