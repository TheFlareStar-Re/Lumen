package cn.star.lumen.light.engine;

public final class LumenServices {
    private static volatile LumenEngineController controller;

    private LumenServices() {
    }

    public static LumenEngineController controller() {
        LumenEngineController current = controller;
        if (current == null) {
            synchronized (LumenServices.class) {
                current = controller;
                if (current == null) {
                    current = new LumenEngineController();
                    controller = current;
                }
            }
        }
        return current;
    }

    public static void onChunkUnloaded(net.minecraft.world.level.Level level, int chunkX, int chunkZ) {
        LumenEngineController current = controller;
        if (current != null) current.onChunkUnloaded(level, chunkX, chunkZ);
    }

    public static void onLevelUnloaded(net.minecraft.world.level.Level level) {
        LumenEngineController current = controller;
        if (current != null) current.onLevelUnloaded(level);
    }

    public static synchronized void resetController() {
        shutdownController();
        controller = new LumenEngineController();
    }

    public static synchronized void shutdownController() {
        LumenEngineController current = controller;
        if (current != null) {
            current.shutdown();
            controller = null;
        }
    }
}
