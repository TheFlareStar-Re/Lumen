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
}
