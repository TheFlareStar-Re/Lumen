package cn.star.lumen.light.storage;

import net.minecraft.world.level.chunk.DataLayer;

/**
 * 预构造的 16 个不可变均一光照层单例，避免重复分配 2048B 数组与包装对象。
 */
public final class SharedUniformDataLayer extends DataLayer {
    private static final SharedUniformDataLayer[] INSTANCES = new SharedUniformDataLayer[16];

    static {
        for (int i = 0; i < 16; i++) {
            INSTANCES[i] = new SharedUniformDataLayer(i);
        }
    }

    private final int level;

    private SharedUniformDataLayer(int level) {
        super(level & 0xF);
        this.level = level & 0xF;
    }

    public static SharedUniformDataLayer of(int level) {
        return INSTANCES[level & 0xF];
    }

    @Override
    public int get(int x, int y, int z) {
        return this.level;
    }

    @Override
    public boolean isDefinitelyHomogenous() {
        return true;
    }

    @Override
    public boolean isDefinitelyFilledWith(int value) {
        return this.level == value;
    }

    @Override
    public boolean isEmpty() {
        return this.level == 0;
    }

    @Override
    public DataLayer copy() {
        return new DataLayer(this.level);
    }

    @Override
    public byte[] getData() {
        // 返回独立副本，防止外部模组误改共享只读数组。
        return UniformDataLayerBytes.forLevel(this.level).clone();
    }

    @Override
    public void set(int x, int y, int z, int value) {
        throw new UnsupportedOperationException("SharedUniformDataLayer is immutable");
    }

    @Override
    public void fill(int value) {
        throw new UnsupportedOperationException("SharedUniformDataLayer is immutable");
    }
}
