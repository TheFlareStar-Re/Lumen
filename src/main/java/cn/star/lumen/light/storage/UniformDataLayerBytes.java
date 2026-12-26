package cn.star.lumen.light.storage;

import net.minecraft.world.level.chunk.DataLayer;

import javax.annotation.Nullable;
import java.util.Arrays;

public final class UniformDataLayerBytes {
    private static final byte[][] UNIFORM = new byte[16][DataLayer.SIZE];

    static {
        for (int level = 0; level < 16; level++) {
            byte packed = (byte) (level | (level << 4));
            Arrays.fill(UNIFORM[level], packed);
        }
    }

    private UniformDataLayerBytes() {
    }

    public static byte[] forLevel(int level) {
        return UNIFORM[level & 0xF];
    }

    public static DataLayer sharedLayer(int level) {
        return SharedUniformDataLayer.of(level);
    }

    @Nullable
    public static DataLayer compactIfUniform(@Nullable DataLayer layer) {
        if (layer == null || layer instanceof SharedUniformDataLayer) {
            return layer;
        }
        if (layer.isDefinitelyHomogenous()) {
            return sharedLayer(layer.get(0, 0, 0));
        }
        byte[] bytes = layer.getData();
        if (bytes.length != DataLayer.SIZE) {
            return layer;
        }
        byte first = bytes[0];
        int low = first & 0xF;
        if (((first >>> 4) & 0xF) != low) {
            return layer;
        }
        for (int i = 1; i < DataLayer.SIZE; i++) {
            if (bytes[i] != first) {
                return layer;
            }
        }
        return sharedLayer(low);
    }

    public static boolean isAllZero(@Nullable byte[] bytes) {
        if (bytes == null || bytes.length != DataLayer.SIZE) {
            return false;
        }
        for (int i = 0; i < DataLayer.SIZE; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
