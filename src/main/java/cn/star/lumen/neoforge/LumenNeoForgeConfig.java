package cn.star.lumen.neoforge;

import cn.star.lumen.config.LumenConfig;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.common.ModConfigSpec;

final class LumenNeoForgeConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    private static final ModConfigSpec.BooleanValue ENABLED = BUILDER.define("enabled", true);
    private static final ModConfigSpec.IntValue REGION_CHUNKS = BUILDER.defineInRange("regionChunks", 1, 1, 16);
    private static final ModConfigSpec.IntValue HALO_CHUNKS = BUILDER.defineInRange("haloChunks", 0, 0, 2);
    private static final ModConfigSpec.IntValue MAX_BATCH_CHUNKS = BUILDER.defineInRange("maxBatchChunks", 64, 1, 512);
    private static final ModConfigSpec.IntValue MAX_CACHED_REGIONS = BUILDER.defineInRange("maxCachedRegions", 128, 1, 4096);
    private static final ModConfigSpec.IntValue CACHE_BUDGET_MB = BUILDER
            .comment("Maximum runtime lighting region cache memory budget in MiB.")
            .defineInRange("cacheBudgetMB", 32, 1, 4096);
    private static final ModConfigSpec.IntValue REGION_IDLE_TIMEOUT_SECONDS = BUILDER
            .comment("Seconds before idle cached lighting regions are evicted (0 disables idle eviction).")
            .defineInRange("regionIdleTimeoutSeconds", 20, 0, 3600);
    private static final ModConfigSpec.BooleanValue ENABLE_WORLDGEN = BUILDER.define("enableWorldgen", true);
    private static final ModConfigSpec.BooleanValue ENABLE_RUNTIME = BUILDER.define("enableRuntime", true);
    private static final ModConfigSpec.BooleanValue ENABLE_SKY = BUILDER.define("enableSky", true);
    private static final ModConfigSpec.BooleanValue ENABLE_BLOCK = BUILDER.define("enableBlock", true);
    private static final ModConfigSpec.BooleanValue VERBOSE_LOGGING = BUILDER.define("verboseLogging", false);
    private static final ModConfigSpec.BooleanValue DEBUG = BUILDER.define("debug", false);
    private static final ModConfigSpec.LongValue PUBLISH_COALESCE_NANOS = BUILDER
            .comment("Publish coalesce window in nanoseconds before draining light tasks.")
            .defineInRange("publishCoalesceNanos", 5_000_000L, 0L, 50_000_000L);
    private static final ModConfigSpec.IntValue PUBLISH_FLUSH_THRESHOLD = BUILDER
            .comment("Pending publish task count threshold that triggers an immediate drain.")
            .defineInRange("publishFlushThreshold", 32, 1, 1000);
    private static final ModConfigSpec.BooleanValue INCREMENTAL_SECTION_SWAP = BUILDER
            .comment("Use incremental section map sync instead of cloning the full light map on swap.")
            .define("incrementalSectionSwap", true);

    private static final ModConfigSpec SPEC = BUILDER.build();

    private LumenNeoForgeConfig() {
    }

    static void register(IEventBus modEventBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.SERVER, SPEC);
        modEventBus.addListener(LumenNeoForgeConfig::onConfig);
    }

    private static void onConfig(ModConfigEvent event) {
        if (event.getConfig().getSpec() == SPEC
                && (event instanceof ModConfigEvent.Loading || event instanceof ModConfigEvent.Reloading)) {
            sync();
        }
    }

    private static void sync() {
        LumenConfig.apply(
                ENABLED.getAsBoolean(),
                REGION_CHUNKS.getAsInt(),
                HALO_CHUNKS.getAsInt(),
                MAX_BATCH_CHUNKS.getAsInt(),
                MAX_CACHED_REGIONS.getAsInt(),
                CACHE_BUDGET_MB.getAsInt(),
                REGION_IDLE_TIMEOUT_SECONDS.getAsInt(),
                ENABLE_WORLDGEN.getAsBoolean(),
                ENABLE_RUNTIME.getAsBoolean(),
                ENABLE_SKY.getAsBoolean(),
                ENABLE_BLOCK.getAsBoolean(),
                VERBOSE_LOGGING.getAsBoolean(),
                DEBUG.getAsBoolean(),
                PUBLISH_COALESCE_NANOS.getAsLong(),
                PUBLISH_FLUSH_THRESHOLD.getAsInt(),
                INCREMENTAL_SECTION_SWAP.getAsBoolean()
        );
    }
}
