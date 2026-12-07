package cn.star.lumen.light.runtime;

import cn.star.lumen.light.engine.PublishedSectionLookup;
import cn.star.lumen.light.region.RegionBounds;
import net.minecraft.world.level.chunk.LightChunk;

import javax.annotation.Nullable;

public interface LumenLightPublisher {
    void lumen$publish(LumenRelightResult result, LightChunk expectedChunk);

    void lumen$publish(LumenRelightResult result, LightChunk expectedChunk, java.util.function.BooleanSupplier valid);

    java.util.concurrent.CompletableFuture<Void> lumen$publishTracked(LumenRelightResult result, LightChunk expectedChunk,
                                                                     java.util.function.BooleanSupplier valid);

    @Nullable
    default PublishedSectionLookup lumen$createRuntimePublishedLookup(RegionBounds bounds) {
        return null;
    }
}
