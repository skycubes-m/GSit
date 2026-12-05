package dev.geco.gsit.integration;

import dev.geco.gsit.GSitMain;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;

/** Exercises GSit's reflective fallback against isolated legacy API classpaths. */
final class FoliaIdentityProbe {

    private static final String BUILD_INFO = "io.papermc.paper.ServerBuildInfo";
    private static final String FOLIA_MARKER = "io.papermc.paper.threadedregions.RegionizedServerInitEvent";
    private static final Method DETECTOR = detectorMethod();

    private FoliaIdentityProbe() { }

    static Map<String, Boolean> run() {
        return Map.of(
                "legacyBrandlessFoliaIdentity", hasGlobalTickMethod(LegacyFoliaServer.class)
                        && detect(true),
                "legacyPaperGlobalApiNegative", hasGlobalTickMethod(LegacyPaperServer.class)
                        && !detect(false),
                "legacyBukkitNegative", !hasGlobalTickMethod(LegacyBukkitServer.class)
                        && !detect(false));
    }

    private static boolean detect(boolean foliaMarkerPresent) {
        try {
            return (boolean) DETECTOR.invoke(null,
                    new LegacyApiClassLoader(GSitMain.class.getClassLoader(), foliaMarkerPresent));
        } catch (IllegalAccessException | InvocationTargetException exception) {
            throw new IllegalStateException("legacy Folia identity probe could not invoke GSit detection", exception);
        }
    }

    private static boolean hasGlobalTickMethod(Class<?> serverType) {
        try {
            serverType.getMethod("isGlobalTickThread");
            return true;
        } catch (NoSuchMethodException exception) {
            return false;
        }
    }

    private static Method detectorMethod() {
        try {
            Class<?> detectorClass = Class.forName("dev.geco.gsit.FoliaServerDetector", false,
                    GSitMain.class.getClassLoader());
            Method method = detectorClass.getDeclaredMethod("detect", ClassLoader.class);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static final class LegacyApiClassLoader extends ClassLoader {

        private final boolean foliaMarkerPresent;

        private LegacyApiClassLoader(ClassLoader parent, boolean foliaMarkerPresent) {
            super(parent);
            this.foliaMarkerPresent = foliaMarkerPresent;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (BUILD_INFO.equals(name) || (!foliaMarkerPresent && FOLIA_MARKER.equals(name))) {
                throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
        }
    }

    private static final class LegacyFoliaServer {
        public boolean isGlobalTickThread() { return false; }
    }

    private static final class LegacyPaperServer {
        public boolean isGlobalTickThread() { return false; }
    }

    private static final class LegacyBukkitServer { }
}
