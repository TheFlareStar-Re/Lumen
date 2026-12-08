package cn.star.lumen.forge;

import cn.star.lumen.config.LumenConfig;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

final class LumenForgeConfig {
    private static final ForgeConfigSpec.Builder BUILDER = new ForgeConfigSpec.Builder();

    private static final ForgeConfigSpec.BooleanValue ENABLED = BUILDER.define("enabled", true);
    private static final ForgeConfigSpec.IntValue REGION_CHUNKS = BUILDER.defineInRange("regionChunks", 1, 1, 16);
    private static final ForgeConfigSpec.IntValue HALO_CHUNKS = BUILDER.defineInRange("haloChunks", 0, 0, 2);
    private static final ForgeConfigSpec.IntValue MAX_BATCH_CHUNKS = BUILDER.defineInRange("maxBatchChunks", 64, 1, 512);
    private static final ForgeConfigSpec.IntValue MAX_CACHED_REGIONS = BUILDER.defineInRange("maxCachedRegions", 128, 1, 4096);
    private static final ForgeConfigSpec.IntValue CACHE_BUDGET_MB = BUILDER
            .comment("Maximum runtime lighting region cache memory budget in MiB.")
            .defineInRange("cacheBudgetMB", 48, 1, 4096);
    private static final ForgeConfigSpec.IntValue REGION_IDLE_TIMEOUT_SECONDS = BUILDER
            .comment("Seconds before idle cached lighting regions are evicted (0 disables idle eviction).")
            .defineInRange("regionIdleTimeoutSeconds", 20, 0, 3600);
    private static final ForgeConfigSpec.BooleanValue ENABLE_WORLDGEN = BUILDER.define("enableWorldgen", true);
    private static final ForgeConfigSpec.BooleanValue ENABLE_RUNTIME = BUILDER.define("enableRuntime", true);
    private static final ForgeConfigSpec.BooleanValue ENABLE_SKY = BUILDER.define("enableSky", true);
    private static final ForgeConfigSpec.BooleanValue ENABLE_BLOCK = BUILDER.define("enableBlock", true);
    private static final ForgeConfigSpec.BooleanValue VERBOSE_LOGGING = BUILDER.define("verboseLogging", false);
    private static final ForgeConfigSpec.BooleanValue DEBUG = BUILDER.define("debug", false);
    private static final ForgeConfigSpec.LongValue PUBLISH_COALESCE_NANOS = BUILDER
            .comment("Publish coalesce window in nanoseconds before draining light tasks.")
            .defineInRange("publishCoalesceNanos", 5_000_000L, 0L, 50_000_000L);
    private static final ForgeConfigSpec.IntValue PUBLISH_FLUSH_THRESHOLD = BUILDER
            .comment("Pending publish task count threshold that triggers an immediate drain.")
            .defineInRange("publishFlushThreshold", 32, 1, 1000);
    private static final ForgeConfigSpec.BooleanValue INCREMENTAL_SECTION_SWAP = BUILDER
            .comment("Use incremental section map sync instead of cloning the full light map on swap.")
            .define("incrementalSectionSwap", true);

    private static final ForgeConfigSpec SPEC = BUILDER.build();

    private LumenForgeConfig() {
    }

    static void register() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, SPEC);
        FMLJavaModLoadingContext.get().getModEventBus().addListener(LumenForgeConfig::onConfig);
    }

    private static void onConfig(ModConfigEvent event) {
        if (event.getConfig().getSpec() == SPEC
                && (event instanceof ModConfigEvent.Loading || event instanceof ModConfigEvent.Reloading)) {
            sync();
        }
    }

    private static void sync() {
        LumenConfig.apply(
                ENABLED.get(),
                REGION_CHUNKS.get(),
                HALO_CHUNKS.get(),
                MAX_BATCH_CHUNKS.get(),
                MAX_CACHED_REGIONS.get(),
                CACHE_BUDGET_MB.get(),
                REGION_IDLE_TIMEOUT_SECONDS.get(),
                ENABLE_WORLDGEN.get(),
                ENABLE_RUNTIME.get(),
                ENABLE_SKY.get(),
                ENABLE_BLOCK.get(),
                VERBOSE_LOGGING.get(),
                DEBUG.get(),
                PUBLISH_COALESCE_NANOS.get(),
                PUBLISH_FLUSH_THRESHOLD.get(),
                INCREMENTAL_SECTION_SWAP.get()
        );
    }
}
