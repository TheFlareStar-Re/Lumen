package cn.star.lumen.light.runtime;

import net.minecraft.world.level.chunk.ChunkAccess;

public record LumenChunkSnapshot(ChunkAccess chunk, boolean trustEdges) {
}
