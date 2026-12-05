package cn.star.lumen;

import com.mojang.logging.LogUtils;
import cn.star.lumen.config.LumenConfig;
import cn.star.lumen.light.engine.LumenServices;
import org.slf4j.Logger;

public final class Lumen {
    public static final String MODID = "lumen";
    public static final Logger LOGGER = LogUtils.getLogger();

    private Lumen() {
    }

    public static void initialize() {
        LumenConfig.applySystemOverrides();
        LOGGER.info("Lumen booting fast light engine");
    }

    public static void shutdown() {
        LumenServices.shutdownController();
    }
}
