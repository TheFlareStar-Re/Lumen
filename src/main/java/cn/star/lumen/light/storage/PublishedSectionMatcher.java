package cn.star.lumen.light.storage;

import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;

import javax.annotation.Nullable;

public final class PublishedSectionMatcher {
    private PublishedSectionMatcher() {
    }

    public static boolean matchesPublished(LightLayer layer,
                                           byte sectionState,
                                           boolean queued,
                                           boolean pendingRemoval,
                                           @Nullable DataLayer current,
                                           @Nullable DataLayer incoming,
                                           boolean skyAboveData,
                                           boolean skyLightEnabled,
                                           @Nullable DataLayer skyInheritedUpper) {
        if (queued || pendingRemoval) {
            return false;
        }
        if (current != null) {
            return sectionState != 0 && DataLayerContentEquals.equalsContent(current, incoming);
        }
        if (layer == LightLayer.BLOCK) {
            return DataLayerContentEquals.isAllZero(incoming);
        }
        if (!skyLightEnabled) {
            return false;
        }
        if (skyAboveData) {
            return DataLayerContentEquals.isAllLevel(incoming, 15);
        }
        return skyInheritedUpper != null
                && skyInheritedUpper.isDefinitelyHomogenous()
                && DataLayerContentEquals.equalsContent(skyInheritedUpper, incoming);
    }
}
