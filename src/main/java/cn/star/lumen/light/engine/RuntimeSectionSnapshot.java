package cn.star.lumen.light.engine;

import cn.star.lumen.light.LightMaterial;
import cn.star.lumen.light.region.RegionLightData;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

final class RuntimeSectionSnapshot<T> {
    private final PalettedContainer<T> states;
    private final IdentityHashMap<T, Integer> materials;
    private final short[] dynamic;
    private final int uniform;

    private RuntimeSectionSnapshot(PalettedContainer<T> states, IdentityHashMap<T, Integer> materials,
                                   short[] dynamic, int uniform) {
        this.states = states;
        this.materials = materials;
        this.dynamic = dynamic;
        this.uniform = uniform;
    }

    static <T> RuntimeSectionSnapshot<T> capture(PalettedContainer<T> liveStates,
                                                ToIntFunction<T> staticMaterial,
                                                DynamicMaterial<T> dynamicMaterial) {
        cn.star.lumen.test.LumenBenchmarkSupport.count("lumen.runtime.snapshot.sections");
        UniformProbe<T> probe = new UniformProbe<>(staticMaterial);
        boolean globalPalette = liveStates.maybeHas(probe);
        if (!globalPalette && probe.uniform >= 0) {
            return new RuntimeSectionSnapshot<>(null, null, null, probe.uniform);
        }

        PalettedContainer<T> states = liveStates.copy();
        IdentityHashMap<T, Integer> materials = probe.materials;
        if (materials == null) {
            materials = new IdentityHashMap<>(globalPalette ? 32 : 8);
            if (probe.firstState != null) {
                materials.put(probe.firstState, probe.firstMaterial);
            }
        }
        int uniform = probe.uniform;
        boolean hasDynamic = probe.hasDynamic;
        if (globalPalette) {
            for (int index = 0; index < 4096; index++) {
                T state = states.get(index & 15, index >> 8, (index >> 4) & 15);
                Integer resolved = materials.get(state);
                if (resolved == null) {
                    int mat = staticMaterial.applyAsInt(state);
                    materials.put(state, mat);
                    if (mat < 0) {
                        hasDynamic = true;
                        uniform = -1;
                    } else if (uniform == Integer.MIN_VALUE) {
                        uniform = mat;
                    } else if (uniform != mat) {
                        uniform = -1;
                    }
                }
            }
            if (uniform >= 0) {
                return new RuntimeSectionSnapshot<>(null, null, null, uniform);
            }
        }

        short[] dynamic = null;
        if (hasDynamic) {
            dynamic = new short[4096];
            cn.star.lumen.test.LumenBenchmarkSupport.count("lumen.runtime.snapshot.dynamicBytes", 8192);
            for (int index = 0; index < 4096; index++) {
                T state = states.get(index & 15, index >> 8, (index >> 4) & 15);
                if (materials.get(state) == -1) {
                    dynamic[index] = (short) dynamicMaterial.material(state, index);
                }
            }
        }
        return new RuntimeSectionSnapshot<>(states, materials, dynamic, -1);
    }

    private static final class UniformProbe<T> implements Predicate<T> {
        private final ToIntFunction<T> staticMaterial;
        private T firstState;
        private int firstMaterial;
        private int uniform = Integer.MIN_VALUE;
        private boolean hasDynamic;
        private IdentityHashMap<T, Integer> materials;

        private UniformProbe(ToIntFunction<T> staticMaterial) {
            this.staticMaterial = staticMaterial;
        }

        @Override
        public boolean test(T state) {
            if (firstState == null) {
                firstState = state;
                firstMaterial = staticMaterial.applyAsInt(state);
                if (firstMaterial < 0) {
                    hasDynamic = true;
                    uniform = -1;
                } else {
                    uniform = firstMaterial;
                }
                return false;
            }
            if (state == firstState) {
                return false;
            }
            if (materials == null) {
                materials = new IdentityHashMap<>(8);
                materials.put(firstState, firstMaterial);
            }
            Integer existing = materials.get(state);
            if (existing == null) {
                int mat = staticMaterial.applyAsInt(state);
                materials.put(state, mat);
                if (mat < 0) {
                    hasDynamic = true;
                    uniform = -1;
                } else if (uniform != mat) {
                    uniform = -1;
                }
            }
            return false;
        }
    }

    @FunctionalInterface
    interface DynamicMaterial<T> {
        int material(T state, int index);
    }

    int uniform() {
        return uniform;
    }

    int material(int x, int y, int z) {
        if (uniform >= 0) {
            return uniform;
        }
        int material = materials.get(states.get(x, y, z));
        return material < 0 ? dynamic[(y << 8) | (z << 4) | x] & 0xFFFF : material;
    }

    void populate(RegionLightData data, int sectionX, int sectionY, int sectionZ) {
        int minDy = Math.max(0, data.bounds.minBuildY() - sectionY);
        int maxDy = Math.min(16, data.bounds.maxBuildY() - sectionY);
        if (minDy >= maxDy) {
            return;
        }
        if (uniform >= 0) {
            short mat = (short) uniform;
            byte op = LightMaterial.opacity(uniform);
            byte em = LightMaterial.emission(uniform);
            for (int dy = minDy; dy < maxDy; dy++) {
                int y = sectionY + dy;
                for (int dz = 0; dz < 16; dz++) {
                    int row = data.index(sectionX, y, sectionZ + dz);
                    Arrays.fill(data.materials, row, row + 16, mat);
                    Arrays.fill(data.opacity, row, row + 16, op);
                    Arrays.fill(data.emission, row, row + 16, em);
                }
            }
            return;
        }

        T lastState = null;
        int lastStaticMaterial = 0;
        short[] materialsOut = data.materials;
        byte[] opacityOut = data.opacity;
        byte[] emissionOut = data.emission;
        if (dynamic == null) {
            for (int dy = minDy; dy < maxDy; dy++) {
                int y = sectionY + dy;
                for (int dz = 0; dz < 16; dz++) {
                    int row = data.index(sectionX, y, sectionZ + dz);
                    for (int dx = 0; dx < 16; dx++) {
                        T state = states.get(dx, dy, dz);
                        int material;
                        if (state == lastState) {
                            material = lastStaticMaterial;
                        } else {
                            material = materials.get(state);
                            lastState = state;
                            lastStaticMaterial = material;
                        }
                        materialsOut[row + dx] = (short) material;
                        opacityOut[row + dx] = LightMaterial.opacity(material);
                        emissionOut[row + dx] = LightMaterial.emission(material);
                    }
                }
            }
            return;
        }

        for (int dy = minDy; dy < maxDy; dy++) {
            int y = sectionY + dy;
            int dyBase = dy << 8;
            for (int dz = 0; dz < 16; dz++) {
                int row = data.index(sectionX, y, sectionZ + dz);
                int dzBase = dyBase | (dz << 4);
                for (int dx = 0; dx < 16; dx++) {
                    T state = states.get(dx, dy, dz);
                    int staticMat;
                    if (state == lastState) {
                        staticMat = lastStaticMaterial;
                    } else {
                        staticMat = materials.get(state);
                        lastState = state;
                        lastStaticMaterial = staticMat;
                    }
                    int material = staticMat < 0 ? dynamic[dzBase | dx] & 0xFFFF : staticMat;
                    materialsOut[row + dx] = (short) material;
                    opacityOut[row + dx] = LightMaterial.opacity(material);
                    emissionOut[row + dx] = LightMaterial.emission(material);
                }
            }
        }
    }
}
