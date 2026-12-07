package cn.star.lumen.config;

import cn.star.lumen.Lumen;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public final class LumenConfig {
    public static boolean enabled = true;
    public static int regionChunks = 1;
    public static int haloChunks = 0;
    public static int maxBatchChunks = 64;
    public static int maxCachedRegions = 128;
    public static int cacheBudgetMB = 32;
    public static int regionIdleTimeoutSeconds = 20;
    public static boolean enableWorldgen = true;
    public static boolean enableRuntime = true;
    public static boolean enableSky = true;
    public static boolean enableBlock = true;
    public static boolean verboseLogging = false;
    public static boolean debug = false;
    public static long publishCoalesceNanos = 5_000_000L;
    public static int publishFlushThreshold = 32;
    public static boolean incrementalSectionSwap = true;

    private LumenConfig() {
    }

    public static void loadProperties(Path path) {
        Properties properties = defaults();
        if (Files.isRegularFile(path)) {
            try (InputStream input = Files.newInputStream(path)) {
                properties.load(input);
            } catch (IOException exception) {
                Lumen.LOGGER.warn("Failed to read Lumen config from {}", path, exception);
            }
        } else {
            try {
                Files.createDirectories(path.getParent());
                try (OutputStream output = Files.newOutputStream(path)) {
                    properties.store(output, "Lumen configuration");
                }
            } catch (IOException exception) {
                Lumen.LOGGER.warn("Failed to create Lumen config at {}", path, exception);
            }
        }

        apply(
                booleanValue(properties, "enabled", true),
                intValue(properties, "regionChunks", 1, 1, 16),
                intValue(properties, "haloChunks", 0, 0, 2),
                intValue(properties, "maxBatchChunks", 64, 1, 512),
                intValue(properties, "maxCachedRegions", 128, 1, 4096),
                intValue(properties, "cacheBudgetMB", 32, 1, 4096),
                intValue(properties, "regionIdleTimeoutSeconds", 20, 0, 3600),
                booleanValue(properties, "enableWorldgen", true),
                booleanValue(properties, "enableRuntime", true),
                booleanValue(properties, "enableSky", true),
                booleanValue(properties, "enableBlock", true),
                booleanValue(properties, "verboseLogging", false),
                booleanValue(properties, "debug", false),
                longValue(properties, "publishCoalesceNanos", 5_000_000L, 0L, 50_000_000L),
                intValue(properties, "publishFlushThreshold", 32, 1, 1000),
                booleanValue(properties, "incrementalSectionSwap", true)
        );
    }

    public static void apply(boolean enabledValue, int regionChunksValue, int haloChunksValue,
                                          int maxBatchChunksValue, int maxCachedRegionsValue,
                                          boolean enableWorldgenValue, boolean enableRuntimeValue,
                                          boolean enableSkyValue, boolean enableBlockValue,
                                          boolean verboseLoggingValue, boolean debugValue) {
        apply(enabledValue, regionChunksValue, haloChunksValue, maxBatchChunksValue, maxCachedRegionsValue,
                cacheBudgetMB, regionIdleTimeoutSeconds, enableWorldgenValue, enableRuntimeValue,
                enableSkyValue, enableBlockValue, verboseLoggingValue, debugValue);
    }

    public static void apply(boolean enabledValue, int regionChunksValue, int haloChunksValue,
                             int maxBatchChunksValue, int maxCachedRegionsValue,
                             int cacheBudgetMBValue, int regionIdleTimeoutSecondsValue,
                             boolean enableWorldgenValue, boolean enableRuntimeValue,
                             boolean enableSkyValue, boolean enableBlockValue,
                             boolean verboseLoggingValue, boolean debugValue) {
        apply(enabledValue, regionChunksValue, haloChunksValue, maxBatchChunksValue, maxCachedRegionsValue,
                cacheBudgetMBValue, regionIdleTimeoutSecondsValue, enableWorldgenValue, enableRuntimeValue,
                enableSkyValue, enableBlockValue, verboseLoggingValue, debugValue,
                publishCoalesceNanos, publishFlushThreshold, incrementalSectionSwap);
    }

    public static void apply(boolean enabledValue, int regionChunksValue, int haloChunksValue,
                             int maxBatchChunksValue, int maxCachedRegionsValue,
                             int cacheBudgetMBValue, int regionIdleTimeoutSecondsValue,
                             boolean enableWorldgenValue, boolean enableRuntimeValue,
                             boolean enableSkyValue, boolean enableBlockValue,
                             boolean verboseLoggingValue, boolean debugValue,
                             long publishCoalesceNanosValue, int publishFlushThresholdValue,
                             boolean incrementalSectionSwapValue) {
        enabled = enabledValue;
        regionChunks = clamp(regionChunksValue, 1, 16);
        haloChunks = clamp(haloChunksValue, 0, 2);
        maxBatchChunks = clamp(maxBatchChunksValue, 1, 512);
        maxCachedRegions = clamp(maxCachedRegionsValue, 1, 4096);
        cacheBudgetMB = clamp(cacheBudgetMBValue, 1, 4096);
        regionIdleTimeoutSeconds = clamp(regionIdleTimeoutSecondsValue, 0, 3600);
        enableWorldgen = enableWorldgenValue;
        enableRuntime = enableRuntimeValue;
        enableSky = enableSkyValue;
        enableBlock = enableBlockValue;
        verboseLogging = verboseLoggingValue;
        debug = debugValue;
        publishCoalesceNanos = clampLong(publishCoalesceNanosValue, 0L, 50_000_000L);
        publishFlushThreshold = clamp(publishFlushThresholdValue, 1, 1000);
        incrementalSectionSwap = incrementalSectionSwapValue;
        applySystemOverrides();
    }

    public static void applySystemOverrides() {
        enabled = overrideBoolean("lumen.enabled", enabled);
        enableWorldgen = overrideBoolean("lumen.enableWorldgen", enableWorldgen);
        enableRuntime = overrideBoolean("lumen.enableRuntime", enableRuntime);
        enableSky = overrideBoolean("lumen.enableSky", enableSky);
        enableBlock = overrideBoolean("lumen.enableBlock", enableBlock);
        verboseLogging = overrideBoolean("lumen.verboseLogging", verboseLogging);
        debug = overrideBoolean("lumen.debug", debug);
        regionChunks = clamp(overrideInt("lumen.regionChunks", regionChunks), 1, 16);
        haloChunks = clamp(overrideInt("lumen.haloChunks", haloChunks), 0, 2);
        maxBatchChunks = clamp(overrideInt("lumen.maxBatchChunks", maxBatchChunks), 1, 512);
        maxCachedRegions = clamp(overrideInt("lumen.maxCachedRegions", maxCachedRegions), 1, 4096);
        cacheBudgetMB = clamp(overrideInt("lumen.cacheBudgetMB", cacheBudgetMB), 1, 4096);
        regionIdleTimeoutSeconds = clamp(
                overrideInt("lumen.runtime.regionIdleTimeoutSeconds",
                        overrideInt("lumen.regionIdleTimeoutSeconds", regionIdleTimeoutSeconds)),
                0, 3600);
        publishCoalesceNanos = clampLong(overrideLong("lumen.publish.coalesceNanos", publishCoalesceNanos), 0L, 50_000_000L);
        publishFlushThreshold = clamp(overrideInt("lumen.publish.flushThreshold", publishFlushThreshold), 1, 1000);
        incrementalSectionSwap = overrideBoolean("lumen.incrementalSectionSwap", incrementalSectionSwap);
    }

    public static long cacheBudgetBytes() {
        Long override = Long.getLong("lumen.runtime.cacheBytes");
        if (override != null) {
            return Math.max(1L, override);
        }
        return Math.max(1L, cacheBudgetMB) * 1024L * 1024L;
    }

    public static long regionIdleTimeoutNanos() {
        int seconds = clamp(overrideInt("lumen.runtime.regionIdleTimeoutSeconds", regionIdleTimeoutSeconds), 0, 3600);
        return seconds <= 0 ? 0L : seconds * 1_000_000_000L;
    }

    private static Properties defaults() {
        Properties properties = new Properties();
        properties.setProperty("enabled", "true");
        properties.setProperty("regionChunks", "1");
        properties.setProperty("haloChunks", "0");
        properties.setProperty("maxBatchChunks", "64");
        properties.setProperty("maxCachedRegions", "128");
        properties.setProperty("cacheBudgetMB", "32");
        properties.setProperty("regionIdleTimeoutSeconds", "20");
        properties.setProperty("enableWorldgen", "true");
        properties.setProperty("enableRuntime", "true");
        properties.setProperty("enableSky", "true");
        properties.setProperty("enableBlock", "true");
        properties.setProperty("verboseLogging", "false");
        properties.setProperty("debug", "false");
        properties.setProperty("publishCoalesceNanos", "5000000");
        properties.setProperty("publishFlushThreshold", "32");
        properties.setProperty("incrementalSectionSwap", "true");
        return properties;
    }

    private static boolean booleanValue(Properties properties, String key, boolean fallback) {
        String value = properties.getProperty(key);
        return value == null ? fallback : Boolean.parseBoolean(value.trim());
    }

    private static int intValue(Properties properties, String key, int fallback, int min, int max) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return clamp(Integer.parseInt(value.trim()), min, max);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean overrideBoolean(String key, boolean current) {
        String value = System.getProperty(key);
        return value == null ? current : Boolean.parseBoolean(value);
    }

    private static int overrideInt(String key, int current) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) {
            return current;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ignored) {
            return current;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long longValue(Properties properties, String key, long fallback, long min, long max) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return clampLong(Long.parseLong(value.trim()), min, max);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long overrideLong(String key, long current) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) {
            return current;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return current;
        }
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }
}
