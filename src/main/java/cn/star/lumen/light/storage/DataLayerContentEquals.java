package cn.star.lumen.light.storage;

import net.minecraft.world.level.chunk.DataLayer;

import javax.annotation.Nullable;
import java.util.Arrays;

public final class DataLayerContentEquals {
    private DataLayerContentEquals() {
    }

    public static boolean equalsContent(@Nullable DataLayer a, @Nullable DataLayer b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        boolean aHomogenous = a.isDefinitelyHomogenous();
        boolean bHomogenous = b.isDefinitelyHomogenous();
        if (aHomogenous && bHomogenous) {
            return a.get(0, 0, 0) == b.get(0, 0, 0);
        }
        if (aHomogenous) {
            return isBytesFilledWith(b.getData(), a.get(0, 0, 0));
        }
        if (bHomogenous) {
            return isBytesFilledWith(a.getData(), b.get(0, 0, 0));
        }
        return Arrays.equals(a.getData(), b.getData());
    }

    public static boolean isAllZero(@Nullable DataLayer layer) {
        return isAllLevel(layer, 0);
    }

    public static boolean isAllLevel(@Nullable DataLayer layer, int level) {
        int expected = level & 0xF;
        if (layer == null) {
            return expected == 0;
        }
        if (layer.isDefinitelyHomogenous()) {
            return layer.get(0, 0, 0) == expected;
        }
        return isBytesFilledWith(layer.getData(), expected);
    }

    private static boolean isBytesFilledWith(byte[] bytes, int nibbleValue) {
        int nibble = nibbleValue & 0xF;
        byte target = (byte) (nibble | (nibble << 4));
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] != target) {
                return false;
            }
        }
        return true;
    }
}
