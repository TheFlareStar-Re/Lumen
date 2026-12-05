package cn.star.lumen.compat;

import cn.star.lumen.compat.sable.SableCompat;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LightChunkGetter;
import cn.star.lumen.platform.LumenPlatform;

public final class LumenCompat {
    public static final String SABLE_MOD_ID = "sable";

    private static volatile Boolean sableLoaded;

    private LumenCompat() {
    }

    public static boolean isSableLoaded() {
        Boolean cached = sableLoaded;
        if (cached == null) {
            cached = LumenPlatform.isModLoaded(SABLE_MOD_ID);
            sableLoaded = cached;
        }
        return cached;
    }

    public static boolean isSablePlotChunk(LightChunkGetter getter, ChunkPos chunkPos) {
        Level level = levelFromGetter(getter);
        return level != null && isSablePlotChunk(level, chunkPos.x, chunkPos.z);
    }

    public static boolean isSablePlotChunk(LightChunkGetter getter, int chunkX, int chunkZ) {
        Level level = levelFromGetter(getter);
        return level != null && isSablePlotChunk(level, chunkX, chunkZ);
    }

    public static boolean isSablePlotChunk(Level level, int chunkX, int chunkZ) {
        return isSableLoaded() && SableCompat.isSablePlotChunk(level, chunkX, chunkZ);
    }

    private static Level levelFromGetter(LightChunkGetter getter) {
        if (getter instanceof ServerChunkCache serverChunkCache) {
            return serverChunkCache.getLevel();
        }
        return null;
    }
}
