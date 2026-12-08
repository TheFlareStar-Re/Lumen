package cn.star.lumen.forge;

import cn.star.lumen.Lumen;
import cn.star.lumen.light.engine.LumenServices;
import cn.star.lumen.platform.LumenPlatform;
import cn.star.lumen.test.LumenClientLoadDiagnostics;
import cn.star.lumen.test.LumenServerBenchmark;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TagsUpdatedEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;

@Mod(Lumen.MODID)
public final class LumenForge {
    public LumenForge() {
        LumenPlatform.installModLookup(ModList.get()::isLoaded);
        LumenForgeConfig.register();
        Lumen.initialize();

        MinecraftForge.EVENT_BUS.addListener(this::onServerAboutToStart);
        MinecraftForge.EVENT_BUS.addListener(this::onServerStarted);
        MinecraftForge.EVENT_BUS.addListener(this::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(this::onPlayerLoggedIn);
        MinecraftForge.EVENT_BUS.addListener(this::onServerStopping);
        MinecraftForge.EVENT_BUS.addListener(this::onServerStopped);
        MinecraftForge.EVENT_BUS.addListener(this::onChunkUnload);
        MinecraftForge.EVENT_BUS.addListener(this::onLevelUnload);
        MinecraftForge.EVENT_BUS.addListener(this::onTagsUpdated);
    }

    private void onTagsUpdated(TagsUpdatedEvent event) {
        LumenServices.controller().invalidateMaterialCache();
    }

    private void onChunkUnload(ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var pos = event.getChunk().getPos();
            LumenServices.onChunkUnloaded(level, pos.x, pos.z);
        }
    }

    private void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            LumenServices.onLevelUnloaded(level);
        }
    }

    private void onServerAboutToStart(ServerAboutToStartEvent event) {
        LumenClientLoadDiagnostics.onServerAboutToStart(event.getServer());
    }

    private void onServerStarted(ServerStartedEvent event) {
        LumenServerBenchmark.onServerStarted(event.getServer());
    }

    private void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            LumenServerBenchmark.onServerTick(event.getServer());
            LumenClientLoadDiagnostics.onServerTick(event.getServer());
        }
    }

    private void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        LumenClientLoadDiagnostics.onPlayerLoggedIn();
    }

    private void onServerStopping(ServerStoppingEvent event) {
        LumenServerBenchmark.onServerStopping(event.getServer());
        LumenClientLoadDiagnostics.onServerStopping(event.getServer());
    }

    private void onServerStopped(ServerStoppedEvent event) {
        LumenClientLoadDiagnostics.onServerStopped(event.getServer());
        Lumen.shutdown();
    }
}
