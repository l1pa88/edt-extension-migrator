package ru.cicd.edt.extensionmigrator;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.filebuffers.FileBuffers;
import org.eclipse.core.filebuffers.ITextFileBuffer;
import org.eclipse.core.filebuffers.LocationKind;
import org.eclipse.core.runtime.IAdaptable;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.text.IDocument;
import org.eclipse.ui.handlers.HandlerUtil;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.PlatformUI;
import org.eclipse.jface.viewers.IStructuredSelection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class AnalyzeBranchChangesHandler extends AbstractHandler {
    private static TransferWizard wizard;

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        if (wizard!=null && wizard.getShell()!=null && !wizard.getShell().isDisposed()) {
            wizard.getShell().setMinimized(false);
            wizard.getShell().forceActive();
            return null;
        }
        wizard=new TransferWizard(HandlerUtil.getActiveShell(event),selectedProject(event));
        wizard.open();
        if (wizard.getShell()!=null) wizard.getShell().addDisposeListener(e->wizard=null);
        return null;
    }

    static String describeFailure(Throwable failure) {
        Throwable cause = failure;
        Set<Throwable> seen = new LinkedHashSet<>();
        while (cause.getCause() != null && cause.getCause() != cause && seen.add(cause)) {
            cause = cause.getCause();
        }
        String message = cause.getLocalizedMessage();
        return cause.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    static String readBaseProject(IProject project) throws IOException {
        Path manifest = project.getLocation().toFile().toPath().resolve("DT-INF/PROJECT.PMF");
        if (!Files.isRegularFile(manifest)) return "";
        for (String line : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
            if (line.regionMatches(true, 0, "Base-Project:", 0, "Base-Project:".length()))
                return line.substring(line.indexOf(':') + 1).trim();
        }
        return "";
    }

    static List<Change> enrichWithModels(IProject baseProject, IProject extensionProject,
            String projectPrefix, List<Change> changes, IProgressMonitor monitor) throws Exception {
        if (changes.isEmpty()) return changes;
        var bundle = Platform.getBundle("com._1c.g5.v8.dt.core");
        if (bundle == null || bundle.getBundleContext() == null) throw new IOException("Сервис модели EDT недоступен.");
        var context = bundle.getBundleContext();
        String managerName = "com._1c.g5.v8.dt.core.platform.IBmModelManager";
        var reference = context.getServiceReference(managerName);
        if (reference == null) throw new IOException("EDT не зарегистрировал IBmModelManager.");
        Object manager = context.getService(reference);
        if (manager == null) throw new IOException("Не удалось получить IBmModelManager.");
        try {
            Class<?> managerType = bundle.loadClass(managerName);
            Class<?> taskType = bundle.loadClass("com._1c.g5.v8.bm.integration.IBmSingleNamespaceTask");
            var metadataBundle = Platform.getBundle("com._1c.g5.v8.dt.metadata");
            if (metadataBundle == null) throw new IOException("Пакет метаданных EDT недоступен.");
            Class<?> mdObjectType = metadataBundle.loadClass("com._1c.g5.v8.dt.metadata.mdclass.MdObject");
            monitor.subTask("Считывание модели основной конфигурации " + baseProject.getName());
            Path baseRoot = baseProject.getLocation().toFile().toPath();
            Set<UUID> baseLookupUuids = changedObjectUuids(baseRoot, projectPrefix, changes);
            // BM's generic attribute lookup does not index MdObject.name in EDT 2025.2.
            // Resolve objects through their stable UUIDs from .mdo files; unresolved paths
            // remain visible for manual review instead of failing the whole analysis.
            Map<String, String> baseLookupNames = Map.of();
            if (baseLookupUuids.isEmpty() && baseLookupNames.isEmpty()) {
                List<Change> unresolved = new ArrayList<>();
                for (Change change : changes) unresolved.add(new Change(change.status, change.path, change.kind,
                        "Не удалось определить UUID объекта по изменённому файлу; требуется ручная проверка",
                        change.diff, null, null, change.methodAnalysis, change.changedMethods, change.guards, change.properties, change.dependencies, change.included, change.partialAst));
                monitor.worked(750);
                return unresolved;
            }
            Map<UUID, Object> baseObjects = loadMdObjects(manager, managerType, taskType, bundle,
                    mdObjectType, baseProject, baseLookupUuids, baseLookupNames, monitor,
                    "Основная конфигурация", 250);
            if (monitor.isCanceled()) return changes;
            if (baseObjects.isEmpty())
                throw new IOException("Модель EDT основного проекта «" + baseProject.getName()
                        + "» вернула 0 объектов. Проверьте загрузку модели; проверка переноса отменена.");
            monitor.subTask("Считывание модели расширения " + extensionProject.getName());
            List<Object> baseObjectsForChanges = new ArrayList<>();
            Set<UUID> changedObjectUuids = new LinkedHashSet<>();
            for (Change change : changes) {
                String relative = change.path.replace('\\', '/');
                if (!projectPrefix.isBlank() && relative.startsWith(projectPrefix + "/"))
                    relative = relative.substring(projectPrefix.length() + 1);
                Object baseObject = resolveByPath(baseObjects, relative, mdObjectType,
                        baseProject.getLocation().toFile().toPath());
                baseObjectsForChanges.add(baseObject);
                if (baseObject != null) {
                    UUID uuid = (UUID) mdObjectType.getMethod("getUuid").invoke(baseObject);
                    if (uuid != null) changedObjectUuids.add(uuid);
                }
            }
            monitor.subTask("Поиск изменённых объектов в модели расширения " + extensionProject.getName());
            Map<UUID, Object> extensionObjects = loadMdObjects(manager, managerType, taskType, bundle,
                    mdObjectType, extensionProject, changedObjectUuids, monitor,
                    "Расширение", 250);
            if (monitor.isCanceled()) return changes;
            String annotationSupport = describeAnnotationSupport(extensionProject);
            List<Change> result = new ArrayList<>();
            Map<UUID, String> adoptionStatuses = new LinkedHashMap<>();
            Map<UUID, String> objectAvailabilityStatuses = new LinkedHashMap<>();
            Object moduleExtensionService = loadModuleExtensionService();
            Map<String, String> interceptionStatuses = new LinkedHashMap<>();
            for (int changeIndex = 0; changeIndex < changes.size(); changeIndex++) {
                Change change = changes.get(changeIndex);
                String relative = change.path.replace('\\', '/');
                if (!projectPrefix.isBlank() && relative.startsWith(projectPrefix + "/"))
                    relative = relative.substring(projectPrefix.length() + 1);
                Object baseObject = baseObjectsForChanges.get(changeIndex);
                String modelState = "Объект EDT не сопоставлен по пути; "
                        + describePathCandidates(baseObjects.values(), relative, mdObjectType);
                if (baseObject == null && (relative.endsWith("/ObjectModule.bsl")
                        || relative.endsWith("/ManagerModule.bsl"))) {
                    modelState += "; диагностика UUID: " + describeModuleUuidLookup(baseObjects, relative,
                            baseProject.getLocation().toFile().toPath());
                }
                UUID modelUuid = null;
                if (baseObject != null) {
                    modelUuid = (UUID) mdObjectType.getMethod("getUuid").invoke(baseObject);
                    Object borrowed = extensionObjects.get(modelUuid);
                    String adoptionStatus = adoptionStatuses.get(modelUuid);
                    if (adoptionStatus == null) {
                        adoptionStatus = describeAdoptionStatus(baseObject, borrowed != null, extensionProject);
                        adoptionStatuses.put(modelUuid, adoptionStatus);
                    }
                    String availabilityStatus = objectAvailabilityStatuses.get(modelUuid);
                    if (availabilityStatus == null) {
                        availabilityStatus = describeObjectExtensionAvailability(baseObject, extensionProject);
                        objectAvailabilityStatuses.put(modelUuid, availabilityStatus);
                    }
                    modelState = "Основной объект: " + objectType(baseObject) + "." + mdObjectType.getMethod("getName").invoke(baseObject)
                            + " (" + modelUuid + "); "
                            + (borrowed == null ? "заимствованный объект в расширении не найден"
                                    : "найден в расширении: " + objectType(borrowed) + "." + mdObjectType.getMethod("getName").invoke(borrowed))
                            + "; " + describeExtensionContext(baseObject, relative)
                            + "; " + adoptionStatus + "; " + annotationSupport
                            + "; " + availabilityStatus;
                }
                String methodAnalysis = change.methodAnalysis;
                Object borrowed = modelUuid == null ? null : extensionObjects.get(modelUuid);
                if (borrowed != null && !change.changedMethods.isEmpty()) {
                    String moduleKey = modelUuid + ":" + moduleRole(relative);
                    String interceptionStatus = interceptionStatuses.get(moduleKey);
                    if (interceptionStatus == null) {
                        interceptionStatus = describeExistingInterceptions(baseObject, borrowed, relative,
                                change.changedMethods, moduleExtensionService);
                        interceptionStatuses.put(moduleKey, interceptionStatus);
                    }
                    if (!interceptionStatus.isBlank()) methodAnalysis += "\n" + interceptionStatus;
                }
                result.add(new Change(change.status, change.path, change.kind, modelState, change.diff,
                        modelUuid, baseObject, methodAnalysis, change.changedMethods, change.guards, change.properties, change.dependencies, change.included, change.partialAst));
            }
            monitor.worked(250);
            return result;
        } finally {
            context.ungetService(reference);
        }
    }

    static Map<UUID, Object> loadMdObjects(Object manager, Class<?> managerType,
            Class<?> taskType, org.osgi.framework.Bundle bundle, Class<?> mdObjectType,
            IProject project, Set<UUID> lookupUuids, IProgressMonitor monitor,
            String phase, int work) throws Exception {
        return loadMdObjects(manager, managerType, taskType, bundle, mdObjectType, project,
                lookupUuids, Map.of(), monitor, phase, work);
    }

    static Map<UUID, Object> loadMdObjects(Object manager, Class<?> managerType,
            Class<?> taskType, org.osgi.framework.Bundle bundle, Class<?> mdObjectType,
            IProject project, Set<UUID> lookupUuids, Map<String, String> lookupNames,
            IProgressMonitor monitor, String phase, int work) throws Exception {
        if (lookupUuids.isEmpty() && lookupNames.isEmpty()) {
            // This model phase still occupies its share of the parent job's progress.
            // In particular, an object may be mapped in the base but have no UUID to
            // check in the extension; without this increment the task appeared stuck at 75%.
            if (monitor != null) monitor.worked(work);
            return Map.of();
        }
        int lookupCount = lookupUuids.size() + lookupNames.size();
        var task = java.lang.reflect.Proxy.newProxyInstance(taskType.getClassLoader(), new Class<?>[] { taskType },
                (proxy, method, arguments) -> {
                    if (method.getName().equals("execute"))
                        return readMdObjects(arguments[0], bundle, mdObjectType, lookupUuids, lookupNames,
                                monitor, phase, work, lookupCount);
                    return null;
                });
        var execute = managerType.getMethod("executeReadOnlyTask", IProject.class, taskType);
        try {
            @SuppressWarnings("unchecked")
            Map<UUID, Object> objects = (Map<UUID, Object>) execute.invoke(manager, project, task);
            return objects;
        } catch (java.lang.reflect.InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw ex;
        }
    }

    static Map<UUID, Object> readMdObjects(Object transaction, org.osgi.framework.Bundle bundle,
            Class<?> mdObjectType, Set<UUID> lookupUuids, Map<String, String> lookupNames,
            IProgressMonitor monitor, String phase, int work, int lookupCount) throws Exception {
        if (lookupUuids.isEmpty() && lookupNames.isEmpty()) {
            if (monitor != null) monitor.worked(work);
            return Map.of();
        }
        Class<?> transactionType = bundle.loadClass("com._1c.g5.v8.bm.core.IBmTransaction");
        Class<?> packageType = bundle.loadClass("org.eclipse.emf.ecore.EPackage");
        Class<?> eClassType = bundle.loadClass("org.eclipse.emf.ecore.EClass");
        Class<?> metadataPackageType = bundle.loadClass("com._1c.g5.v8.dt.metadata.mdclass.MdClassPackage");
        Object metadataPackage = metadataPackageType.getField("eINSTANCE").get(null);
        Object mdObjectClass = packageType.getMethod("getEClassifier", String.class)
                .invoke(metadataPackage, "MdObject");
        if (mdObjectClass == null) throw new IOException("В метамодели EDT не найден класс MdObject.");
        Map<UUID, Object> objects = new HashMap<>();
        var uuidMethod = mdObjectType.getMethod("getUuid");
        var extendedObjectMethod = mdObjectType.getMethod("getExtendedConfigurationObject");
        if (!readChangedObjectsByUuidIndex(transaction,
                transactionType, eClassType, mdObjectClass, bundle, uuidMethod, extendedObjectMethod,
                mdObjectType, lookupUuids, lookupNames, objects, monitor, phase, work, lookupCount))
            throw new IOException("В этой версии EDT недоступен индекс объектов по UUID; полный обход модели отключён, чтобы анализ не зависал.");
        return objects;
    }

    static Set<UUID> changedObjectUuids(Path projectRoot, String projectPrefix,
            List<Change> changes) throws IOException {
        Set<UUID> result = new LinkedHashSet<>();
        for (Change change : changes) {
            String relative = change.path.replace('\\', '/');
            if (!projectPrefix.isBlank() && relative.startsWith(projectPrefix + "/"))
                relative = relative.substring(projectPrefix.length() + 1);
            Path file = projectRoot.resolve(relative).normalize();
            if (!file.startsWith(projectRoot.normalize())) continue;
            Path parent = file.getParent();
            String fileName = file.getFileName() == null ? "" : file.getFileName().toString();
            int extension = fileName.lastIndexOf('.');
            if (extension > 0) readUuidFile(parent.resolve(fileName.substring(0, extension) + ".mdo"), result);
            while (parent != null && parent.startsWith(projectRoot.normalize())) {
                Path directoryName = parent.getFileName();
                if (directoryName != null) readUuidFile(parent.resolve(directoryName + ".mdo"), result);
                if (parent.equals(projectRoot.normalize())) break;
                parent = parent.getParent();
            }
        }
        return result;
    }

    static Map<String, String> changedObjectNames(String projectPrefix, List<Change> changes) {
        Map<String, String> result = new LinkedHashMap<>();
        Map<String, String> typeByDirectory = Map.of("forms", "form", "tabularsections", "tabularsection");
        for (Change change : changes) {
            String relative = change.path.replace('\\', '/');
            if (!projectPrefix.isBlank() && relative.startsWith(projectPrefix + "/"))
                relative = relative.substring(projectPrefix.length() + 1);
            String[] parts = relative.split("/");
            for (int i = 0; i + 1 < parts.length; i++) {
                String type = typeByDirectory.get(parts[i].toLowerCase());
                if (type != null) result.put(parts[i + 1], type);
            }
        }
        return result;
    }

    static void readUuidFile(Path mdo, Set<UUID> target) throws IOException {
        if (!Files.isRegularFile(mdo)) return;
        Matcher matcher = Pattern.compile("\\buuid=\"([0-9a-fA-F-]{36})\"")
                .matcher(Files.readString(mdo, StandardCharsets.UTF_8));
        while (matcher.find()) {
            try { target.add(UUID.fromString(matcher.group(1))); }
            catch (IllegalArgumentException ignored) { }
        }
    }

    static boolean readChangedObjectsByUuidIndex(Object transaction, Class<?> transactionType,
            Class<?> eClassType, Object mdObjectClass, org.osgi.framework.Bundle bundle, java.lang.reflect.Method uuidMethod,
            java.lang.reflect.Method extendedObjectMethod, Class<?> mdObjectType, Set<UUID> lookupUuids,
            Map<String, String> lookupNames, Map<UUID, Object> objects, IProgressMonitor monitor,
            String phase, int work, int lookupCount) throws Exception {
        Object uuidFeature = eClassType.getMethod("getEStructuralFeature", String.class)
                .invoke(mdObjectClass, "uuid");
        Object extendedFeature = eClassType.getMethod("getEStructuralFeature", String.class)
                .invoke(mdObjectClass, "extendedConfigurationObject");
        Class<?> attributeType = bundle.loadClass("org.eclipse.emf.ecore.EAttribute");
        var findByAttribute = transactionType.getMethod("getObjectsByAttributeValue", attributeType, Object.class);
        int completed = 0;
        int lastReportedWork = 0;
        if (!lookupUuids.isEmpty()) {
            if (!attributeType.isInstance(uuidFeature) || !attributeType.isInstance(extendedFeature)) return false;
            for (UUID uuid : lookupUuids) {
                if (monitor != null && monitor.isCanceled()) throw new InterruptedException("Анализ отменён пользователем.");
                if (monitor != null) monitor.subTask(phase + ": проверка объекта " + (completed + 1)
                        + " из " + lookupCount + " (UUID " + uuid + ")");
                for (Object feature : List.of(uuidFeature, extendedFeature)) {
                    @SuppressWarnings("unchecked")
                    Iterator<Object> found = (Iterator<Object>) findByAttribute.invoke(transaction, feature, uuid);
                    while (found.hasNext()) {
                        Object object = found.next();
                        if (mdObjectType.isInstance(object))
                            addMdObjectIndexes(object, mdObjectType, uuidMethod, extendedObjectMethod, objects);
                    }
                }
                completed++;
                if (monitor != null) {
                    int report = work * completed / lookupCount;
                    monitor.worked(report - lastReportedWork);
                    lastReportedWork = report;
                }
            }
        }
        if (!lookupNames.isEmpty()) {
            Object nameFeature = eClassType.getMethod("getEStructuralFeature", String.class)
                    .invoke(mdObjectClass, "name");
            if (!attributeType.isInstance(nameFeature)) return false;
            for (Map.Entry<String, String> lookup : lookupNames.entrySet()) {
                if (monitor != null && monitor.isCanceled()) throw new InterruptedException("Анализ отменён пользователем.");
                if (monitor != null) monitor.subTask(phase + ": поиск объекта «" + lookup.getKey()
                        + "» по имени");
                @SuppressWarnings("unchecked")
                Iterator<Object> found = (Iterator<Object>) findByAttribute.invoke(transaction,
                        nameFeature, lookup.getKey());
                while (found.hasNext()) {
                    Object object = found.next();
                    if (!mdObjectType.isInstance(object)) continue;
                    String actualType = normalizeMdType(objectType(object));
                    String expectedType = lookup.getValue();
                    if (actualType.equals(expectedType) || actualType.startsWith(expectedType)
                            || actualType.endsWith(expectedType))
                        addMdObjectIndexes(object, mdObjectType, uuidMethod, extendedObjectMethod, objects);
                }
                completed++;
                if (monitor != null) {
                    int report = work * completed / lookupCount;
                    monitor.worked(report - lastReportedWork);
                    lastReportedWork = report;
                }
            }
        }
        return true;
    }

    static void addMdObjectIndexes(Object object, Class<?> mdObjectType, java.lang.reflect.Method uuidMethod,
            java.lang.reflect.Method extendedObjectMethod, Map<UUID, Object> objects) throws Exception {
        if (!mdObjectType.isInstance(object)) return;
        UUID uuid = (UUID) uuidMethod.invoke(object);
        if (uuid != null) objects.put(uuid, object);
        UUID extendedUuid = (UUID) extendedObjectMethod.invoke(object);
        if (extendedUuid != null) objects.put(extendedUuid, object);
    }

    static Object resolveByPath(Map<UUID, Object> modelObjects, String path, Class<?> mdObjectType,
            Path projectRoot) throws Exception {
        Iterable<Object> objects = modelObjects.values();
        String[] parts = path.replace('\\', '/').split("/");
        Map<String, String> typeByDirectory = Map.ofEntries(
                Map.entry("documents", "document"), Map.entry("catalogs", "catalog"),
                Map.entry("reports", "report"), Map.entry("dataprocessors", "dataprocessor"),
                Map.entry("commonmodules", "commonmodule"),
                Map.entry("informationregisters", "informationregister"),
                Map.entry("accumulationregisters", "accumulationregister"),
                Map.entry("forms", "form"), Map.entry("tabularsections", "tabularsection"));
        if (path.endsWith(".mdo")) {
            Path metadata=projectRoot.resolve(path).normalize();
            if (metadata.startsWith(projectRoot.normalize()) && Files.isRegularFile(metadata)) {
                var root=PropertyTransfer.parse(Files.readString(metadata));
                String uuid=root.getAttribute("uuid");
                if (!uuid.isBlank()) return modelObjects.get(UUID.fromString(uuid));
            }
        }
        int forms = parts.length - 3;
        if (forms > 0 && "Forms".equalsIgnoreCase(parts[forms])) {
            Path owner = projectRoot.resolve(path).normalize().getParent().getParent().getParent();
            Path metadata = owner.resolve(owner.getFileName() + ".mdo");
            if (!metadata.startsWith(projectRoot.normalize()) || !Files.isRegularFile(metadata)) return null;
            try {
                UUID form = StructureTransfer.formUuid(Files.readString(metadata), parts[forms + 1], false);
                return modelObjects.get(form);
            } catch (IOException ex) { return null; }
        }
        var getName = mdObjectType.getMethod("getName");
        // Prefer the deepest metadata node in the path. For example,
        // Documents/<document>/Forms/<form>/Module.bsl belongs to the form,
        // not to its parent document.
        for (int i = parts.length - 2; i >= 0; i--) {
            String expectedType = typeByDirectory.get(parts[i].toLowerCase());
            if (expectedType == null) continue;
            String expectedName = normalizeMdName(parts[i + 1]);
            for (Object object : objects) {
                if (!expectedName.equals(normalizeMdName((String) getName.invoke(object)))) continue;
                String actualType = normalizeMdType(objectType(object));
                if (actualType.equals(expectedType) || actualType.startsWith(expectedType)
                        || actualType.endsWith(expectedType)) return object;
            }
        }
        // If a module path did not match the BM object's runtime type, use its adjacent
        // .mdo UUID as an exact identity fallback. This also handles EDT subtype names.
        if (path.endsWith("/ObjectModule.bsl") || path.endsWith("/ManagerModule.bsl")) {
            for (int i = 0; i + 1 < parts.length; i++) {
                String directoryType = typeByDirectory.get(parts[i].toLowerCase());
                if (!"document".equals(directoryType) && !"catalog".equals(directoryType)
                        && !"report".equals(directoryType) && !"dataprocessor".equals(directoryType)) continue;
                Path objectDirectory = projectRoot;
                for (int j = 0; j <= i + 1; j++) objectDirectory = objectDirectory.resolve(parts[j]);
                Path mdo = objectDirectory.resolve(parts[i + 1] + ".mdo");
                if (!Files.isRegularFile(mdo)) continue;
                Matcher uuidMatcher = Pattern.compile("\\buuid=\"([0-9a-fA-F-]{36})\"")
                        .matcher(Files.readString(mdo, StandardCharsets.UTF_8));
                if (!uuidMatcher.find()) continue;
                UUID uuid = UUID.fromString(uuidMatcher.group(1));
                Object byUuid = modelObjects.get(uuid);
                if (byUuid == null) byUuid = findObjectByUuid(objects, uuid, mdObjectType);
                if (byUuid != null) return byUuid;
            }
        }
        return null;
    }

    static String describeModuleUuidLookup(Map<UUID, Object> modelObjects, String path, Path projectRoot)
            throws Exception {
        String[] parts = path.replace('\\', '/').split("/");
        Map<String, String> typeByDirectory = Map.of("documents", "document", "catalogs", "catalog",
                "reports", "report", "dataprocessors", "dataprocessor");
        for (int i = 0; i + 1 < parts.length; i++) {
            if (!typeByDirectory.containsKey(parts[i].toLowerCase())) continue;
            Path objectDirectory = projectRoot;
            for (int j = 0; j <= i + 1; j++) objectDirectory = objectDirectory.resolve(parts[j]);
            Path mdo = objectDirectory.resolve(parts[i + 1] + ".mdo");
            if (!Files.isRegularFile(mdo)) return "файл метаданных не найден: " + mdo;
            Matcher matcher = Pattern.compile("\\buuid=\"([0-9a-fA-F-]{36})\"")
                    .matcher(Files.readString(mdo, StandardCharsets.UTF_8));
            if (!matcher.find()) return "UUID не найден в " + mdo;
            UUID uuid = UUID.fromString(matcher.group(1));
            Object object = modelObjects.get(uuid);
            String modelResult = object == null ? "UUID отсутствует в BM-индексе (ключей " + modelObjects.size() + ")"
                    : "UUID найден: " + objectType(object);
            return "файл=" + mdo + "; uuid=" + uuid + "; " + modelResult;
        }
        return "в пути не найдена папка метаданных документа/справочника/отчёта/обработки";
    }

    static Object findObjectByUuid(Iterable<Object> objects, UUID uuid, Class<?> mdObjectType)
            throws Exception {
        var getUuid = mdObjectType.getMethod("getUuid");
        var getExtendedConfigurationObject = mdObjectType.getMethod("getExtendedConfigurationObject");
        for (Object object : objects) {
            if (uuid.equals(getUuid.invoke(object))) return object;
            if (uuid.equals(getExtendedConfigurationObject.invoke(object))) return object;
        }
        return null;
    }

    static String normalizeMdName(String value) {
        return value.replaceAll("[^\\p{L}\\p{N}]", "").toLowerCase();
    }

    static String normalizeMdType(String value) {
        String normalized = value.replaceAll("[^A-Za-z]", "").toLowerCase();
        return normalized.startsWith("md") ? normalized.substring(2) : normalized;
    }

    static String describePathCandidates(Iterable<Object> objects, String path, Class<?> mdObjectType)
            throws Exception {
        String[] parts = path.replace('\\', '/').split("/");
        List<String> candidates = new ArrayList<>();
        var getName = mdObjectType.getMethod("getName");
        for (int i = 0; i + 1 < parts.length; i++) {
            if (!"documents".equals(parts[i].toLowerCase())) continue;
            String expectedName = normalizeMdName(parts[i + 1]);
            for (Object object : objects) {
                String name = (String) getName.invoke(object);
                if (name != null && expectedName.equals(normalizeMdName(name))) {
                    candidates.add(objectType(object) + "." + name);
                    if (candidates.size() == 6) break;
                }
            }
        }
        if (candidates.isEmpty()) return "совпадений имени в модели нет; требуется ручная проверка";
        return "найдены объекты с тем же именем: " + String.join(", ", candidates);
    }

    static String objectType(Object object) throws Exception {
        Object eClass = object.getClass().getMethod("eClass").invoke(object);
        return (String) eClass.getClass().getMethod("getName").invoke(eClass);
    }

    static String describeExtensionContext(Object object, String path) throws Exception {
        String normalizedPath = path.replace('\\', '/');
        String moduleRole = normalizedPath.endsWith("/ObjectModule.bsl") ? "модуль объекта"
                : normalizedPath.endsWith("/ManagerModule.bsl") ? "модуль менеджера"
                : normalizedPath.endsWith("/Module.bsl") ? "модуль метаданных" : "BSL-модуль";
        String type = objectType(object);
        if ("CommonModule".equals(type)) {
            List<String> contexts = new ArrayList<>();
            addEnabledContext(object, contexts, "isClientManagedApplication", "клиент управляемого приложения");
            addEnabledContext(object, contexts, "isClientOrdinaryApplication", "клиент обычного приложения");
            addEnabledContext(object, contexts, "isServer", "сервер");
            addEnabledContext(object, contexts, "isServerCall", "серверный вызов");
            addEnabledContext(object, contexts, "isExternalConnection", "внешнее соединение");
            List<String> restrictions = new ArrayList<>();
            boolean global = enabledFlag(object, "isGlobal");
            boolean server = enabledFlag(object, "isServer");
            if (global && server) restrictions.add("Глобальный + Сервер запрещено валидатором EDT");
            if (enabledFlag(object, "isPrivileged")) restrictions.add("Привилегированный общий модуль запрещён валидатором EDT");
            return moduleRole + "; контексты общего модуля по модели EDT: "
                    + (contexts.isEmpty() ? "не удалось определить" : String.join(", ", contexts))
                    + (restrictions.isEmpty()
                            ? "; известные проверки валидатора EDT для Global+Server и Privileged конфликтов не выявили"
                            : "; если код переносится в общий модуль расширения: " + String.join("; ", restrictions));
        }
        return moduleRole + " объекта типа " + type
                + "; применимость перехвата дополнительно зависит от контекста исполнения и ограничений платформы";
    }

    static void addEnabledContext(Object object, List<String> contexts, String method, String label) {
        try {
            if (enabledFlag(object, method)) contexts.add(label);
        } catch (ReflectiveOperationException ignored) {
            // Metadata API differs by object type; unavailable flags are omitted.
        }
    }

    static boolean enabledFlag(Object object, String method) throws ReflectiveOperationException {
        return Boolean.TRUE.equals(object.getClass().getMethod(method).invoke(object));
    }

    static String describeAdoptionStatus(Object baseObject, boolean present, IProject extensionProject) {
        var coreBundle = Platform.getBundle("com._1c.g5.v8.dt.core");
        var adopterBundle = Platform.getBundle("com._1c.g5.v8.dt.md.extension");
        if (coreBundle == null || adopterBundle == null) return "проверка заимствования API EDT недоступна";
        var coreContext = coreBundle.getBundleContext();
        var adopterContext = adopterBundle.getBundleContext();
        if (coreContext == null || adopterContext == null) return "проверка заимствования API EDT недоступна";
        org.osgi.framework.ServiceReference<?> managerReference = null;
        org.osgi.framework.ServiceReference<?> adopterReference = null;
        try {
            Class<?> managerType = coreBundle.loadClass("com._1c.g5.v8.dt.core.platform.IV8ProjectManager");
            Class<?> adopterType = adopterBundle.loadClass("com._1c.g5.v8.dt.md.extension.adopt.IModelObjectAdopter");
            Class<?> extensionType = adopterBundle.loadClass("com._1c.g5.v8.dt.core.platform.IExtensionProject");
            managerReference = coreContext.getServiceReference(managerType);
            adopterReference = adopterContext.getServiceReference(adopterType);
            if (managerReference == null || adopterReference == null)
                return "EDT не предоставила сервис проверки заимствования";
            Object manager = coreContext.getService(managerReference);
            Object adopter = adopterContext.getService(adopterReference);
            if (manager == null || adopter == null) return "не удалось получить сервис проверки заимствования EDT";
            Object extension = managerType.getMethod("getProject", IProject.class).invoke(manager, extensionProject);
            if (!extensionType.isInstance(extension)) return "EDT не распознала выбранный проект как расширение";
            Class<?> modelObjectType = adopterBundle.loadClass("org.eclipse.emf.ecore.EObject");
            boolean adoptable = (boolean) adopterType
                    .getMethod("isAdoptable", modelObjectType).invoke(adopter, baseObject);
            if (!present) return adoptable
                    ? "EDT подтверждает возможность заимствования объекта"
                    : "EDT запрещает заимствование объекта";
            boolean adopted = (boolean) adopterType
                    .getMethod("isAdopted", modelObjectType, extensionType)
                    .invoke(adopter, baseObject, extension);
            if (!adopted) return "объект с таким UUID есть в модели расширения, но EDT не подтверждает связь заимствования";
            boolean updatable = (boolean) adopterType
                    .getMethod("isUpdatable", modelObjectType, extensionType)
                    .invoke(adopter, baseObject, extension);
            return updatable ? "EDT подтверждает заимствование; объект доступен для обновления"
                    : "EDT подтверждает заимствование; объект недоступен для штатного обновления";
        } catch (Exception ex) {
            return "EDT не смогла проверить возможность заимствования: " + describeFailure(ex);
        } finally {
            if (adopterReference != null) adopterContext.ungetService(adopterReference);
            if (managerReference != null) coreContext.ungetService(managerReference);
        }
    }

    static String describeAnnotationSupport(IProject extensionProject) {
        var coreBundle = Platform.getBundle("com._1c.g5.v8.dt.core");
        var bslBundle = Platform.getBundle("com._1c.g5.v8.dt.bsl");
        if (coreBundle == null || bslBundle == null) return "проверка версии аннотаций расширения EDT недоступна";
        var context = coreBundle.getBundleContext();
        if (context == null) return "проверка версии аннотаций расширения EDT недоступна";
        org.osgi.framework.ServiceReference<?> managerReference = null;
        try {
            Class<?> managerType = coreBundle.loadClass("com._1c.g5.v8.dt.core.platform.IV8ProjectManager");
            Class<?> v8ProjectType = coreBundle.loadClass("com._1c.g5.v8.dt.core.platform.IV8Project");
            Class<?> moduleExtensionType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.common.IModuleExtensionService");
            managerReference = context.getServiceReference(managerType);
            if (managerReference == null) return "EDT не предоставила сведения о версии проекта";
            Object manager = context.getService(managerReference);
            if (manager == null) return "не удалось получить сведения о версии проекта EDT";
            Object extension = managerType.getMethod("getProject", IProject.class).invoke(manager, extensionProject);
            if (!v8ProjectType.isInstance(extension)) return "EDT не распознала проект как проект расширения";
            Object extensionService = null;
            for (org.eclipse.core.runtime.IConfigurationElement point : Platform.getExtensionRegistry()
                    .getConfigurationElementsFor("com._1c.g5.v8.dt.bsl.bslModuleExtensionService")) {
                org.eclipse.core.runtime.IConfigurationElement[] services = "service".equals(point.getName())
                        ? new org.eclipse.core.runtime.IConfigurationElement[] { point }
                        : point.getChildren("service");
                for (org.eclipse.core.runtime.IConfigurationElement service : services) {
                    Object candidate = service.createExecutableExtension("class");
                    if (moduleExtensionType.isInstance(candidate)) {
                        extensionService = candidate;
                        break;
                    }
                }
                if (extensionService != null) break;
            }
            if (extensionService == null) return "EDT не предоставила сервис проверки аннотаций расширения";
            boolean allowed = (boolean) moduleExtensionType
                    .getMethod("isAnnotationPragmaAllowed", v8ProjectType).invoke(extensionService, extension);
            Object version = v8ProjectType.getMethod("getVersion").invoke(extension);
            Object compatibility = v8ProjectType.getMethod("getCompatibilityMode").invoke(extension);
            Object compatibilityValue = compatibility.getClass().getMethod("getValue").invoke(compatibility);
            return (allowed ? "аннотации перехвата разрешены" : "аннотации перехвата не разрешены")
                    + " для версии платформы " + version + " и режима совместимости " + compatibilityValue
                    + " (проверка правила EDT; это не подтверждает применимость перехвата к данному методу)";
        } catch (Exception ex) {
            return "не удалось проверить версию/режим совместимости аннотаций расширения: " + describeFailure(ex);
        } finally {
            if (managerReference != null) context.ungetService(managerReference);
        }
    }

    static String describeObjectExtensionAvailability(Object baseObject, IProject extensionProject) {
        var coreBundle = Platform.getBundle("com._1c.g5.v8.dt.core");
        var metadataBundle = Platform.getBundle("com._1c.g5.v8.dt.md");
        if (coreBundle == null || metadataBundle == null) return "проверка доступности типа объекта для расширения EDT недоступна";
        var coreContext = coreBundle.getBundleContext();
        var metadataContext = metadataBundle.getBundleContext();
        if (coreContext == null || metadataContext == null) return "проверка доступности типа объекта для расширения EDT недоступна";
        org.osgi.framework.ServiceReference<?> managerReference = null;
        org.osgi.framework.ServiceReference<?> availabilityReference = null;
        try {
            Class<?> managerType = coreBundle.loadClass("com._1c.g5.v8.dt.core.platform.IV8ProjectManager");
            Class<?> projectType = coreBundle.loadClass("com._1c.g5.v8.dt.core.platform.IV8Project");
            Class<?> availabilityType = metadataBundle.loadClass("com._1c.g5.v8.dt.md.availability.IMdObjectAvailability");
            managerReference = coreContext.getServiceReference(managerType);
            availabilityReference = metadataContext.getServiceReference(availabilityType);
            if (managerReference == null || availabilityReference == null)
                return "EDT не предоставила сервис доступности объектов для расширения";
            Object manager = coreContext.getService(managerReference);
            Object availability = metadataContext.getService(availabilityReference);
            if (manager == null || availability == null) return "не удалось получить сервис доступности объектов EDT";
            Object extension = managerType.getMethod("getProject", IProject.class).invoke(manager, extensionProject);
            if (!projectType.isInstance(extension)) return "EDT не распознала проект как проект расширения";
            boolean contextActive = (boolean) managerType.getMethod("isServiceContextActive", projectType)
                    .invoke(manager, extension);
            if (!contextActive) return "проверка типа объекта для расширения недоступна: контекст проекта EDT не активен";
            Object eClass = baseObject.getClass().getMethod("eClass").invoke(baseObject);
            Class<?> eClassType = Platform.getBundle("org.eclipse.emf.ecore").loadClass("org.eclipse.emf.ecore.EClass");
            boolean available = (boolean) availabilityType.getMethod("isAvailable",
                    eClassType, projectType).invoke(availability, eClass, extension);
            Object version = projectType.getMethod("getVersion").invoke(extension);
            return available
                    ? "EDT подтверждает доступность типа объекта " + objectType(baseObject)
                            + " для расширения на версии " + version
                    : "EDT сообщает, что тип объекта " + objectType(baseObject)
                            + " недоступен для расширения на версии " + version;
        } catch (Exception ex) {
            return "не удалось проверить доступность типа объекта для расширения: " + describeFailure(ex);
        } finally {
            if (availabilityReference != null) metadataContext.ungetService(availabilityReference);
            if (managerReference != null) coreContext.ungetService(managerReference);
        }
    }

    static Object loadModuleExtensionService() {
        var bslBundle = Platform.getBundle("com._1c.g5.v8.dt.bsl");
        if (bslBundle == null) return null;
        try {
            Class<?> serviceType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.common.IModuleExtensionService");
            for (org.eclipse.core.runtime.IConfigurationElement point : Platform.getExtensionRegistry()
                    .getConfigurationElementsFor("com._1c.g5.v8.dt.bsl.bslModuleExtensionService")) {
                org.eclipse.core.runtime.IConfigurationElement[] services = "service".equals(point.getName())
                        ? new org.eclipse.core.runtime.IConfigurationElement[] { point }
                        : point.getChildren("service");
                for (org.eclipse.core.runtime.IConfigurationElement service : services) {
                    Object candidate = service.createExecutableExtension("class");
                    if (serviceType.isInstance(candidate)) return candidate;
                }
            }
        } catch (Exception ex) {
            Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID)).warn(
                    "Не удалось получить сервис анализа модулей расширения EDT", ex);
        }
        return null;
    }

    static String describeExistingInterceptions(Object baseObject, Object extensionObject, String path,
            List<BslMethodAnalyzer.MethodChange> changedMethods, Object moduleExtensionService) {
        if (moduleExtensionService == null)
            return "Проверка существующих перехватов недоступна: EDT не предоставила сервис модулей расширения.";
        try {
            Object module = moduleFromObject(extensionObject, path);
            Object baseModule = moduleFromObject(baseObject, path);
            if (module == null) {
                if ("модуль формы".equals(moduleRole(path)) && formDefinitionFromObject(extensionObject, path) != null)
                    return "Целевая форма найдена в расширении, BSL-модуль ещё не создан; "
                            + "существующие перехваты в целевом модуле не найдены.";
                return "Для " + moduleRole(path) + " в модели расширения EDT не найден BSL-модуль; "
                        + "существующие перехваты не проверены.";
            }
            var bslBundle = Platform.getBundle("com._1c.g5.v8.dt.bsl.model");
            Class<?> moduleType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Module");
            if (!moduleType.isInstance(module)) return "EDT вернула неожиданную модель для " + moduleRole(path)
                    + "; существующие перехваты не проверены.";
            boolean isExtensionModule = (boolean) moduleExtensionService.getClass()
                    .getMethod("isExtensionModule", moduleType).invoke(moduleExtensionService, module);
            if (!isExtensionModule) return "EDT не распознала модуль как модуль расширения; "
                    + "пересечения существующих перехватов не проверены.";
            StringBuilder findings = new StringBuilder();
            Class<?> methodType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Method");
            Class<?> functionType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Function");
            Class<?> formalParamType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.FormalParam");
            Class<?> pragmaType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Pragma");
            @SuppressWarnings("unchecked")
            List<Object> baseMethods = baseModule == null ? List.of()
                    : (List<Object>) moduleType.getMethod("getMethods").invoke(baseModule);
            for (BslMethodAnalyzer.MethodChange changed : changedMethods) {
                String methodName = changed.name();
                Object mapped = moduleExtensionService.getClass()
                        .getMethod("getExtensionMethods", moduleType, String.class)
                        .invoke(moduleExtensionService, module, methodName);
                if (!(mapped instanceof Map<?, ?> handlers) || handlers.isEmpty()) continue;
                for (Map.Entry<?, ?> handler : handlers.entrySet()) {
                    Object pragma = handler.getKey();
                    Object extendedMethod = handler.getValue();
                    String pragmaName = (String) pragma.getClass().getMethod("getSymbol").invoke(pragma);
                    String handlerName = (String) methodType.getMethod("getName").invoke(extendedMethod);
                    boolean handlerFunction = functionType.isInstance(extendedMethod);
                    @SuppressWarnings("unchecked")
                    List<Object> parameters = (List<Object>) methodType.getMethod("getFormalParams").invoke(extendedMethod);
                    List<String> handlerModes = new ArrayList<>();
                    for (Object parameter : parameters) handlerModes.add(parameterDescriptor(formalParamType, parameter));
                    @SuppressWarnings("unchecked")
                    List<Object> pragmas = (List<Object>) methodType.getMethod("getPragmas").invoke(extendedMethod);
                    Object targetMethod = null;
                    for (Object candidate : baseMethods) {
                        String candidateName = (String) methodType.getMethod("getName").invoke(candidate);
                        if (candidateName.equalsIgnoreCase(methodName)) { targetMethod = candidate; break; }
                    }
                    String signatureCheck;
                    if (targetMethod == null) {
                        signatureCheck = "метод не найден в текущей модели основной конфигурации; сверка неполная";
                    } else {
                        boolean targetFunction = functionType.isInstance(targetMethod);
                        @SuppressWarnings("unchecked")
                        List<Object> targetParameters = (List<Object>) methodType.getMethod("getFormalParams").invoke(targetMethod);
                        List<String> targetModes = new ArrayList<>();
                        for (Object parameter : targetParameters) targetModes.add(parameterDescriptor(formalParamType, parameter));
                        List<String> handlerDirectives = executionDirectiveNames(pragmas, pragmaType);
                        @SuppressWarnings("unchecked")
                        List<Object> targetPragmas = (List<Object>) methodType.getMethod("getPragmas").invoke(targetMethod);
                        List<String> targetDirectives = executionDirectiveNames(targetPragmas, pragmaType);
                        signatureCheck = handlerFunction == targetFunction && handlerModes.equals(targetModes)
                                && handlerDirectives.equals(targetDirectives)
                                ? "совпали тип, параметры (включая значения по умолчанию) и директивы исполнения"
                                : "отличаются от текущей основной конфигурации: перехват "
                                        + (handlerFunction ? "функция" : "процедура") + " " + handlerModes
                                        + "; объект " + (targetFunction ? "функция" : "процедура") + " " + targetModes
                                        + "; директивы перехвата " + handlerDirectives
                                        + ", объекта " + targetDirectives;
                    }
                    if (findings.length() == 0)
                        findings.append("В целевом расширении уже есть перехваты методов, изменённых в источнике:");
                    findings.append("\n• ").append(methodName).append(" — &").append(pragmaName)
                            .append(" (метод расширения ").append(handlerName).append("; ")
                            .append(signatureCheck).append(')');
                }
            }
            if (findings.length() == 0)
                return "Проверка EDT: для изменённых методов существующие перехваты в целевом модуле не найдены.";
            return findings.append("\nЭто статическая сверка модели EDT; она не подтверждает применимость перехвата платформой. Проверьте способ расширения и результат валидации EDT.").toString();
        } catch (Exception ex) {
            return "Не удалось проверить существующие перехваты EDT: " + describeFailure(ex);
        }
    }

    static List<String> executionDirectiveNames(List<Object> pragmas, Class<?> pragmaType)
            throws ReflectiveOperationException {
        List<String> result = new ArrayList<>();
        for (Object item : pragmas) {
            String symbol = (String) pragmaType.getMethod("getSymbol").invoke(item);
            if (symbol.toLowerCase(java.util.Locale.ROOT).startsWith("на"))
                result.add("&" + symbol.toLowerCase(java.util.Locale.ROOT));
        }
        return result;
    }

    static String parameterDescriptor(Class<?> formalParamType, Object parameter)
            throws ReflectiveOperationException {
        String name = ((String) formalParamType.getMethod("getName").invoke(parameter))
                .toLowerCase(java.util.Locale.ROOT);
        boolean byValue = (boolean) formalParamType.getMethod("isByValue").invoke(parameter);
        Object defaultValue = formalParamType.getMethod("getDefaultValue").invoke(parameter);
        String defaultText = "";
        if (defaultValue != null) {
            var emfBundle = Platform.getBundle("org.eclipse.emf.ecore");
            var xtextBundle = Platform.getBundle("org.eclipse.xtext");
            if (emfBundle == null || xtextBundle == null)
                defaultText = "<неразобрано>";
            else {
                Class<?> eObjectType = emfBundle.loadClass("org.eclipse.emf.ecore.EObject");
                if (!eObjectType.isInstance(defaultValue)) {
                    defaultText = "<неразобрано>";
                } else {
                    Class<?> nodeUtilsType = xtextBundle.loadClass("org.eclipse.xtext.nodemodel.util.NodeModelUtils");
                    Object node = nodeUtilsType.getMethod("getNode", eObjectType).invoke(null, defaultValue);
                    defaultText = node == null ? "<неразобрано>"
                            : ((String) node.getClass().getMethod("getText").invoke(node)).strip();
                }
            }
        }
        return name + ":" + byValue + ":" + defaultText;
    }

    static Object moduleFromObject(Object object, String path) {
        try {
            String role = moduleRole(path);
            if ("модуль объекта".equals(role))
                return object.getClass().getMethod("getObjectModule").invoke(object);
            if ("модуль менеджера".equals(role))
                return object.getClass().getMethod("getManagerModule").invoke(object);
            if ("модуль формы".equals(role)) {
                Object form = formDefinitionFromObject(object, path);
                return form == null ? null : form.getClass().getMethod("getModule").invoke(form);
            }
            return object.getClass().getMethod("getModule").invoke(object);
        } catch (ReflectiveOperationException ex) {
            return null;
        }
    }

    static Object formDefinitionFromObject(Object object, String path) {
        if (object == null) return null;
        try {
            // resolveByPath normally returns the concrete *Form metadata object,
            // which owns an AbstractForm via getForm().
            try {
                Object definition = object.getClass().getMethod("getForm").invoke(object);
                if (definition != null) return definition;
            } catch (NoSuchMethodException ignored) {
                // Older/model variants may resolve the owning document instead.
            }
            String[] parts = path.replace('\\', '/').split("/");
            String formName = null;
            for (int i = 0; i + 1 < parts.length; i++) {
                if ("forms".equalsIgnoreCase(parts[i]) || "form".equalsIgnoreCase(parts[i])) {
                    formName = parts[i + 1];
                    break;
                }
            }
            if (formName == null) return null;
            Object value = object.getClass().getMethod("getForms").invoke(object);
            if (!(value instanceof Iterable<?> forms)) return null;
            Object match = null;
            for (Object form : forms) {
                Object name = form.getClass().getMethod("getName").invoke(form);
                if (!(name instanceof String candidate) || !candidate.equalsIgnoreCase(formName)) continue;
                if (match != null) return null;
                match = form;
            }
            return match;
        } catch (ReflectiveOperationException ex) {
            return null;
        }
    }

    static String moduleRole(String path) {
        String normalized = path.replace('\\', '/');
        if (normalized.endsWith("/ObjectModule.bsl")) return "модуль объекта";
        if (normalized.endsWith("/ManagerModule.bsl")) return "модуль менеджера";
        if (normalized.contains("/Forms/") || normalized.contains("/Form/")) return "модуль формы";
        return "BSL-модуль";
    }

    static IProject selectedProject(ExecutionEvent event) {
        Object selection = HandlerUtil.getCurrentSelection(event);
        if (!(selection instanceof IStructuredSelection structured) || structured.isEmpty()) return null;
        Object element = structured.getFirstElement();
        if (element instanceof IProject project) return project;
        return element instanceof IAdaptable adaptable ? adaptable.getAdapter(IProject.class) : null;
    }


    static boolean isDevelopmentBranch(String branch) {
        String normalized = branch.toLowerCase(Locale.ROOT);
        return normalized.equals("dev") || normalized.endsWith("-dev") || normalized.endsWith("/dev");
    }

    static String suggestedTaskSource(String targetBranch, List<String> branches) {
        Matcher target = Pattern.compile("^ext\\d+/(AFLT-.+)$").matcher(targetBranch);
        if (!target.matches()) return null;
        String expected = "feature/" + target.group(1);
        return branches.stream().filter(branch -> branch.equalsIgnoreCase(expected)).findFirst().orElse(null);
    }

    static List<String> listBranches(Path root) throws IOException, InterruptedException {
        return LocalGit.branches(root);
    }

    static List<String> compilationContext(String text, int line) throws IOException {
        List<String> stack = new ArrayList<>();
        for (String raw : text.lines().limit(line - 1L).toList()) {
            String directive = raw.replace("\ufeff", "").strip();
            if (!directive.startsWith("#")) continue;
            String key = directive.substring(1).strip().split("\\s+", 2)[0].toLowerCase(java.util.Locale.ROOT);
            switch (key) {
                case "если", "if" -> stack.add(directive);
                case "иначе", "иначеесли", "else", "elsif" -> {
                    if (stack.isEmpty()) throw new IOException("Нарушена вложенность препроцессора");
                    stack.set(stack.size() - 1, "");
                }
                case "конецесли", "endif" -> {
                    if (stack.isEmpty()) throw new IOException("Лишний #КонецЕсли");
                    stack.remove(stack.size() - 1);
                }
            }
        }
        if (stack.contains("")) throw new IOException("Метод внутри #Иначе требует ручного переноса.");
        return List.copyOf(stack);
    }

    static List<String> generationContext(String module,int line) throws IOException {
        List<String> context=new ArrayList<>(compilationContext(module,line));
        List<String> regions=new ArrayList<>();
        for(String row:module.lines().limit(line-1L).toList()) {
            String[] tokens=row.replace("\ufeff","").strip().split("\\s+",3);
            if (tokens[0].equalsIgnoreCase("#Область") && tokens.length>1) regions.add(tokens[1]);
            if (tokens[0].equalsIgnoreCase("#КонецОбласти") && !regions.isEmpty()) regions.remove(regions.size()-1);
        }
        String selected="СлужебныеПроцедурыИФункции";
        for (String region:regions) {
            if (region.matches("(?iu)ОбработчикиСобытий(?:Формы|Элементов[\\p{L}\\p{N}_]*)?|ОбработчикиКомандФормы|ПрограммныйИнтерфейс|СлужебныйПрограммныйИнтерфейс|СлужебныеПроцедурыИФункции")) {
                selected=region;
                break;
            }
        }
        context.add("#Область "+selected);
        return List.copyOf(context);
    }

    static String extensionPrefix(IProject project) {
        try (var stream = project.getFile("src/Configuration/Configuration.mdo").getContents()) {
            var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var nodes = factory.newDocumentBuilder().parse(stream).getElementsByTagName("namePrefix");
            String prefix = nodes.getLength() == 1 ? nodes.item(0).getTextContent().strip() : "";
            return prefix.matches("[\\p{L}_][\\p{L}\\p{N}_]*") ? prefix : "";
        } catch (Exception ex) { return ""; }
    }

    static String chooseDiffBase(Path root) throws IOException, InterruptedException {
        List<String> branches = listBranches(root);
        if (branches.contains("axioma-dev")) return "refs/heads/axioma-dev";
        if (branches.contains("dev")) return "refs/heads/dev";
        throw new IOException("Не найдена внутренняя локальная ветка axioma-dev или dev.");
    }

    static String taskBase(Path root, String dev, String tip, IProgressMonitor monitor)
            throws IOException, InterruptedException {
        return LocalGit.taskBase(root, dev, tip, monitor);
    }

    static String extensionBranchName(String currentBranch, String sourceBranch) {
        Matcher existing = Pattern.compile("^ext\\d+/(AFLT-.+)$").matcher(currentBranch);
        if (existing.matches() && sourceBranch.equals("feature/" + existing.group(1))) return currentBranch;
        Matcher release = Pattern.compile("^release/(?:\\d+\\.)*(\\d+)$").matcher(currentBranch);
        if (!release.matches() || !sourceBranch.startsWith("feature/AFLT-")) return null;
        String candidate = "ext" + release.group(1) + "/" + sourceBranch.substring("feature/".length());
        if (currentBranch.equals(candidate)) return currentBranch;
        return candidate;
    }

    static void borrowObjects(IProject extensionProject, List<Change> missing,
            IProgressMonitor monitor) throws Exception {
        var coreBundle = Platform.getBundle("com._1c.g5.v8.dt.core");
        var adopterBundle = Platform.getBundle("com._1c.g5.v8.dt.md.extension");
        if (coreBundle == null || adopterBundle == null) throw new IOException("Сервисы расширений EDT недоступны.");
        Class<?> managerType = coreBundle.loadClass("com._1c.g5.v8.dt.core.platform.IV8ProjectManager");
        Class<?> adopterType = adopterBundle.loadClass("com._1c.g5.v8.dt.md.extension.adopt.IModelObjectAdopter");
        var managerContext = coreBundle.getBundleContext();
        var managerReference = managerContext.getServiceReference(managerType);
        if (managerReference == null) throw new IOException("EDT не зарегистрировал IV8ProjectManager.");
        Object manager = managerContext.getService(managerReference);
        if (manager == null) throw new IOException("Не удалось получить IV8ProjectManager.");
        try {
            Object extension = managerType.getMethod("getProject", IProject.class).invoke(manager, extensionProject);
            Class<?> extensionType = adopterBundle.loadClass("com._1c.g5.v8.dt.core.platform.IExtensionProject");
            if (!extensionType.isInstance(extension)) throw new IOException("Проект не распознан EDT как проект расширения.");
            var adopterContext = adopterBundle.getBundleContext();
            var adopterReference = adopterContext.getServiceReference(adopterType);
            if (adopterReference == null) throw new IOException("EDT не зарегистрировала IModelObjectAdopter.");
            Object adopter = adopterContext.getService(adopterReference);
            if (adopter == null) throw new IOException("Не удалось получить IModelObjectAdopter.");
            try {
                Class<?> modelObjectType = adopterBundle.loadClass("org.eclipse.emf.ecore.EObject");
                List<Object> objects = new ArrayList<>();
                for (Change change : missing) {
                    if (monitor.isCanceled()) throw new InterruptedException("Заимствование отменено пользователем.");
                    if (change.modelObject == null) throw new IOException("Не найден объект модели: " + change.path);
                    if (!modelObjectType.isInstance(change.modelObject))
                        throw new IOException("Объект не распознан EDT как EObject: " + change.path);
                    objects.add(change.modelObject);
                }
                if (monitor.isCanceled()) throw new InterruptedException("Заимствование отменено пользователем.");
                adopterType.getMethod("adoptAndAttach", List.class, extensionType, IProgressMonitor.class)
                        .invoke(adopter, objects, extension, monitor);
            } finally { adopterContext.ungetService(adopterReference); }
        } finally { managerContext.ungetService(managerReference); }
    }

    static Branch currentBranch(Path root) throws IOException, InterruptedException {
        String name = LocalGit.current(root);
        if (!name.isEmpty()) return new Branch(name, name);
        String hash = LocalGit.commit(root,"HEAD").substring(0,10);
        return new Branch("HEAD", "без активной ветки (коммит " + hash + ")");
    }

    static Path findGitRoot(Path start) throws IOException, InterruptedException {
        Path current = start.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) return current;
            current = current.getParent();
        }
        throw new IOException("Проект не находится внутри Git worktree.");
    }

    static List<Change> readChanges(Path root, String base, String source, String methodBase,
            String projectPrefix,
            IProgressMonitor monitor)
            throws IOException, InterruptedException {
        return readChanges(root,base,source,methodBase,projectPrefix,monitor,Map.of());
    }

    static List<Change> readChanges(Path root,String base,String source,String methodBase,String projectPrefix,
            IProgressMonitor monitor,Map<String,String> decisions) throws IOException,InterruptedException {
        monitor.subTask("Сравнение деревьев Git");
        var files = LocalGit.changes(root,base,source,projectPrefix,monitor);
        monitor.worked(50);
        long bslCount = files.stream().filter(f -> f.path().endsWith(".bsl")).count();
        Dependencies dependencies = new Dependencies(root.resolve(projectPrefix),
                files.stream().map(LocalGit.FileChange::path).toList());
        monitor.worked(100);
        List<Change> changes = new ArrayList<>();
        String projectDir=projectPrefix.isBlank()?"":projectPrefix+"/";
        Map<String,String> requiredObjects=new LinkedHashMap<>();
        int analyzedBsl = 0;
        int reportedAnalysisWork = 0;
        for (var file : files) {
            String status = file.status();
            String path = file.path();
            String kind = classify(path);
            String diff = file.diff();
            Map<Integer, List<String>> guards = new LinkedHashMap<>();
            boolean included=false,partialAst=false;
            String methodAnalysis = "";
            List<BslMethodAnalyzer.MethodChange> changedMethods = List.of();
            if (path.endsWith(".bsl")) {
                analyzedBsl++;
                monitor.subTask("Разбор методов BSL (" + analyzedBsl + " из " + (int) bslCount + "): " + path);
                if ("M".equals(status)) {
                    try {
                        String baseText = LocalGit.read(root, base, path, monitor);
                        String targetText = LocalGit.read(root, methodBase, path, monitor);
                        String sourceText = LocalGit.read(root, source, path, monitor);
                        MergeTextResult merged = mergeText(root, monitor, targetText, baseText, sourceText);
                        if (!merged.clean() && decisions.containsKey(path))
                            merged=new MergeTextResult(true,decisions.get(path));
                        if (!merged.clean()) {
                            methodAnalysis = "Трёхстороннее слияние конфликтует: основной проект целевой ветки "
                                    + "и feature-ветка изменили пересекающиеся участки. Черновик для файла не сформирован; "
                                    + "сначала требуется ручное согласование.";
                        } else if (!decisions.containsKey(path) && merged.text().replace("\r\n","\n").equals(targetText.replace("\r\n","\n"))) {
                            included=true;
                            methodAnalysis="После трёхстороннего слияния код основной конфигурации не изменился.";
                        } else {
                            if(decisions.containsKey(path) && merged.text().equals(targetText.replace("\r\n","\n"))) {
                                methodAnalysis="Сохранён код релиза по решению разработчика.";
                            } else {
                                BslMethodAnalyzer.Result taskAnalysis = BslMethodAnalyzer.compare(baseText, sourceText);
                                BslMethodAnalyzer.Result transferAnalysis = BslMethodAnalyzer.compare(targetText, merged.text());
                                changedMethods = BslMethodAnalyzer.restoreSourceFormatting(merged.text(), transferAnalysis.methods());
                                BslMethodAnalyzer.verifyChanges(targetText,merged.text(),changedMethods);
                                partialAst=transferAnalysis.baseHasSyntaxErrors() || transferAnalysis.sourceHasSyntaxErrors();
                                for (var method : changedMethods) {
                                    if (method.newLine() < 1) continue;
                                    List<String> context = compilationContext(merged.text(), method.newLine());
                                    if (method.oldLine() > 0 && !context.equals(compilationContext(targetText, method.oldLine())))
                                        throw new IOException("Изменились условия компиляции метода " + method.name());
                                    guards.put(method.newLine(), generationContext(merged.text(),method.newLine()));
                                }
                                methodAnalysis = (decisions.containsKey(path)?"Пересечения согласованы. ":"Трёхстороннее слияние без конфликтов. ")+"Дельта задачи (предок → feature):\n"
                                        + BslMethodAnalyzer.describe(taskAnalysis)
                                        + "\nИзменения для переноса (основной проект целевой ветки → результат слияния):\n"
                                        + BslMethodAnalyzer.describe(new BslMethodAnalyzer.Result(changedMethods,
                                                transferAnalysis.baseDirectives(), transferAnalysis.sourceDirectives(),
                                                transferAnalysis.baseHasSyntaxErrors(), transferAnalysis.sourceHasSyntaxErrors(),
                                                transferAnalysis.syntaxErrorDetails()));
                            }
                        }
                    } catch (InterruptedException ex) {
                        throw ex;
                    } catch (Exception ex) {
                        changedMethods = List.of();
                        methodAnalysis = "AST-анализ BSL недоступен: " + describeFailure(ex);
                    }
                } else {
                    methodAnalysis = "Статус файла «" + status
                            + "»: сопоставление методов возможно только для изменения существующего файла.";
                }
                int report = 100 * analyzedBsl / Math.max((int) bslCount, 1);
                monitor.worked(report - reportedAnalysisWork);
                reportedAnalysisWork = report;
            }
            PropertyTransfer.Plan properties = null;
            if ("M".equals(status) && propertyFile(path) && !path.contains("/Roles/")) {
                try {
                    properties = PropertyTransfer.plan(LocalGit.read(root, base, path, monitor),
                            LocalGit.read(root, source, path, monitor),
                            LocalGit.read(root, methodBase, path, monitor), path.endsWith(".form"),
                            path.substring(projectDir.length()),
                            relative->LocalGit.read(root,source,projectDir+relative,monitor),
                            relative->LocalGit.read(root,methodBase,projectDir+relative,monitor));
                    if (monitor.isCanceled() || Thread.currentThread().isInterrupted())
                        throw new InterruptedException("Анализ связей отменён.");
                    included=properties.included();
                    if(included)methodAnalysis=properties.reason();
                    for (String ref:properties.links().references().keySet())
                        requiredObjects.put(projectDir+MetadataLinks.path(ref),ref);
                } catch (IOException ex) {
                    properties = new PropertyTransfer.Plan(List.of(), "Не удалось получить три версии файла. " + ex.getMessage());
                }
            }
            String review=dependencies.check(changedMethods);
            if (RightsReview.role(path)) {
                review=RightsReview.describe(LocalGit.readOptional(root,base,path,monitor),
                        LocalGit.readOptional(root,source,path,monitor),LocalGit.readOptional(root,methodBase,path,monitor));
                kind="Изменения прав роли — сверить вручную";
            }
            changes.add(new Change(status, path, kind, "Модель EDT не проверена", diff, null, null,
                    methodAnalysis, changedMethods, guards, properties, review, included, partialAst));
        }
        for (Change c:changes) requiredObjects.remove(c.path);
        requiredObjects.forEach((path,ref)->changes.add(new Change("Связь",path,
                "Связанный объект "+ref,"Модель EDT не проверена","",null,null,"",List.of(),Map.of(),null,
                "Объект нужен для ссылочного типа "+ref+". Если он отсутствует, используйте «Заимствовать объекты…». "
                +"Код объекта не переносится.")));
        monitor.worked(100 - reportedAnalysisWork);
        return changes;
    }

    static MergeTextResult mergeText(Path root, IProgressMonitor monitor,
            String targetText, String baseText, String sourceText) throws IOException, InterruptedException {
        String merged = LocalGit.merge(targetText,baseText,sourceText,monitor);
        return new MergeTextResult(merged!=null, merged==null ? "" : merged);
    }

    private record MergeTextResult(boolean clean, String text) { }

    static boolean propertyFile(String path) {
        return path.endsWith(".mdo") || path.endsWith("/Form.form") && !path.contains("/BaseForm/");
    }

    static String classify(String path) {
        if (path.endsWith(".bsl")) return "Модуль BSL — определить подходящий механизм расширения";
        if (path.endsWith(".form") || path.endsWith(".form.xml")) return "Форма — проверить заимствование и состав изменений";
        if (path.endsWith(".mdo")) return "Метаданные — проверить тип объекта и связи";
        if (path.endsWith(".mdo.xml")) return "Метаданные — проверить тип объекта и связи";
        return "Прочий файл — определить вручную";
    }

    static class MigrationEngine {
        final String handlerPrefix;
        final Path gitRoot;
        final Branch target;
        final String targetCommit;
        final String diffBase;
        final String source, sourceCommit;
        final String extensionBranch;
        final IProject baseProject;
        final IProject extensionProject;
        final List<Change> changes;
        MigrationEngine(Path gitRoot, Branch target,
                String targetCommit, String diffBase, String source, String sourceCommit, String extensionBranch, IProject baseProject,
                IProject extensionProject, List<Change> changes) {
            this.gitRoot = gitRoot;
            this.target = target;
            this.targetCommit = targetCommit;
            this.diffBase = diffBase;
            this.source = source;
            this.sourceCommit=sourceCommit;
            this.extensionBranch = extensionBranch;
            this.baseProject = baseProject;
            this.extensionProject = extensionProject;
            this.handlerPrefix = extensionPrefix(extensionProject);
            this.changes = changes;
        }

        static Map<String,List<String>> dependencies(List<Change> changes,
                Map<String,List<BslMethodAnalyzer.MethodChange>> selected) throws IOException {
            Map<String,List<BslMethodAnalyzer.MethodChange>> methods=new LinkedHashMap<>();
            for (Change c:changes) methods.put(c.path,c.changedMethods);
            var dependencyGraph=Dependencies.graph(methods,selected);
            Map<String,String> sources=new LinkedHashMap<>();
            for (Change c:changes) if (c.path.endsWith(".bsl"))
                sources.put(c.path,selected.getOrDefault(c.path,List.of()).stream().map(BslMethodAnalyzer.MethodChange::sourceText)
                        .collect(java.util.stream.Collectors.joining("\n")));
            for (Change c:changes) if (c.properties!=null && !c.properties.additions().isEmpty()) {
                var names=new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
                for (var addition:c.properties.additions()) names.addAll(addition.names());
                if (!c.properties.handlers().isEmpty()) {
                    String module=c.path.substring(0,c.path.lastIndexOf('/')+1)+"Module.bsl";
                    var handlers=c.properties.handlers();
                    if (selected.containsKey(c.path)) {
                        for(var method:methods.getOrDefault(module,List.of()))
                            if (handlers.stream().anyMatch(method.name()::equalsIgnoreCase)
                                    && !selected.getOrDefault(module,List.of()).contains(method))
                                throw new IOException("Отметьте обработчик формы "+method.name()+".");
                    }
                    Dependencies.linkFormHandlers(dependencyGraph,c.path,handlers,
                            methods.getOrDefault(module,List.of()).stream()
                                    .map(BslMethodAnalyzer.MethodChange::name).toList());
                    // Command and button names often coincide with the procedure declaration.
                    for (String handler:handlers) names.remove(handler);
                }
                Dependencies.linkStructure(dependencyGraph,c.path,names,sources);
                for (var binding:c.properties.links().bindings()) {
                    String relative=c.properties.relative();
                    String owner=c.path.substring(0,c.path.length()-relative.length())+binding.ownerPath();
                    if (binding.adopted()==null && changes.stream().anyMatch(x->x.path.equals(owner)
                            && x.properties!=null && x.properties.additions().stream().anyMatch(a->
                                a.tag().equals("attributes") && binding.path().endsWith("."+a.name())))) {
                        var required=new LinkedHashSet<>(dependencyGraph.getOrDefault(c.path,List.of()));
                        required.add(owner);
                        dependencyGraph.put(c.path,List.copyOf(required));
                    }
                }
            }
            return dependencyGraph;
        }
        static List<TaskUpdate.Part> renderParts(List<BslMethodAnalyzer.MethodChange> drafts,
                Map<Integer,List<String>> guards, String handlerPrefix, String marker, Map<String,String> choices) {
            List<TaskUpdate.Part> parts=new ArrayList<>();
            for (var method : drafts) {
                String choice=choices.getOrDefault(method.name(),"");
                StringBuilder result = new StringBuilder();
                List<String> context = guards.get(method.newLine());
                if (context == null) return List.of();
                for (String guard : context) result.append(guard).append('\n');
                StringBuilder text = new StringBuilder();
                if (LocalMethods.eligible(method)) {
                    text.append("// ").append(marker).append('\n');
                    for (String directive : method.sourceExecutionDirectives())
                        text.append(canonicalDirective(directive)).append('\n');
                    text.append(method.sourceText().stripTrailing()).append("\n// ").append(marker);
                } else if (choice.equals("Вместо") || choice.equals("ИзменениеИКонтроль")
                        || isInsteadRecommendation(method) || isChangeControlRecommendation(method)) {
                    String body = choice.equals("Вместо") || hasPreprocessorStructure(method.sourceText()) ? "" : renderChangeControlMethod(method, marker);
                    if (choice.equals("Вместо") || body.isBlank() && choice.isEmpty()) {
                        body = renderInsteadMethod(method);
                        if (body.isBlank()) return List.of();
                        body = markReplacement(method,body,marker);
                    }
                    Matcher declaration = Pattern.compile("(?imu)^(\\h*(?:Процедура|Функция)\\h+)"
                            + Pattern.quote(method.name()) + "(?=\\h*\\()").matcher(body);
                    if (!declaration.find()) return List.of();
                    text.append(declaration.replaceFirst("$1" + handlerPrefix + method.name()));
                } else {
                    appendBoundaryDrafts(text, method, marker, handlerPrefix);
                }
                if (text.isEmpty()) return List.of();
                result.append(text.toString().stripTrailing()).append('\n');
                for (int i=context.size()-1;i>=0;i--)
                    result.append(context.get(i).startsWith("#Область ") ? "#КонецОбласти\n" : "#КонецЕсли\n");
                result.append('\n');
                parts.add(new TaskUpdate.Part(method,LocalMethods.rewrite(result.toString(), drafts, handlerPrefix)));
            }
            return List.copyOf(parts);
        }

        static String markReplacement(BslMethodAnalyzer.MethodChange method,String body,String marker) {
            String[] before=method.baseText().lines().toArray(String[]::new);
            String[] after=method.sourceText().lines().toArray(String[]::new);
            String whole="// "+marker+"\n"+body+"\n// "+marker;
            if ((long)before.length*after.length>2_000_000L || !sameMethodHeader(before,after)
                    || hasPreprocessorStructure(method.sourceText())) return whole;
            int at=body.indexOf(after[0]);
            if (at<0) return whole;
            StringBuilder result=new StringBuilder(body.substring(0,at));
            boolean inserting=false,marked=false;
            String tag="";
            for (LineEdit edit:lineEdits(before,after)) {
                if (edit.kind=='-') continue;
                if (edit.kind=='+' && !inserting) {
                    if (edit.line.stripLeading().startsWith("|")) return whole;
                    tag=leadingWhitespace(edit.line)+"// "+marker+"\n";
                    result.append(tag);
                    inserting=marked=true;
                } else if (edit.kind==' ' && inserting) {
                    if (edit.line.stripLeading().startsWith("|")) return whole;
                    result.append(tag);
                    inserting=false;
                }
                result.append(edit.line).append('\n');
            }
            return inserting || !marked ? whole : result.toString().stripTrailing();
        }

        static String renderInsteadMethod(BslMethodAnalyzer.MethodChange method) {
            String sourceText = normalizeDraftLineEndings(method.sourceText());

            String[] lines = sourceText.split("\n", -1);
            int insertAt = 0;
            while (insertAt < lines.length) {
                String trimmed = lines[insertAt].trim();
                if (trimmed.isEmpty()) { insertAt++; continue; }
                if (trimmed.matches("(?iu)&На[\\p{L}0-9_]+")) { insertAt++; continue; }
                break;
            }
            if (sourceText.lines().count()<2) return "";
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < insertAt; i++) result.append(lines[i]).append('\n');
            for (String directive : method.sourceExecutionDirectives()) {
                boolean alreadyPresent = java.util.Arrays.stream(lines, 0, insertAt)
                        .map(String::trim).anyMatch(line -> line.equalsIgnoreCase(directive));
                if (!alreadyPresent) result.append(canonicalDirective(directive)).append('\n');
            }
            result.append("&Вместо(\"").append(method.name()).append("\")\n");
            for (int i = insertAt; i < lines.length; i++) {
                result.append(lines[i]);
                if (i + 1 < lines.length) result.append('\n');
            }
            return result.toString();
        }

        /**
         * Some EDT/Xtext recovery paths return a method node with whitespace
         * normalized to one physical line. Restore readable statement breaks
         * for the preview and generated draft. Semicolons inside strings and
         * comments are left untouched.
         */
        static String normalizeDraftLineEndings(String text) {
            return text.replace("\r\n", "\n").replace('\r', '\n')
                    .replace('\u0085', '\n').replace('\u2028', '\n').replace('\u2029', '\n');
        }

        static String renderChangeControlMethod(BslMethodAnalyzer.MethodChange method, String marker) {
            String baseText = method.baseText().replace("\r\n", "\n").replace('\r', '\n');
            String sourceText = method.sourceText().replace("\r\n", "\n").replace('\r', '\n');
            String[] base = trimTrailingEmptyLines(baseText.split("\n", -1));
            String[] source = trimTrailingEmptyLines(sourceText.split("\n", -1));
            if (base.length < 3 || source.length < 3 || base.length > 3000 || source.length > 3000)
                return "";
            if ((long) base.length * source.length > 2_000_000L) return "";
            if (!method.baseDescription().split(";", 2)[0]
                    .equals(method.sourceDescription().split(";", 2)[0])) return "";
            if (sameMethodHeader(base, source) == false) return "";
            List<LineEdit> edits = lineEdits(base, source);
            if (edits == null || edits.stream().noneMatch(edit -> edit.kind != ' ')) return "";
            StringBuilder output = new StringBuilder();
            for (String directive : method.sourceExecutionDirectives()) output.append(canonicalDirective(directive)).append('\n');
            int header = -1;
            Pattern methodDeclaration = Pattern.compile("(?iu)^\\s*(?:(?:Асинх)\\s+)?(?:Процедура|Функция)\\s+");
            for (int position = 0; position < edits.size();) {
                LineEdit edit = edits.get(position);
                if (header < 0 && edit.kind == ' ' && methodDeclaration.matcher(edit.line).find()) {
                    header = 1;
                    output.append("&ИзменениеИКонтроль(\"").append(method.name()).append("\")\n");
                }
                if (edit.kind == ' ') {
                    output.append(edit.line).append('\n');
                    position++;
                    continue;
                }
                if (edit.line.isBlank() && edit.kind == '-') {
                    // Whitespace-only differences do not need control markers and
                    // are ignored by the platform's applicability comparison.
                    output.append('\n');
                    position++;
                    continue;
                }
                List<String> removed = new ArrayList<>();
                List<String> inserted = new ArrayList<>();
                while (position < edits.size() && edits.get(position).kind != ' ') {
                    edit = edits.get(position++);
                    if (edit.kind == '-') removed.add(edit.line);
                    else if (edit.kind == '+') inserted.add(edit.line);
                }
                if (removed.size() + inserted.size() > 100) return "";
                String removedText = String.join("\n", removed);
                String insertedText = String.join("\n", inserted);
                if (hasPreprocessorStructure(removedText) || hasPreprocessorStructure(insertedText)) return "";
                if (!removed.isEmpty()) {
                    String indent = leadingWhitespace(removedText);
                    output.append(indent).append("#Удаление\n").append(removedText).append('\n')
                            .append(indent).append("#КонецУдаления\n");
                }
                if (inserted.isEmpty() && !removed.isEmpty() && output.indexOf("#Вставка")<0
                        && edits.subList(position, edits.size()).stream().noneMatch(e -> e.kind=='+')) {
                    insertedText = leadingWhitespace(removedText)+"// Удалено по задаче";
                    inserted.add(insertedText);
                }
                if (!inserted.isEmpty()) {
                    String indent = leadingWhitespace(insertedText);
                    output.append(indent).append("#Вставка\n")
                            .append(indent).append("// ").append(marker).append('\n')
                            .append(insertedText).append('\n')
                            .append(indent).append("// ").append(marker).append('\n')
                            .append(indent).append("#КонецВставки\n");
                }
            }
            if (header < 0 || output.indexOf("#Вставка") == -1) return "";
            return output.toString();
        }

        static String[] trimTrailingEmptyLines(String[] lines) {
            int end = lines.length;
            while (end > 0 && lines[end - 1].isEmpty()) end--;
            return java.util.Arrays.copyOf(lines, end);
        }

        static boolean sameMethodHeader(String[] left, String[] right) {
            Pattern declaration = Pattern.compile("(?iu)^\\s*(?:(?:Асинх)\\s+)?(?:Процедура|Функция)\\s+");
            String leftHeader = java.util.Arrays.stream(left).filter(line -> declaration.matcher(line).find())
                    .findFirst().orElse("").trim();
            String rightHeader = java.util.Arrays.stream(right).filter(line -> declaration.matcher(line).find())
                    .findFirst().orElse("").trim();
            return !leftHeader.isBlank() && leftHeader.equalsIgnoreCase(rightHeader);
        }

        static List<LineEdit> lineEdits(String[] left, String[] right) {
            int n = left.length, m = right.length;
            int[][] lcs = new int[n + 1][m + 1];
            for (int i = n - 1; i >= 0; i--) {
                for (int j = m - 1; j >= 0; j--)
                lcs[i][j] = sameCodeLine(left[i], right[j]) ? lcs[i + 1][j + 1] + 1
                            : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
            List<LineEdit> edits = new ArrayList<>();
            int i = 0, j = 0;
            while (i < n || j < m) {
                if (i < n && j < m && sameCodeLine(left[i], right[j])) {
                    edits.add(new LineEdit(' ', left[i++])); j++;
                } else if (i < n && (j == m || lcs[i + 1][j] >= lcs[i][j + 1])) {
                    edits.add(new LineEdit('-', left[i++]));
                } else {
                    edits.add(new LineEdit('+', right[j++]));
                }
            }
            return edits;
        }

        static boolean sameCodeLine(String left, String right) {
            return left.equals(right) || left.isBlank() && right.isBlank()
                    || left.stripLeading().equals(right.stripLeading()) && !left.stripLeading().startsWith("|");
        }

        static String canonicalDirective(String directive) {
            String normalized = directive == null ? "" : directive.trim().toLowerCase(java.util.Locale.ROOT);
            return switch (normalized) {
                case "&насервере" -> "&НаСервере";
                case "&насерверебезконтекста" -> "&НаСервереБезКонтекста";
                case "&наклиенте" -> "&НаКлиенте";
                case "&наклиентенасервере" -> "&НаКлиентеНаСервере";
                case "&наклиентенасерверебезконтекста" -> "&НаКлиентеНаСервереБезКонтекста";
                case "&насерверенаклиенте" -> "&НаСервереНаКлиенте";
                default -> directive;
            };
        }

        record LineEdit(char kind, String line) { }

        static String leadingWhitespace(String text) {
            if (text == null || text.isEmpty()) return "";
            for (String line : text.split("\\n")) {
                if (line.isBlank()) continue;
                int index = 0;
                while (index < line.length() && (line.charAt(index) == ' ' || line.charAt(index) == '\t')) index++;
                return line.substring(0, index);
            }
            return "";
        }

        String taskMarker() {
            Matcher matcher = Pattern.compile("AFLT-(\\d+)", Pattern.CASE_INSENSITIVE).matcher(source);
            return matcher.find() ? "AFLT-" + matcher.group(1) : null;
        }

        IFile targetModuleFile(Change change) {
            try {
                Path basePath = baseProject.getLocation().toFile().toPath().toAbsolutePath().normalize();
                Path relativeProject = gitRoot.toAbsolutePath().normalize().relativize(basePath);
                String prefix = relativeProject.toString().replace('\\', '/');
                String path = change.path.replace('\\', '/');
                if (!prefix.isBlank()) {
                    if (!path.startsWith(prefix + "/")) return null;
                    path = path.substring(prefix.length() + 1);
                }
                IFile file = extensionProject.getFile(path);
                // A form module is commonly absent until the first extension
                // interception is written. Eclipse may report a phantom IFile as
                // read-only, so only enforce the workspace flag for existing files.
                return (!file.exists() || !file.isReadOnly()) && targetFileMatchesObject(change, file) ? file : null;
            } catch (Exception ex) {
                return null;
            }
        }

        boolean targetFileMatchesObject(Change change, IFile file) throws IOException {
            if (change.modelUuid == null || file.getLocation() == null) return false;
            Path root = extensionProject.getLocation().toFile().toPath().toAbsolutePath().normalize();
            Path directory = file.getLocation().toFile().toPath().toAbsolutePath().normalize().getParent();
            Set<String> expectedUuids = new LinkedHashSet<>();
            expectedUuids.add(change.modelUuid.toString().toLowerCase(java.util.Locale.ROOT));
            if (!directory.startsWith(root)) return false;
            if ("Forms".equalsIgnoreCase(directory.getParent().getFileName().toString())) {
                Path owner = directory.getParent().getParent();
                Path metadata = owner.resolve(owner.getFileName() + ".mdo");
                return owner.startsWith(root) && Files.isRegularFile(metadata)
                        && change.modelUuid.equals(StructureTransfer.formUuid(Files.readString(metadata),
                                directory.getFileName().toString(), true));
            }
            for (int depth = 0; depth < 6 && directory != null && directory.startsWith(root); depth++) {
                try (var candidates = Files.newDirectoryStream(directory, "*.mdo")) {
                    for (Path candidate : candidates) {
                        String contents = Files.readString(candidate, StandardCharsets.UTF_8)
                                .toLowerCase(java.util.Locale.ROOT);
                        for (String expectedUuid : expectedUuids)
                            if (contents.contains(expectedUuid)) return true;
                    }
                }
                if (directory.equals(root)) break;
                directory = directory.getParent();
            }
            return false;
        }

        static Object eContainer(Object object) {
            if (object == null) return null;
            try { return object.getClass().getMethod("eContainer").invoke(object); }
            catch (ReflectiveOperationException ex) { return null; }
        }

        static UUID mdObjectUuid(Object object) {
            if (object == null) return null;
            try {
                Object uuid = object.getClass().getMethod("getUuid").invoke(object);
                return uuid instanceof UUID value ? value : null;
            } catch (ReflectiveOperationException ex) {
                return null;
            }
        }

        static boolean objectTypeEndsWith(Object object, String suffix) {
            if (object == null) return false;
            try {
                Object eClass = object.getClass().getMethod("eClass").invoke(object);
                String name = (String) eClass.getClass().getMethod("getName").invoke(eClass);
                return name != null && name.endsWith(suffix);
            } catch (ReflectiveOperationException ex) {
                return false;
            }
        }

        boolean hasDirtyEditor(IFile file) {
            for (var window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
                if (window.getActivePage() == null) continue;
                for (IEditorReference reference : window.getActivePage().getEditorReferences()) {
                    IEditorPart editor = reference.getEditor(false);
                    if (editor == null || !editor.isDirty()) continue;
                    IFile editorFile = editor.getEditorInput().getAdapter(IFile.class);
                    if (file.equals(editorFile)) return true;
                }
            }
            return false;
        }

        static void ensureParentFolders(org.eclipse.core.resources.IContainer container,
                IProgressMonitor monitor) throws org.eclipse.core.runtime.CoreException {
            if (container.exists()) return;
            if (container instanceof IFolder folder) {
                ensureParentFolders(folder.getParent(), monitor);
                folder.create(true, true, monitor);
            }
        }

        static boolean interceptionCheckIsClear(Change change) {
            return change.methodAnalysis != null
                    && change.methodAnalysis.contains("существующие перехваты в целевом модуле не найдены");
        }

        /**
         * Update an existing BSL module through Eclipse's shared text buffer.
         * EDT/Xtext and open editors observe that buffer; writing the IFile
         * directly can leave their model out of sync with the on-disk file.
         */
        static void writeModuleContents(IFile file, String oldText, String updated,
                Charset charset, IProgressMonitor monitor) throws Exception {
            ensureParentFolders(file.getParent(), monitor);
            if (!file.exists()) {
                try (var input = new ByteArrayInputStream(updated.getBytes(charset))) {
                    file.create(input, IResource.NONE, monitor);
                }
                return;
            }

            org.eclipse.core.runtime.IPath path = file.getFullPath();
            var manager = FileBuffers.getTextFileBufferManager();
            boolean connected = false;
            try {
                manager.connect(path, LocationKind.IFILE, monitor);
                connected = true;
                ITextFileBuffer buffer = manager.getTextFileBuffer(path, LocationKind.IFILE);
                if (buffer == null || buffer.getDocument() == null)
                    throw new IOException("EDT не предоставила текстовый буфер для " + file.getProjectRelativePath());
                IDocument document = buffer.getDocument();
                if (buffer.isDirty() || !oldText.equals(document.get()))
                    throw new IOException("Текстовый буфер EDT отличается от файла "
                            + file.getProjectRelativePath() + ". Обновите редактор и повторите перенос.");
                document.set(updated);
                buffer.commit(monitor, false);
            } finally {
                if (connected) manager.disconnect(path, LocationKind.IFILE, monitor);
            }
        }

        static String fileHash(IFile file) throws Exception {
            if (!file.exists()) return "MISSING";
            byte[] data = Files.readAllBytes(file.getLocation().toFile().toPath());
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        }

        boolean hasDirtyBaseFiles() throws Exception {
            String basePrefix = relativeProjectPrefix(baseProject);
            String extensionPrefix = relativeProjectPrefix(extensionProject);
            for (String candidate : LocalGit.dirty(gitRoot)) {
                boolean inBase = basePrefix.isBlank()
                        ? extensionPrefix.isBlank() || !(candidate.equals(extensionPrefix)
                                || candidate.startsWith(extensionPrefix + "/"))
                        : candidate.equals(basePrefix) || candidate.startsWith(basePrefix + "/");
                if (inBase) return true;
            }
            return false;
        }

        String relativeProjectPrefix(IProject project) throws IOException {
            try {
                Path root = gitRoot.toAbsolutePath().normalize();
                Path projectPath = project.getLocation().toFile().toPath().toAbsolutePath().normalize();
                if (!projectPath.startsWith(root)) throw new IOException("Проект вне Git worktree: " + project.getName());
                return root.relativize(projectPath).toString().replace('\\', '/');
            } catch (IllegalArgumentException ex) {
                throw new IOException("Не удалось определить путь проекта относительно Git worktree.", ex);
            }
        }

        Set<String> errors() throws Exception {
            Set<String> result = new LinkedHashSet<>();
            for (var m : extensionProject.findMarkers(org.eclipse.core.resources.IMarker.PROBLEM, true, IResource.DEPTH_INFINITE)) {
                if (m.getAttribute("severity", -1) == org.eclipse.core.resources.IMarker.SEVERITY_ERROR)
                    result.add(m.getResource().getProjectRelativePath() + " (" + m.getAttribute("lineNumber", 0)
                            + ") " + m.getAttribute("message", ""));
            }
            if (!ModelIssues.collect(extensionProject, result)) result.add(MODEL_UNKNOWN);
            return result;
        }

        static final String MODEL_UNKNOWN = "Не удалось получить диагностику модели EDT.";
        String checkBuild(Set<String> before, IProgressMonitor monitor) {
            try {
                Job.getJobManager().join(ResourcesPlugin.FAMILY_AUTO_BUILD, monitor);
                extensionProject.build(org.eclipse.core.resources.IncrementalProjectBuilder.INCREMENTAL_BUILD, monitor);
                Job.getJobManager().join(ResourcesPlugin.FAMILY_AUTO_BUILD, monitor);
                Set<String> current = errors();
                for (int attempt = 0; attempt < 4 && !monitor.isCanceled(); attempt++) {
                    Thread.sleep(500);
                    Set<String> next = errors();
                    boolean stable = next.equals(current);
                    current = next;
                    if (attempt >= 2 && stable) break;
                }
                if (monitor.isCanceled()) return "Диагностика прервана после записи.";
                boolean unknown = before.contains(MODEL_UNKNOWN) || current.contains(MODEL_UNKNOWN);
                current.removeAll(before);
                if (unknown) current.add(MODEL_UNKNOWN);
                return current.stream().limit(10).collect(java.util.stream.Collectors.joining("\n"))
                        + (current.size()>10 ? "\nЕщё замечаний: " + (current.size()-10) + ". См. панель ошибок EDT." : "");
            } catch (Exception ex) {
                return "Проверка не завершена. " + describeFailure(ex);
            }
        }

        // A controlled method must still reproduce the base when insertions are omitted.
        static List<String> controlledBase(String code) {
            List<String> result = new ArrayList<>();
            boolean controlled = false, insertion = false;
            for (String line : code.lines().toList()) {
                String token = line.strip().toLowerCase(java.util.Locale.ROOT);
                if (token.startsWith("&изменениеиконтроль(")) controlled = true;
                if (!controlled) continue;
                if (token.equals("#вставка")) insertion = true;
                if (!insertion) result.add(line);
                if (token.equals("#конецвставки")) insertion = false;
                if (token.matches("^(конецпроцедуры|конецфункции)\\b.*")) controlled = false;
            }
            return result;
        }

        static List<String> structure(String code) {
            return Pattern.compile("(?imu)^\\h*(?:&[^\\r\\n]+|#[^\\r\\n]+|(?:КонецПроцедуры|КонецФункции)\\b|(?:Процедура|Функция)\\h+[^\\r\\n]*)")
                    .matcher(code).results().map(m -> m.group().strip()).toList();
        }

        final class LinkedFiles implements MetadataLinks.Files {
            final Map<IFile,String> hashes=new LinkedHashMap<>();
            final Map<IFile,String> contents=new LinkedHashMap<>();
            final String text;
            FormPair pair;

            LinkedFiles(Change change,IFile form) throws Exception {
                if (change.properties.handlers().isEmpty()) text="";
                else {
                    IFile module=form.getParent().getFile(new org.eclipse.core.runtime.Path("Module.bsl"));
                    if (!module.exists()) throw new IOException("Сначала перенесите обработчики в модуль формы: "
                            +String.join(", ",change.properties.handlers()));
                    text=read(module.getProjectRelativePath().toPortableString());
                }
            }

            @Override public String read(String relative) throws Exception {
                IFile file=extensionProject.getFile(relative);
                if (contents.containsKey(file)) return contents.get(file);
                if (!file.exists()) throw new IOException("Сначала заимствуйте связанный объект в EDT: "+relative);
                if (!file.isSynchronized(IResource.DEPTH_ZERO)) throw new IOException("Обновите файл в EDT: "+relative);
                hashes.put(file,fileHash(file));
                try (var input=file.getContents()) {
                    String value=new String(input.readAllBytes(),Charset.forName(file.getCharset()));
                    contents.put(file,value);
                    return value;
                }
            }

            boolean dirty() { return hashes.keySet().stream().anyMatch(MigrationEngine.this::hasDirtyEditor); }

            void verify() throws Exception {
                for (var item:hashes.entrySet()) if (!item.getValue().equals(fileHash(item.getKey())))
                    throw new IOException("Изменился связанный файл "+item.getKey().getProjectRelativePath()
                            +". Повторите проверку.");
            }
        }

        enum Verdict { READY, REVIEW, BLOCKED }
        record Assessment(Verdict verdict,String reason) {
            static Assessment blocked(String reason){return new Assessment(Verdict.BLOCKED,reason);}
            static Assessment ready(){return new Assessment(Verdict.READY,"");}
            static Assessment review(String reason){return new Assessment(Verdict.REVIEW,reason);}
        }

        static Assessment assess(Change c,BslMethodAnalyzer.MethodChange m) {
            if(!c.path.endsWith(".bsl") || c.modelUuid==null || c.modelObject==null || c.modelState.contains("не сопоставлен"))
                return Assessment.blocked("EDT не сопоставила объект с модулем.");
            if(c.modelState.contains("недоступен для расширения") || !c.modelState.contains("аннотации перехвата разрешены"))
                return Assessment.blocked("EDT не подтвердила доступность перехвата для объекта и режима совместимости.");
            if(!(c.modelState.contains("найден в расширении:") || isAdoptableMissing(c)))
                return Assessment.blocked("EDT не подтвердила возможность заимствования объекта.");
            if(!c.guards.containsKey(m.newLine()))return Assessment.blocked("Не проверены условия компиляции метода.");
            if(m.sourceDeclarationCount()!=1 || c.changedMethods.stream().filter(x->x.name().equalsIgnoreCase(m.name())).count()!=1)
                return Assessment.blocked("Не удалось однозначно определить объявление метода.");
            if(LocalMethods.eligible(m))return Assessment.ready();
            if(!m.hasBaseMethod() || !"Изменён".equals(m.change()) || m.sourceAsync() || m.sourceText().isBlank())
                return Assessment.blocked("Этот вид изменения нельзя автоматически оформить как перехват.");
            if(!sourceAndBaseSignaturesMatch(m))
                return Assessment.blocked("Сигнатура или директивы задачи отличаются от релиза.");
            if(!isDraftableRecommendation(m))return Assessment.blocked(m.recommendation());
            var model=targetSignature(c,m);
            if(model.verdict()==Verdict.BLOCKED)return model;
            // readChanges verifies both isolated methods and their compilation context before setting guards.
            if(c.partialAst) return Assessment.review("Разбор всего модуля неполный. Обе версии метода проверены отдельно. "+model.reason());
            return model;
        }

        static boolean isDraftableRecommendation(BslMethodAnalyzer.MethodChange method) {
            return isInsteadRecommendation(method)
                    || isChangeControlRecommendation(method)
                    || method.recommendation().startsWith("Добавлен только префикс/суффикс тела:")
                    || method.recommendation().startsWith("Добавлен код до и после типового тела:");
        }

        static boolean isInsteadRecommendation(BslMethodAnalyzer.MethodChange method) {
            return method.recommendation().startsWith("Существенно изменено тело метода: рассмотрите &Вместо");
        }

        static boolean isChangeControlRecommendation(BslMethodAnalyzer.MethodChange method) {
            return method.recommendation().contains("предпочтительна &ИзменениеИКонтроль");
        }

        static void appendBoundaryDrafts(StringBuilder text, BslMethodAnalyzer.MethodChange method,
                String marker, String handlerPrefix) {
            int originalAt = findSubsequence(method.sourceBodyStatements(), method.baseBodyStatements());
            if (originalAt < 0) return;
            int prefixEnd = originalAt;
            int suffixStart = originalAt + method.baseBodyStatements().size();
            if (prefixEnd > 0) appendBoundaryHandler(text, method, handlerPrefix, marker, "Перед",
                    method.sourceBodyStatements().subList(0, prefixEnd));
            if (suffixStart < method.sourceBodyStatements().size()) appendBoundaryHandler(text, method, handlerPrefix, marker,
                    "После", method.sourceBodyStatements().subList(suffixStart, method.sourceBodyStatements().size()));
        }

        static void appendBoundaryHandler(StringBuilder text, BslMethodAnalyzer.MethodChange method,
                String handlerPrefix, String marker, String annotation, List<String> fragment) {
            if (fragment.isEmpty() || method.sourceFunction()) return;
            String suffix = "Перед".equals(annotation) ? "До" : "После";
            String handlerName = handlerPrefix + method.name() + suffix;
            for (String directive : method.sourceExecutionDirectives()) text.append(canonicalDirective(directive)).append('\n');
            text.append('&').append(annotation).append("(\"").append(method.name()).append("\")\n")
                    .append("Процедура ").append(handlerName).append('(')
                    .append(String.join(", ", method.sourceParameterDeclarations())).append(')')
                    .append(method.sourceExported() ? " Экспорт" : "").append('\n')
                    .append("    // ").append(marker).append('\n');
            for (String statement : fragment) {
                for (String line : statement.split("\\R", -1))
                    text.append("    ").append(line).append('\n');
            }
            text.append("    // ").append(marker).append('\n')
                    .append("КонецПроцедуры\n\n");
        }

        static int findSubsequence(List<String> values, List<String> sequence) {
            if (sequence.isEmpty() || sequence.size() > values.size()) return -1;
            int found = -1;
            for (int i = 0; i <= values.size() - sequence.size(); i++) {
                if (!values.subList(i, i + sequence.size()).equals(sequence)) continue;
                if (found >= 0) return -1;
                found = i;
            }
            return found;
        }

        static boolean hasPreprocessorStructure(String methodText) {
            return Pattern.compile("(?im)^\\s*#(?:Если|ИначеЕсли|Иначе|КонецЕсли)\\b")
                    .matcher(methodText).find();
        }

        static Assessment incomplete(Change change,BslMethodAnalyzer.MethodChange m,String reason) {
            boolean conditional=change.guards.getOrDefault(m.newLine(),List.of()).stream().anyMatch(g->!g.startsWith("#Область "));
            if(change.partialAst || conditional)return Assessment.review(reason);
            return Assessment.blocked(reason+" Обновите модель EDT и повторите анализ.");
        }

        static Assessment targetSignature(Change change, BslMethodAnalyzer.MethodChange sourceMethod) {
            try {
                Object module = moduleFromObject(change.modelObject, change.path);
                if (module == null) return incomplete(change,sourceMethod,"EDT не вернула модель модуля.");
                var bslBundle = Platform.getBundle("com._1c.g5.v8.dt.bsl.model");
                if (bslBundle == null) return Assessment.blocked("Не загружена библиотека модели BSL.");
                Class<?> moduleType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Module");
                Class<?> methodType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Method");
                Class<?> functionType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Function");
                Class<?> formalParamType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.FormalParam");
                Class<?> pragmaType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Pragma");
                if (!moduleType.isInstance(module)) return Assessment.blocked("EDT вернула объект другого типа вместо модуля.");
                @SuppressWarnings("unchecked")
                List<Object> methods = (List<Object>) moduleType.getMethod("getMethods").invoke(module);
                Object targetMethod = null;
                for (Object method : methods) {
                    String name = (String) methodType.getMethod("getName").invoke(method);
                    if (!name.equalsIgnoreCase(sourceMethod.name())) continue;
                    if (targetMethod != null) return Assessment.blocked("В модели EDT найдено несколько одноимённых методов.");
                    targetMethod = method;
                }
                if(targetMethod==null)return incomplete(change,sourceMethod,"Метод отсутствует в списке методов модели EDT.");
                if(functionType.isInstance(targetMethod)!=sourceMethod.sourceFunction())
                    return Assessment.blocked("Тип метода в EDT отличается от релиза (функция или процедура).");
                if ((boolean) methodType.getMethod("isExport").invoke(targetMethod) != sourceMethod.sourceExported()
                        || (boolean) methodType.getMethod("isAsync").invoke(targetMethod) != sourceMethod.sourceAsync())
                    return Assessment.blocked("В EDT отличаются признаки Экспорт или Асинх.");
                @SuppressWarnings("unchecked")
                List<Object> parameters = (List<Object>) methodType.getMethod("getFormalParams").invoke(targetMethod);
                List<String> parameterModes = new ArrayList<>();
                for (Object parameter : parameters) parameterModes.add(parameterDescriptor(formalParamType, parameter));
                if (!parameterModes.equals(sourceMethod.sourceParameterModes()))
                    return Assessment.blocked("Параметры метода в EDT отличаются от параметров исходного кода релиза.");
                @SuppressWarnings("unchecked")
                List<Object> pragmas = (List<Object>) methodType.getMethod("getPragmas").invoke(targetMethod);
                var directives=executionDirectiveNames(pragmas,pragmaType);
                if(!directives.equals(sourceMethod.sourceExecutionDirectives()))
                    return Assessment.blocked("Директивы в EDT "+directives+" отличаются от директив релиза "+sourceMethod.sourceExecutionDirectives()+".");
                return Assessment.ready();
            } catch (Exception ex) {
                return incomplete(change,sourceMethod,"Не удалось прочитать сигнатуру EDT ("+ex.getClass().getSimpleName()+").");
            }
        }

        static boolean sourceAndBaseSignaturesMatch(BslMethodAnalyzer.MethodChange method) {
            String base = method.baseDescription().strip();
            String source = method.sourceDescription().strip();
            return !base.isBlank() && base.equals(source);
        }

    }

    record Branch(String ref, String label) { }

    record Change(String status, String path, String kind, String modelState, String diff,
            UUID modelUuid, Object modelObject, String methodAnalysis,
            List<BslMethodAnalyzer.MethodChange> changedMethods, Map<Integer, List<String>> guards,
            PropertyTransfer.Plan properties, String dependencies, boolean included, boolean partialAst) {
        boolean conflict(){return methodAnalysis!=null && methodAnalysis.startsWith("Трёхстороннее слияние конфликтует");}
        boolean declined(){return methodAnalysis!=null && methodAnalysis.startsWith("Сохранён код релиза по решению");}
        Change(String status,String path,String kind,String modelState,String diff,UUID modelUuid,Object modelObject,
                String methodAnalysis,List<BslMethodAnalyzer.MethodChange> changedMethods,Map<Integer,List<String>> guards,
                PropertyTransfer.Plan properties,String dependencies) {
            this(status,path,kind,modelState,diff,modelUuid,modelObject,methodAnalysis,changedMethods,guards,properties,dependencies,false,false);
        }
    }

    static boolean isAdoptableMissing(Change change) {
        return !change.path.contains("/Roles/") && change.modelObject != null && change.modelState.contains("не найден")
                && change.modelState.contains("EDT подтверждает возможность заимствования объекта")
                && !change.modelState.contains("недоступен для расширения");
    }
}
