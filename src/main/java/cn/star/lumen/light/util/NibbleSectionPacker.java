package cn.star.lumen.light.util;

import cn.star.lumen.light.region.RegionLightData;

import javax.annotation.Nullable;
import java.util.Arrays;

public final class NibbleSectionPacker {
    public interface PackSink<T> {
        T uniform(int lightLevel);

        T packed(byte[] data);
    }

    private static final PackSink<byte[]> BYTES_SINK = new PackSink<>() {
        @Override
        public byte[] uniform(int lightLevel) {
            if (lightLevel == 0) {
                return null;
            }
            byte[] packed = new byte[2048];
            byte fill = (byte) (lightLevel | (lightLevel << 4));
            Arrays.fill(packed, fill);
            return packed;
        }

        @Override
        public byte[] packed(byte[] data) {
            return data;
        }
    };

    private NibbleSectionPacker() {
    }

    public static byte[] packSectionBytes(RegionLightData data, byte[] source, int sectionWorldX, int sectionY, int sectionWorldZ) {
        return packSection(data, source, sectionWorldX, sectionY, sectionWorldZ, BYTES_SINK);
    }

    public static <T> T packSection(RegionLightData data, byte[] source, int sectionWorldX, int sectionY, int sectionWorldZ,
                                      PackSink<T> sink) {
        int width = data.bounds.widthBlocks();
        int area = data.bounds.area();

        int baseX = sectionWorldX - data.bounds.minBlockX();
        int baseY = (sectionY << 4) - data.bounds.minBuildY();
        int baseZ = sectionWorldZ - data.bounds.minBlockZ();

        int layer = baseY * area + baseZ * width + baseX;
        int uniformValue = source[layer] & 0xF;
        byte uniformByte = (byte) (uniformValue | (uniformValue << 4));
        int write = 0;

        for (int y = 0; y < 16; y++) {
            int row = layer;
            for (int z = 0; z < 16; z++) {
                byte b0 = (byte) ((source[row     ] & 0xF) | ((source[row +  1] & 0xF) << 4));
                byte b1 = (byte) ((source[row +  2] & 0xF) | ((source[row +  3] & 0xF) << 4));
                byte b2 = (byte) ((source[row +  4] & 0xF) | ((source[row +  5] & 0xF) << 4));
                byte b3 = (byte) ((source[row +  6] & 0xF) | ((source[row +  7] & 0xF) << 4));
                byte b4 = (byte) ((source[row +  8] & 0xF) | ((source[row +  9] & 0xF) << 4));
                byte b5 = (byte) ((source[row + 10] & 0xF) | ((source[row + 11] & 0xF) << 4));
                byte b6 = (byte) ((source[row + 12] & 0xF) | ((source[row + 13] & 0xF) << 4));
                byte b7 = (byte) ((source[row + 14] & 0xF) | ((source[row + 15] & 0xF) << 4));
                if (((b0 ^ uniformByte) | (b1 ^ uniformByte) | (b2 ^ uniformByte) | (b3 ^ uniformByte)
                        | (b4 ^ uniformByte) | (b5 ^ uniformByte) | (b6 ^ uniformByte) | (b7 ^ uniformByte)) == 0) {
                    row += width;
                    write += 8;
                    continue;
                }

                byte[] packed = new byte[2048];
                if (write > 0 && uniformByte != 0) {
                    Arrays.fill(packed, 0, write, uniformByte);
                }
                finishPacking(source, packed, width, area, layer, row, y, z, write, b0, b1, b2, b3, b4, b5, b6, b7);
                return sink.packed(packed);
            }

            layer += area;
        }

        return sink.uniform(uniformValue);
    }

    @Nullable
    public static <T> T packSectionIfChanged(RegionLightData data, byte[] source, int sectionWorldX, int sectionY, int sectionWorldZ,
                                               int existingUniformLevel, PackSink<T> sink) {
        int existingLevel = existingUniformLevel & 0xF;
        int width = data.bounds.widthBlocks();
        int area = data.bounds.area();

        int baseX = sectionWorldX - data.bounds.minBlockX();
        int baseY = (sectionY << 4) - data.bounds.minBuildY();
        int baseZ = sectionWorldZ - data.bounds.minBlockZ();

        int layer = baseY * area + baseZ * width + baseX;
        int uniformValue = source[layer] & 0xF;
        byte uniformByte = (byte) (uniformValue | (uniformValue << 4));
        int write = 0;

        for (int y = 0; y < 16; y++) {
            int row = layer;
            for (int z = 0; z < 16; z++) {
                byte b0 = (byte) ((source[row     ] & 0xF) | ((source[row +  1] & 0xF) << 4));
                byte b1 = (byte) ((source[row +  2] & 0xF) | ((source[row +  3] & 0xF) << 4));
                byte b2 = (byte) ((source[row +  4] & 0xF) | ((source[row +  5] & 0xF) << 4));
                byte b3 = (byte) ((source[row +  6] & 0xF) | ((source[row +  7] & 0xF) << 4));
                byte b4 = (byte) ((source[row +  8] & 0xF) | ((source[row +  9] & 0xF) << 4));
                byte b5 = (byte) ((source[row + 10] & 0xF) | ((source[row + 11] & 0xF) << 4));
                byte b6 = (byte) ((source[row + 12] & 0xF) | ((source[row + 13] & 0xF) << 4));
                byte b7 = (byte) ((source[row + 14] & 0xF) | ((source[row + 15] & 0xF) << 4));
                if (((b0 ^ uniformByte) | (b1 ^ uniformByte) | (b2 ^ uniformByte) | (b3 ^ uniformByte)
                        | (b4 ^ uniformByte) | (b5 ^ uniformByte) | (b6 ^ uniformByte) | (b7 ^ uniformByte)) == 0) {
                    row += width;
                    write += 8;
                    continue;
                }

                byte[] packed = new byte[2048];
                if (write > 0 && uniformByte != 0) {
                    Arrays.fill(packed, 0, write, uniformByte);
                }
                finishPacking(source, packed, width, area, layer, row, y, z, write, b0, b1, b2, b3, b4, b5, b6, b7);
                return sink.packed(packed);
            }

            layer += area;
        }

        return uniformValue == existingLevel ? null : sink.uniform(uniformValue);
    }

    @Nullable
    public static <T> T packSectionIfChanged(RegionLightData data, byte[] source, int sectionWorldX, int sectionY, int sectionWorldZ,
                                               @Nullable byte[] existingBytes, PackSink<T> sink) {
        if (existingBytes == null || existingBytes.length != 2048) {
            return packSection(data, source, sectionWorldX, sectionY, sectionWorldZ, sink);
        }

        int width = data.bounds.widthBlocks();
        int area = data.bounds.area();

        int baseX = sectionWorldX - data.bounds.minBlockX();
        int baseY = (sectionY << 4) - data.bounds.minBuildY();
        int baseZ = sectionWorldZ - data.bounds.minBlockZ();

        int layer = baseY * area + baseZ * width + baseX;
        int uniformValue = source[layer] & 0xF;
        byte uniformByte = (byte) (uniformValue | (uniformValue << 4));
        int write = 0;

        for (int y = 0; y < 16; y++) {
            int row = layer;
            for (int z = 0; z < 16; z++) {
                byte b0 = (byte) ((source[row     ] & 0xF) | ((source[row +  1] & 0xF) << 4));
                byte b1 = (byte) ((source[row +  2] & 0xF) | ((source[row +  3] & 0xF) << 4));
                byte b2 = (byte) ((source[row +  4] & 0xF) | ((source[row +  5] & 0xF) << 4));
                byte b3 = (byte) ((source[row +  6] & 0xF) | ((source[row +  7] & 0xF) << 4));
                byte b4 = (byte) ((source[row +  8] & 0xF) | ((source[row +  9] & 0xF) << 4));
                byte b5 = (byte) ((source[row + 10] & 0xF) | ((source[row + 11] & 0xF) << 4));
                byte b6 = (byte) ((source[row + 12] & 0xF) | ((source[row + 13] & 0xF) << 4));
                byte b7 = (byte) ((source[row + 14] & 0xF) | ((source[row + 15] & 0xF) << 4));
                if (((b0 ^ uniformByte) | (b1 ^ uniformByte) | (b2 ^ uniformByte) | (b3 ^ uniformByte)
                        | (b4 ^ uniformByte) | (b5 ^ uniformByte) | (b6 ^ uniformByte) | (b7 ^ uniformByte)) == 0) {
                    row += width;
                    write += 8;
                    continue;
                }

                if (!isRangeFilledWith(existingBytes, 0, write, uniformByte)) {
                    byte[] packed = new byte[2048];
                    if (write > 0 && uniformByte != 0) {
                        Arrays.fill(packed, 0, write, uniformByte);
                    }
                    finishPacking(source, packed, width, area, layer, row, y, z, write, b0, b1, b2, b3, b4, b5, b6, b7);
                    return sink.packed(packed);
                }

                if (!matchesRow(existingBytes, write, b0, b1, b2, b3, b4, b5, b6, b7)) {
                    byte[] packed = new byte[2048];
                    System.arraycopy(existingBytes, 0, packed, 0, write);
                    finishPacking(source, packed, width, area, layer, row, y, z, write, b0, b1, b2, b3, b4, b5, b6, b7);
                    return sink.packed(packed);
                }

                row += width;
                write += 8;

                for (z++; z < 16; z++) {
                    b0 = (byte) ((source[row     ] & 0xF) | ((source[row +  1] & 0xF) << 4));
                    b1 = (byte) ((source[row +  2] & 0xF) | ((source[row +  3] & 0xF) << 4));
                    b2 = (byte) ((source[row +  4] & 0xF) | ((source[row +  5] & 0xF) << 4));
                    b3 = (byte) ((source[row +  6] & 0xF) | ((source[row +  7] & 0xF) << 4));
                    b4 = (byte) ((source[row +  8] & 0xF) | ((source[row +  9] & 0xF) << 4));
                    b5 = (byte) ((source[row + 10] & 0xF) | ((source[row + 11] & 0xF) << 4));
                    b6 = (byte) ((source[row + 12] & 0xF) | ((source[row + 13] & 0xF) << 4));
                    b7 = (byte) ((source[row + 14] & 0xF) | ((source[row + 15] & 0xF) << 4));
                    if (!matchesRow(existingBytes, write, b0, b1, b2, b3, b4, b5, b6, b7)) {
                        byte[] packed = new byte[2048];
                        System.arraycopy(existingBytes, 0, packed, 0, write);
                        finishPacking(source, packed, width, area, layer, row, y, z, write, b0, b1, b2, b3, b4, b5, b6, b7);
                        return sink.packed(packed);
                    }
                    row += width;
                    write += 8;
                }

                for (y++, layer += area; y < 16; y++, layer += area) {
                    row = layer;
                    for (z = 0; z < 16; z++) {
                        b0 = (byte) ((source[row     ] & 0xF) | ((source[row +  1] & 0xF) << 4));
                        b1 = (byte) ((source[row +  2] & 0xF) | ((source[row +  3] & 0xF) << 4));
                        b2 = (byte) ((source[row +  4] & 0xF) | ((source[row +  5] & 0xF) << 4));
                        b3 = (byte) ((source[row +  6] & 0xF) | ((source[row +  7] & 0xF) << 4));
                        b4 = (byte) ((source[row +  8] & 0xF) | ((source[row +  9] & 0xF) << 4));
                        b5 = (byte) ((source[row + 10] & 0xF) | ((source[row + 11] & 0xF) << 4));
                        b6 = (byte) ((source[row + 12] & 0xF) | ((source[row + 13] & 0xF) << 4));
                        b7 = (byte) ((source[row + 14] & 0xF) | ((source[row + 15] & 0xF) << 4));
                        if (!matchesRow(existingBytes, write, b0, b1, b2, b3, b4, b5, b6, b7)) {
                            byte[] packed = new byte[2048];
                            System.arraycopy(existingBytes, 0, packed, 0, write);
                            finishPacking(source, packed, width, area, layer, row, y, z, write, b0, b1, b2, b3, b4, b5, b6, b7);
                            return sink.packed(packed);
                        }
                        row += width;
                        write += 8;
                    }
                }

                return null;
            }

            layer += area;
        }

        return isRangeFilledWith(existingBytes, 0, 2048, uniformByte) ? null : sink.uniform(uniformValue);
    }

    private static void finishPacking(byte[] source, byte[] packed, int width, int area,
                                      int layer, int row, int y, int z, int write,
                                      byte b0, byte b1, byte b2, byte b3,
                                      byte b4, byte b5, byte b6, byte b7) {
        packed[write    ] = b0;
        packed[write + 1] = b1;
        packed[write + 2] = b2;
        packed[write + 3] = b3;
        packed[write + 4] = b4;
        packed[write + 5] = b5;
        packed[write + 6] = b6;
        packed[write + 7] = b7;
        row += width;
        write += 8;

        for (z++; z < 16; z++) {
            packed[write    ] = (byte) ((source[row     ] & 0xF) | ((source[row +  1] & 0xF) << 4));
            packed[write + 1] = (byte) ((source[row +  2] & 0xF) | ((source[row +  3] & 0xF) << 4));
            packed[write + 2] = (byte) ((source[row +  4] & 0xF) | ((source[row +  5] & 0xF) << 4));
            packed[write + 3] = (byte) ((source[row +  6] & 0xF) | ((source[row +  7] & 0xF) << 4));
            packed[write + 4] = (byte) ((source[row +  8] & 0xF) | ((source[row +  9] & 0xF) << 4));
            packed[write + 5] = (byte) ((source[row + 10] & 0xF) | ((source[row + 11] & 0xF) << 4));
            packed[write + 6] = (byte) ((source[row + 12] & 0xF) | ((source[row + 13] & 0xF) << 4));
            packed[write + 7] = (byte) ((source[row + 14] & 0xF) | ((source[row + 15] & 0xF) << 4));
            row += width;
            write += 8;
        }

        for (y++, layer += area; y < 16; y++, layer += area) {
            row = layer;
            for (z = 0; z < 16; z++) {
                packed[write    ] = (byte) ((source[row     ] & 0xF) | ((source[row +  1] & 0xF) << 4));
                packed[write + 1] = (byte) ((source[row +  2] & 0xF) | ((source[row +  3] & 0xF) << 4));
                packed[write + 2] = (byte) ((source[row +  4] & 0xF) | ((source[row +  5] & 0xF) << 4));
                packed[write + 3] = (byte) ((source[row +  6] & 0xF) | ((source[row +  7] & 0xF) << 4));
                packed[write + 4] = (byte) ((source[row +  8] & 0xF) | ((source[row +  9] & 0xF) << 4));
                packed[write + 5] = (byte) ((source[row + 10] & 0xF) | ((source[row + 11] & 0xF) << 4));
                packed[write + 6] = (byte) ((source[row + 12] & 0xF) | ((source[row + 13] & 0xF) << 4));
                packed[write + 7] = (byte) ((source[row + 14] & 0xF) | ((source[row + 15] & 0xF) << 4));
                row += width;
                write += 8;
            }
        }
    }

    private static boolean matchesRow(byte[] existing, int write,
                                      byte b0, byte b1, byte b2, byte b3,
                                      byte b4, byte b5, byte b6, byte b7) {
        return (((existing[write    ] ^ b0)
                | (existing[write + 1] ^ b1)
                | (existing[write + 2] ^ b2)
                | (existing[write + 3] ^ b3)
                | (existing[write + 4] ^ b4)
                | (existing[write + 5] ^ b5)
                | (existing[write + 6] ^ b6)
                | (existing[write + 7] ^ b7)) == 0);
    }

    private static boolean isRangeFilledWith(byte[] existing, int from, int toExclusive, byte target) {
        for (int i = from; i < toExclusive; i++) {
            if (existing[i] != target) {
                return false;
            }
        }
        return true;
    }
}
