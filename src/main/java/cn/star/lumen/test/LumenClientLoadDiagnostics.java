package cn.star.lumen.test;

import cn.star.lumen.Lumen;
import cn.star.lumen.config.LumenConfig;
import cn.star.lumen.light.engine.LumenServices;
import net.minecraft.server.MinecraftServer;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LumenClientLoadDiagnostics {
    private static final AtomicBoolean PLAYER_LOGGED = new AtomicBoolean();
    private static volatile long startedAtNanos;

    private LumenClientLoadDiagnostics() {
    }

    public static void onServerAboutToStart(MinecraftServer server) {
        if (server.isDedicatedServer()) {
            return;
        }
        LumenServices.resetController();
        if (!enabled()) {
            return;
        }
        LumenBenchmarkSupport.reset();
        PLAYER_LOGGED.set(false);
        startedAtNanos = System.nanoTime();
        Lumen.LOGGER.info("LUMEN_CLIENT_MEASURE_START integrated=true");
    }

    public static void onPlayerLoggedIn() {
        if (!enabled() || startedAtNanos == 0L || !PLAYER_LOGGED.compareAndSet(false, true)) {
            return;
        }
        logSnapshot("player_join", System.nanoTime());
    }

    public static void onServerTick(MinecraftServer server) {
        if (!enabled() || startedAtNanos == 0L || server.isDedicatedServer() || PLAYER_LOGGED.get()) {
            return;
        }
        if (server.getPlayerList().getPlayerCount() > 0) {
            onPlayerLoggedIn();
        }
    }

    public static void onServerStopping(MinecraftServer server) {
        if (!enabled() || startedAtNanos == 0L || server.isDedicatedServer()) {
            return;
        }
        logSnapshot("server_stopping", System.nanoTime());
        startedAtNanos = 0L;
    }

    public static void onServerStopped(MinecraftServer server) {
        if (!server.isDedicatedServer()) {
            LumenServices.controller().shutdown();
        }
    }

    private static void logSnapshot(String phase, long nowNanos) {
        double elapsedMs = (nowNanos - startedAtNanos) / 1_000_000.0;
        LumenBenchmarkSupport.Snapshot snapshot = LumenBenchmarkSupport.snapshot();
        Lumen.LOGGER.info("LUMEN_CLIENT_MEASURE phase={} elapsed_ms={} metrics={} counters={}",
                phase,
                format(elapsedMs),
                formatMetrics(snapshot.metrics()),
                snapshot.counters());
    }

    private static boolean enabled() {
        return Boolean.getBoolean("lumen.clientMeasure") && LumenConfig.debug;
    }

    private static String formatMetrics(Map<String, LumenBenchmarkSupport.Metric> metrics) {
        StringBuilder builder = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, LumenBenchmarkSupport.Metric> entry : metrics.entrySet()) {
            if (!first) {
                builder.append(", ");
            }
            first = false;
            LumenBenchmarkSupport.Metric metric = entry.getValue();
            builder.append(entry.getKey())
                    .append("=")
                    .append(format(metric.millis()))
                    .append("ms/")
                    .append(metric.calls());
        }
        return builder.append("}").toString();
    }

    private static String format(double value) {
        return String.format(java.util.Locale.ROOT, "%.3f", value);
    }
}
