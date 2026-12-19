package ru.cicd.edt.extensionmigrator;

import java.lang.reflect.Array;
import java.util.*;
import java.util.stream.Stream;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.Platform;

final class ModelIssues {
    private static final String BUNDLE = "com._1c.g5.v8.dt.validation";
    private static final String API = BUNDLE + ".marker.";

    static boolean collect(IProject project, Set<String> result) {
        try {
            var bundle = Platform.getBundle(BUNDLE);
            if (bundle == null || bundle.getBundleContext() == null) return false;
            var context = bundle.getBundleContext();
            Class<?> type = bundle.loadClass(API+"v2.IMarkerManagerV2");
            var ref = context.getServiceReference(type.getName());
            if (ref == null) return false;
            try {
                Object reader = type.getMethod("createReader", IProject.class).invoke(context.getService(ref), project);
                Object filters = Array.newInstance(bundle.loadClass(API+"MarkerFilter"), 0);
                Class<?> marker = bundle.loadClass(API+"Marker");
                var severity = marker.getMethod("getSeverity");
                var message = marker.getMethod("getMessage");
                var location = marker.getMethod("getLocation");
                var check = marker.getMethod("getCheckId");
                var source = marker.getMethod("getObjectPresentation");
                var method = bundle.loadClass(API+"v2.IMarkerReader").getMethod("markers", filters.getClass());
                try (Stream<?> stream = (Stream<?>)method.invoke(reader, filters)) {
                    var items = stream.iterator();
                    while (items.hasNext()) {
                        Object m = items.next();
                        if (!(severity.invoke(m) instanceof Enum<?> level)) continue;
                        if (!Set.of("ERRORS","BLOCKER","CRITICAL").contains(level.name())) continue;
                        result.add("EDT [" + check.invoke(m) + "] " + source.invoke(m) + " "
                                + location.invoke(m) + " " + message.invoke(m));
                    }
                }
                return true;
            } finally { context.ungetService(ref); }
        } catch (Exception | LinkageError failure) {
            Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID)).warn("Не удалось прочитать маркеры EDT", failure);
            return false;
        }
    }
}
