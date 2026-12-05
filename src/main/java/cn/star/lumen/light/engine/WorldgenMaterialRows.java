package cn.star.lumen.light.engine;

import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.region.RegionLightData;
import cn.star.lumen.test.LumenBenchmarkSupport;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.function.Predicate;

final class WorldgenMaterialRows<T> {
    private final T[] row;
    private final Entry[] entries = new Entry[256];

    WorldgenMaterialRows(T[] row) {
        this.row = row;
    }

    void populate(PalettedContainer<T> states, int x, int z, int minY, int endY, RegionLightData data,
                  Predicate<T> dynamic, Resolver<T> resolver) {
        T first = states.get(0, minY & 15, 0);
        if (!dynamic.test(first) && !states.maybeHas(state -> state != first)) {
            int material = resolver.material(first, x, minY, z);
            for (int y = minY; y < endY; y++) {
                for (int dz = 0; dz < 16; dz++) {
                    RuntimeRegionSnapshot.fillRow(data, data.index(x, y, z + dz), material);
                }
            }
            LumenBenchmarkSupport.count("lumen.worldgen.extract.uniformSections");
            return;
        }

        int reused = 0;
        for (int y = minY; y < endY; y++) {
            for (int dz = 0; dz < 16; dz++) {
                for (int dx = 0; dx < 16; dx++) {
                    row[dx] = states.get(dx, y & 15, dz);
                }
                // 取样只选槽位；复用前逐格核对当前状态身份。
                int hash = System.identityHashCode(row[0]) * 31 + System.identityHashCode(row[5]);
                hash = 31 * hash + System.identityHashCode(row[10]);
                hash = 31 * hash + System.identityHashCode(row[15]);
                int slot = (hash ^ (hash >>> 16)) & (entries.length - 1);
                Entry entry = entries[slot];
                int offset = data.index(x, y, z + dz);
                if (entry != null && entry.matches(row)) {
                    System.arraycopy(entry.materials, 0, data.materials, offset, 16);
                    System.arraycopy(entry.opacity, 0, data.opacity, offset, 16);
                    System.arraycopy(entry.emission, 0, data.emission, offset, 16);
                    reused++;
                    continue;
                }
                boolean cacheable = true;
                for (int dx = 0; dx < 16; dx++) {
                    T state = row[dx];
                    int material = resolver.material(state, x + dx, y, z + dz);
                    data.materials[offset + dx] = (short) material;
                    data.opacity[offset + dx] = LightMaterial.opacity(material);
                    data.emission[offset + dx] = LightMaterial.emission(material);
                    cacheable = cacheable && !dynamic.test(state);
                }
                if (cacheable) {
                    if (entry == null) entries[slot] = entry = new Entry();
                    System.arraycopy(row, 0, entry.states, 0, 16);
                    System.arraycopy(data.materials, offset, entry.materials, 0, 16);
                    System.arraycopy(data.opacity, offset, entry.opacity, 0, 16);
                    System.arraycopy(data.emission, offset, entry.emission, 0, 16);
                }
            }
        }
        LumenBenchmarkSupport.count("lumen.worldgen.extract.reusedStaticRows", reused);
    }

    private static final class Entry {
        final Object[] states = new Object[16];
        final short[] materials = new short[16];
        final byte[] opacity = new byte[16];
        final byte[] emission = new byte[16];

        boolean matches(Object[] current) {
            for (int i = 0; i < 16; i++) {
                if (current[i] != states[i]) return false;
            }
            return true;
        }
    }

    @FunctionalInterface
    interface Resolver<T> {
        int material(T state, int x, int y, int z);
    }
}
