package cn.star.lumen.neoforge;

import cn.star.lumen.Lumen;
import cn.star.lumen.light.engine.LumenServices;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import cn.star.lumen.platform.LumenPlatform;
import cn.star.lumen.test.LumenClientLoadDiagnostics;
import cn.star.lumen.test.LumenServerBenchmark;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.TagsUpdatedEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@Mod(Lumen.MODID)
public final class LumenNeoForge {
    public LumenNeoForge(IEventBus modEventBus, ModContainer container) {
        LumenPlatform.installModLookup(ModList.get()::isLoaded);
        LumenNeoForgeConfig.register(modEventBus, container);
        Lumen.initialize();

        NeoForge.EVENT_BUS.addListener(this::onServerAboutToStart);
        NeoForge.EVENT_BUS.addListener(this::onServerStarted);
        NeoForge.EVENT_BUS.addListener(this::onServerTick);
        NeoForge.EVENT_BUS.addListener(this::onPlayerLoggedIn);
        NeoForge.EVENT_BUS.addListener(this::onServerStopping);
        NeoForge.EVENT_BUS.addListener(this::onServerStopped);
        NeoForge.EVENT_BUS.addListener(this::onChunkUnload);
        NeoForge.EVENT_BUS.addListener(this::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(this::onTagsUpdated);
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

    private void onServerTick(ServerTickEvent.Post event) {
        LumenServerBenchmark.onServerTick(event.getServer());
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
