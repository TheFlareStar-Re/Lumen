package cn.star.lumen.light.runtime;

import net.minecraft.world.level.ChunkPos;

import java.util.List;

public record LumenRelightResult(ChunkPos chunkPos, List<LumenSectionData> sections) {
}
