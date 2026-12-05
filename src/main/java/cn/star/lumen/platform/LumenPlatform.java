package cn.star.lumen.platform;

import java.util.Objects;
import java.util.function.Predicate;

public final class LumenPlatform {
    private static volatile Predicate<String> modLookup = ignored -> false;

    private LumenPlatform() {
    }

    public static void installModLookup(Predicate<String> lookup) {
        modLookup = Objects.requireNonNull(lookup, "lookup");
    }

    public static boolean isModLoaded(String modId) {
        return modLookup.test(modId);
    }
}
