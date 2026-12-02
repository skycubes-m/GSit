package dev.geco.gsit;

/** Detects Folia without linking legacy servers to newer Paper APIs. */
final class FoliaServerDetector {

    private FoliaServerDetector() { }

    static boolean detect(ClassLoader classLoader) {
        Class<?> buildInfoClass;
        try {
            buildInfoClass = Class.forName("io.papermc.paper.ServerBuildInfo", false, classLoader);
        } catch(ClassNotFoundException exception) {
            return hasLegacyFoliaMarker(classLoader);
        }

        try {
            Class<?> keyClass = Class.forName("net.kyori.adventure.key.Key", false, classLoader);
            Object buildInfo = buildInfoClass.getMethod("buildInfo").invoke(null);
            Object foliaBrand = keyClass.getMethod("key", String.class, String.class)
                    .invoke(null, "papermc", "folia");
            return (boolean) buildInfoClass.getMethod("isBrandCompatible", keyClass).invoke(buildInfo, foliaBrand);
        } catch(ClassNotFoundException | NoSuchMethodException exception) {
            return false;
        } catch(ReflectiveOperationException exception) {
            throw new IllegalStateException("Unable to detect the Folia server brand", exception);
        }
    }

    private static boolean hasLegacyFoliaMarker(ClassLoader classLoader) {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServerInitEvent", false, classLoader);
            return true;
        } catch(ClassNotFoundException exception) {
            return false;
        }
    }
}
