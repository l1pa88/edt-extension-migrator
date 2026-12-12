package ru.cicd.edt.extensionmigrator;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IAdaptable;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.LabelProvider;
import org.eclipse.ui.dialogs.ElementListSelectionDialog;
import org.eclipse.jface.window.Window;
import org.eclipse.jface.dialogs.TitleAreaDialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.ui.handlers.HandlerUtil;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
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
    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        IProject project = selectedProject(event);
        var shell = HandlerUtil.getActiveShell(event);
        try {
            if (project == null || !project.isAccessible()) project = chooseBaseProject(shell);
            if (project == null) return null;
            Path root = findGitRoot(project.getLocation().toFile().toPath());
            Branch target = currentBranch(root);
            String source = chooseSourceBranch(shell, root, target.label);
            if (source == null) return null;
            IProject extension = chooseExtension(shell, project);
            if (extension == null) return null;
            Path projectRoot = project.getLocation().toFile().toPath().toAbsolutePath().normalize();
            String projectPrefix = root.relativize(projectRoot).toString().replace('\\', '/');
            String diffBase = chooseDiffBase(root, target.ref, source);
            String targetCommit = runGit(root, "rev-parse", target.ref + "^{commit}").trim();
            String diffBaseCommit = runGit(root, "rev-parse", diffBase + "^{commit}").trim();
            String sourceCommit = runGit(root, "rev-parse", source + "^{commit}").trim();
            IProject selectedBaseProject = project;
            IProject selectedExtension = extension;
            String selectedSource = source;
            String selectedProjectPrefix = projectPrefix;
            Branch selectedTarget = target;
            Path selectedGitRoot = root;
            String extensionBranch = extensionBranchName(target.ref, source);
            new Job("Анализ изменений для переноса") {
                @Override
                protected IStatus run(IProgressMonitor monitor) {
                    monitor.beginTask("Анализ изменений для переноса", 1000);
                    try {
                        monitor.subTask("Чтение Git diff");
                        List<Change> changes = readChanges(selectedGitRoot, diffBaseCommit, sourceCommit,
                                selectedProjectPrefix, monitor);
                        if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                        monitor.subTask("Сопоставление с моделями EDT");
                        changes = enrichWithModels(selectedBaseProject, selectedExtension,
                                selectedProjectPrefix, changes, monitor);
                        if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                        List<Change> result = List.copyOf(changes);
                        Display.getDefault().asyncExec(() -> {
                            if (shell.isDisposed()) return;
                            new MigrationPreviewDialog(shell, selectedGitRoot, selectedTarget, targetCommit,
                                    diffBase, selectedSource, extensionBranch,
                                    selectedBaseProject, selectedExtension, result).open();
                        });
                        return Status.OK_STATUS;
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return Status.CANCEL_STATUS;
                    } catch (Exception ex) {
                        Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID))
                                .error("Не удалось проанализировать Git diff", ex);
                        Display.getDefault().asyncExec(() -> {
                            if (!shell.isDisposed()) MessageDialog.openError(shell, "Перенос в расширение",
                                    "Не удалось построить план: " + describeFailure(ex));
                        });
                        return new Status(IStatus.ERROR, Activator.PLUGIN_ID,
                                "Не удалось проанализировать изменения", ex);
                    } catch (LinkageError ex) {
                        Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID))
                                .error("Несовместимость API EDT при анализе переноса", ex);
                        Display.getDefault().asyncExec(() -> {
                            if (!shell.isDisposed()) MessageDialog.openError(shell, "Перенос в расширение",
                                    "EDT не загрузила API модели, необходимое для анализа. Подробности записаны в журнал.");
                        });
                        return new Status(IStatus.ERROR, Activator.PLUGIN_ID,
                                "Несовместимость API EDT", ex);
                    } finally {
                        monitor.done();
                    }
                }
            }.schedule();
        } catch (Exception ex) {
            Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID))
                    .error("Не удалось проанализировать Git diff", ex);
            MessageDialog.openError(shell, "Перенос в расширение", "Не удалось построить план: " + ex.getMessage());
        }
        return null;
    }

    private static String describeFailure(Throwable failure) {
        Throwable cause = failure;
        Set<Throwable> seen = new LinkedHashSet<>();
        while (cause.getCause() != null && cause.getCause() != cause && seen.add(cause)) {
            cause = cause.getCause();
        }
        String message = cause.getLocalizedMessage();
        return cause.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    private static IProject chooseBaseProject(org.eclipse.swt.widgets.Shell shell) {
        List<IProject> candidates = new ArrayList<>();
        for (IProject candidate : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            if (candidate.isAccessible()) {
                try {
                    if (!candidate.hasNature("com._1c.g5.v8.dt.core.V8ExtensionNature")) candidates.add(candidate);
                } catch (org.eclipse.core.runtime.CoreException ignored) { }
            }
        }
        if (candidates.isEmpty()) {
            MessageDialog.openError(shell, "Перенос в расширение", "В рабочей области нет открытых проектов основной конфигурации.");
            return null;
        }
        ElementListSelectionDialog dialog = new ElementListSelectionDialog(shell, new LabelProvider() {
            @Override public String getText(Object element) { return ((IProject) element).getName(); }
        });
        dialog.setTitle("Основной проект");
        dialog.setMessage("Выберите проект основной конфигурации для анализа:");
        dialog.setElements(candidates.toArray());
        dialog.setMultipleSelection(false);
        if (dialog.open() != Window.OK || dialog.getResult() == null) return null;
        return (IProject) dialog.getResult()[0];
    }

    private static IProject chooseExtension(org.eclipse.swt.widgets.Shell shell, IProject base) {
        List<IProject> candidates = new ArrayList<>();
        try {
            for (IProject candidate : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
                if (!candidate.equals(base) && candidate.isAccessible()
                        && candidate.hasNature("com._1c.g5.v8.dt.core.V8ExtensionNature")
                        && base.getName().equals(readBaseProject(candidate))) candidates.add(candidate);
            }
        } catch (Exception ex) {
            MessageDialog.openError(shell, "Перенос в расширение", "Не удалось найти связанные проекты расширений: " + ex.getMessage());
            return null;
        }
        if (candidates.isEmpty()) {
            MessageDialog.openError(shell, "Перенос в расширение", "В рабочей области нет открытого проекта расширения, связанного с " + base.getName() + ".");
            return null;
        }
        ElementListSelectionDialog dialog = new ElementListSelectionDialog(shell, new LabelProvider() {
            @Override public String getText(Object element) { return ((IProject) element).getName(); }
        });
        dialog.setTitle("Проект расширения");
        dialog.setMessage("Выберите расширение для проверки:");
        dialog.setElements(candidates.toArray());
        dialog.setMultipleSelection(false);
        if (dialog.open() != Window.OK || dialog.getResult() == null) return null;
        return (IProject) dialog.getResult()[0];
    }

    private static String readBaseProject(IProject project) throws IOException {
        Path manifest = project.getLocation().toFile().toPath().resolve("DT-INF/PROJECT.PMF");
        if (!Files.isRegularFile(manifest)) return "";
        for (String line : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
            if (line.regionMatches(true, 0, "Base-Project:", 0, "Base-Project:".length()))
                return line.substring(line.indexOf(':') + 1).trim();
        }
        return "";
    }

    private static List<Change> enrichWithModels(IProject baseProject, IProject extensionProject,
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
            Map<String, String> baseLookupNames = changedObjectNames(projectPrefix, changes);
            if (baseLookupUuids.isEmpty() && baseLookupNames.isEmpty()) {
                List<Change> unresolved = new ArrayList<>();
                for (Change change : changes) unresolved.add(new Change(change.status, change.path, change.kind,
                        "Не удалось определить UUID объекта по изменённому файлу; требуется ручная проверка",
                        change.diff, null, null, change.methodAnalysis));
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
                    modelState = "Основной объект: " + objectType(baseObject) + "." + mdObjectType.getMethod("getName").invoke(baseObject)
                            + " (" + modelUuid + "); "
                            + (borrowed == null ? "заимствованный объект в расширении не найден"
                                    : "найден в расширении: " + objectType(borrowed) + "." + mdObjectType.getMethod("getName").invoke(borrowed))
                            + "; " + describeExtensionContext(baseObject, relative)
                            + "; " + adoptionStatus + "; " + annotationSupport;
                }
                result.add(new Change(change.status, change.path, change.kind, modelState, change.diff,
                        modelUuid, baseObject, change.methodAnalysis));
            }
            monitor.worked(250);
            return result;
        } finally {
            context.ungetService(reference);
        }
    }

    private static Map<UUID, Object> loadMdObjects(Object manager, Class<?> managerType,
            Class<?> taskType, org.osgi.framework.Bundle bundle, Class<?> mdObjectType,
            IProject project, Set<UUID> lookupUuids, IProgressMonitor monitor,
            String phase, int work) throws Exception {
        return loadMdObjects(manager, managerType, taskType, bundle, mdObjectType, project,
                lookupUuids, Map.of(), monitor, phase, work);
    }

    private static Map<UUID, Object> loadMdObjects(Object manager, Class<?> managerType,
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

    private static Map<UUID, Object> readMdObjects(Object transaction, org.osgi.framework.Bundle bundle,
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

    private static Set<UUID> changedObjectUuids(Path projectRoot, String projectPrefix,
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

    private static Map<String, String> changedObjectNames(String projectPrefix, List<Change> changes) {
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

    private static void readUuidFile(Path mdo, Set<UUID> target) throws IOException {
        if (!Files.isRegularFile(mdo)) return;
        Matcher matcher = Pattern.compile("\\buuid=\"([0-9a-fA-F-]{36})\"")
                .matcher(Files.readString(mdo, StandardCharsets.UTF_8));
        while (matcher.find()) {
            try { target.add(UUID.fromString(matcher.group(1))); }
            catch (IllegalArgumentException ignored) { }
        }
    }

    private static boolean readChangedObjectsByUuidIndex(Object transaction, Class<?> transactionType,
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

    private static void addMdObjectIndexes(Object object, Class<?> mdObjectType, java.lang.reflect.Method uuidMethod,
            java.lang.reflect.Method extendedObjectMethod, Map<UUID, Object> objects) throws Exception {
        if (!mdObjectType.isInstance(object)) return;
        UUID uuid = (UUID) uuidMethod.invoke(object);
        if (uuid != null) objects.put(uuid, object);
        UUID extendedUuid = (UUID) extendedObjectMethod.invoke(object);
        if (extendedUuid != null) objects.put(extendedUuid, object);
    }

    private static Object resolveByPath(Map<UUID, Object> modelObjects, String path, Class<?> mdObjectType,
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
        var getName = mdObjectType.getMethod("getName");
        for (int i = 0; i + 1 < parts.length; i++) {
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

    private static String describeModuleUuidLookup(Map<UUID, Object> modelObjects, String path, Path projectRoot)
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

    private static Object findObjectByUuid(Iterable<Object> objects, UUID uuid, Class<?> mdObjectType)
            throws Exception {
        var getUuid = mdObjectType.getMethod("getUuid");
        var getExtendedConfigurationObject = mdObjectType.getMethod("getExtendedConfigurationObject");
        for (Object object : objects) {
            if (uuid.equals(getUuid.invoke(object))) return object;
            if (uuid.equals(getExtendedConfigurationObject.invoke(object))) return object;
        }
        return null;
    }

    private static String normalizeMdName(String value) {
        return value.replaceAll("[^\\p{L}\\p{N}]", "").toLowerCase();
    }

    private static String normalizeMdType(String value) {
        String normalized = value.replaceAll("[^A-Za-z]", "").toLowerCase();
        return normalized.startsWith("md") ? normalized.substring(2) : normalized;
    }

    private static String describePathCandidates(Iterable<Object> objects, String path, Class<?> mdObjectType)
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

    private static String objectType(Object object) throws Exception {
        Object eClass = object.getClass().getMethod("eClass").invoke(object);
        return (String) eClass.getClass().getMethod("getName").invoke(eClass);
    }

    private static String describeExtensionContext(Object object, String path) throws Exception {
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
            return moduleRole + "; контексты общего модуля по модели EDT: "
                    + (contexts.isEmpty() ? "не удалось определить" : String.join(", ", contexts));
        }
        return moduleRole + " объекта типа " + type
                + "; применимость перехвата дополнительно зависит от контекста исполнения и ограничений платформы";
    }

    private static void addEnabledContext(Object object, List<String> contexts, String method, String label) {
        try {
            if (Boolean.TRUE.equals(object.getClass().getMethod(method).invoke(object))) contexts.add(label);
        } catch (ReflectiveOperationException ignored) {
            // Metadata API differs by object type; unavailable flags are omitted.
        }
    }

    private static String describeAdoptionStatus(Object baseObject, boolean present, IProject extensionProject) {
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
            boolean adoptable = (boolean) adopterType
                    .getMethod("isAdoptable", org.eclipse.emf.ecore.EObject.class).invoke(adopter, baseObject);
            if (!present) return adoptable
                    ? "EDT подтверждает возможность заимствования объекта"
                    : "EDT запрещает заимствование объекта";
            boolean adopted = (boolean) adopterType
                    .getMethod("isAdopted", org.eclipse.emf.ecore.EObject.class, extensionType)
                    .invoke(adopter, baseObject, extension);
            if (!adopted) return "объект с таким UUID есть в модели расширения, но EDT не подтверждает связь заимствования";
            boolean updatable = (boolean) adopterType
                    .getMethod("isUpdatable", org.eclipse.emf.ecore.EObject.class, extensionType)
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

    private static String describeAnnotationSupport(IProject extensionProject) {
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

    private static IProject selectedProject(ExecutionEvent event) {
        Object selection = HandlerUtil.getCurrentSelection(event);
        if (!(selection instanceof IStructuredSelection structured) || structured.isEmpty()) return null;
        Object element = structured.getFirstElement();
        if (element instanceof IProject project) return project;
        return element instanceof IAdaptable adaptable ? adaptable.getAdapter(IProject.class) : null;
    }

    private static String chooseSourceBranch(org.eclipse.swt.widgets.Shell shell, Path root, String targetLabel)
            throws IOException, InterruptedException {
        List<String> branches = listBranches(root);
        if (branches.isEmpty()) throw new IOException("В Git worktree не найдены локальные ветки.");
        String preferred = branches.stream().filter(b -> b.equals("dev")).findFirst()
                .orElseGet(() -> branches.stream().filter(b -> b.endsWith("-dev")).findFirst()
                        .orElseGet(() -> branches.stream().filter(b -> b.endsWith("/dev")).findFirst()
                                .orElse(branches.get(0))));
        ElementListSelectionDialog dialog = new ElementListSelectionDialog(shell, new LabelProvider());
        dialog.setTitle("Ветка с переносимыми изменениями");
        dialog.setMessage("Выберите ветку-источник (по умолчанию dev). Целевая ветка текущего проекта: "
                + targetLabel);
        dialog.setElements(branches.toArray());
        dialog.setMultipleSelection(false);
        dialog.setInitialSelections(new Object[] { preferred });
        if (dialog.open() != Window.OK || dialog.getResult() == null) return null;
        return (String) dialog.getResult()[0];
    }

    private static List<String> listBranches(Path root) throws IOException, InterruptedException {
        String output = runGit(root, "for-each-ref", "--format=%(refname:short)", "refs/heads");
        return output.lines().map(String::trim).filter(s -> !s.isEmpty() && !s.endsWith("/HEAD"))
                .distinct().sorted(Comparator.comparing((String s) -> !s.equals("dev"))
                        .thenComparing(s -> !s.endsWith("/dev")).thenComparing(String::compareTo)).toList();
    }

    private static String chooseDiffBase(Path root, String target, String source)
            throws IOException, InterruptedException {
        // For a task feature branch compare only its commits since the nearest local dev line.
        // Comparing it to an old release branch can pull thousands of unrelated paths into the plan.
        if (!source.startsWith("feature/") && !source.startsWith("bugfix/") && !source.startsWith("hotfix/"))
            return target;
        String bestBase = target;
        long bestDistance = Long.MAX_VALUE;
        for (String candidate : listBranches(root)) {
            if (candidate.equals(source) || !(candidate.equals("dev") || candidate.endsWith("-dev")
                    || candidate.endsWith("/dev"))) continue;
            try {
                String mergeBase = runGit(root, "merge-base", candidate, source).trim();
                if (mergeBase.isEmpty()) continue;
                long distance = Long.parseLong(runGit(root, "rev-list", "--count", mergeBase + ".." + source).trim());
                if (distance > 0 && distance < bestDistance) {
                    bestDistance = distance;
                    bestBase = candidate;
                }
            } catch (IOException ignored) {
                // This local dev branch has no common history with the selected source branch.
            }
        }
        return bestBase;
    }

    private static String extensionBranchName(String currentBranch, String sourceBranch) {
        Matcher existing = Pattern.compile("^ext\\d+/(AFLT-.+)$").matcher(currentBranch);
        if (existing.matches() && sourceBranch.equals("feature/" + existing.group(1))) return currentBranch;
        Matcher release = Pattern.compile("^release/(?:\\d+\\.)*(\\d+)$").matcher(currentBranch);
        if (!release.matches() || !sourceBranch.startsWith("feature/AFLT-")) return null;
        String candidate = "ext" + release.group(1) + "/" + sourceBranch.substring("feature/".length());
        if (currentBranch.equals(candidate)) return currentBranch;
        return candidate;
    }

    private static void borrowObjects(IProject extensionProject, List<Change> missing,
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
                List<org.eclipse.emf.ecore.EObject> objects = new ArrayList<>();
                for (Change change : missing) {
                    if (monitor.isCanceled()) throw new InterruptedException("Заимствование отменено пользователем.");
                    if (change.modelObject == null) throw new IOException("Не найден объект модели: " + change.path);
                    objects.add((org.eclipse.emf.ecore.EObject) change.modelObject);
                }
                if (monitor.isCanceled()) throw new InterruptedException("Заимствование отменено пользователем.");
                adopterType.getMethod("adoptAndAttach", List.class, extensionType, IProgressMonitor.class)
                        .invoke(adopter, objects, extension, monitor);
            } finally { adopterContext.ungetService(adopterReference); }
        } finally { managerContext.ungetService(managerReference); }
    }

    private static Branch currentBranch(Path root) throws IOException, InterruptedException {
        String name = runGit(root, "branch", "--show-current").trim();
        if (!name.isEmpty()) return new Branch(name, name);
        String hash = runGit(root, "rev-parse", "--short", "HEAD").trim();
        return new Branch("HEAD", "без активной ветки (коммит " + hash + ")");
    }

    private static String runGit(Path root, String... arguments) throws IOException, InterruptedException {
        return runGit(root, null, arguments);
    }

    private static String runGit(Path root, IProgressMonitor monitor, String... arguments)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try { process.getInputStream().transferTo(output); } catch (IOException ignored) { }
        });
        reader.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
            if (monitor != null && monitor.isCanceled()) {
                process.destroyForcibly();
                reader.join();
                throw new InterruptedException("Операция отменена пользователем.");
            }
            if (System.nanoTime() >= deadline) {
                process.destroyForcibly();
                reader.join();
                throw new IOException("Команда Git не завершилась за 60 секунд: " + String.join(" ", arguments));
            }
        }
        reader.join();
        String text = output.toString(StandardCharsets.UTF_8);
        if (process.exitValue() != 0) throw new IOException("Команда Git завершилась с ошибкой:\n" + text.trim());
        return text;
    }

    private static Path findGitRoot(Path start) throws IOException, InterruptedException {
        Path current = start.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) return current;
            current = current.getParent();
        }
        throw new IOException("Проект не находится внутри Git worktree.");
    }

    private static List<Change> readChanges(Path root, String base, String source, String projectPrefix,
            IProgressMonitor monitor)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("diff", "--name-status", "--find-renames", base + "..." + source));
        if (!projectPrefix.isBlank()) {
            command.add("--");
            command.add(projectPrefix);
        }
        String text = runGit(root, monitor, command.toArray(String[]::new));
        monitor.worked(50);
        List<String[]> fileStatuses = new ArrayList<>();
        List<String> bslPaths = new ArrayList<>();
        for (String line : text.split("\\R")) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\\t", 3);
            if (parts.length < 2) continue;
            String path = parts[parts.length - 1];
            fileStatuses.add(new String[] { parts[0], path });
            if (path.endsWith(".bsl")) bslPaths.add(path);
        }
        monitor.subTask("Чтение diff для BSL-файлов (" + bslPaths.size() + ")");
        Map<String, String> diffsByPath = readBslDiffs(root, base, source, bslPaths, monitor);
        monitor.worked(100);
        List<Change> changes = new ArrayList<>();
        int analyzedBsl = 0;
        int reportedAnalysisWork = 0;
        for (String[] fileStatus : fileStatuses) {
            String status = fileStatus[0];
            String path = fileStatus[1];
            String kind = classify(path);
            String diff = "Для этого типа файла просмотр diff пока не поддерживается.";
            if (path.endsWith(".bsl")) {
                diff = diffsByPath.getOrDefault(path, "Для BSL-файла diff не найден в результате Git.");
                int maxLength = 40000;
                if (diff.length() > maxLength)
                    diff = diff.substring(0, maxLength) + "\n… diff обрезан для отображения …";
            }
            String methodAnalysis = "";
            if (path.endsWith(".bsl")) {
                analyzedBsl++;
                monitor.subTask("Разбор методов BSL (" + analyzedBsl + " из " + bslPaths.size() + "): " + path);
                if ("M".equals(status)) {
                    try {
                        String baseText = runGit(root, monitor, "show", base + ":" + path);
                        String sourceText = runGit(root, monitor, "show", source + ":" + path);
                        methodAnalysis = BslMethodAnalyzer.describe(BslMethodAnalyzer.compare(baseText, sourceText));
                    } catch (InterruptedException ex) {
                        throw ex;
                    } catch (Exception ex) {
                        methodAnalysis = "AST-анализ BSL недоступен: " + describeFailure(ex);
                    }
                } else {
                    methodAnalysis = "Статус файла «" + status
                            + "»: сопоставление методов возможно только для изменения существующего файла.";
                }
                int report = 100 * analyzedBsl / Math.max(bslPaths.size(), 1);
                monitor.worked(report - reportedAnalysisWork);
                reportedAnalysisWork = report;
            }
            changes.add(new Change(status, path, kind, "Модель EDT не проверена", diff, null, null,
                    methodAnalysis));
        }
        monitor.worked(100 - reportedAnalysisWork);
        return changes;
    }

    private static Map<String, String> readBslDiffs(Path root, String base, String source,
            List<String> paths, IProgressMonitor monitor) throws IOException, InterruptedException {
        if (paths.isEmpty()) return Map.of();
        List<String> command = new ArrayList<>(List.of("diff", "--no-ext-diff", "--unified=5",
                base + "..." + source, "--"));
        command.addAll(paths);
        String patch = runGit(root, monitor, command.toArray(String[]::new));
        Map<String, String> result = new HashMap<>();
        StringBuilder currentDiff = null;
        String currentPath = null;
        for (String line : patch.split("\\R", -1)) {
            if (line.startsWith("diff --git a/")) {
                if (currentDiff != null && currentPath != null) result.put(currentPath, currentDiff.toString());
                currentPath = paths.stream().filter(path -> line.endsWith(" b/" + path)).findFirst().orElse(null);
                currentDiff = new StringBuilder();
            }
            if (currentDiff != null) currentDiff.append(line).append('\n');
        }
        if (currentDiff != null && currentPath != null) result.put(currentPath, currentDiff.toString());
        return result;
    }

    private static String classify(String path) {
        if (path.endsWith(".bsl")) return "Модуль BSL — определить подходящий механизм расширения";
        if (path.endsWith(".form") || path.endsWith(".form.xml")) return "Форма — проверить заимствование и состав изменений";
        if (path.endsWith(".mdo")) return "Метаданные — проверить тип объекта и связи";
        if (path.endsWith(".mdo.xml")) return "Метаданные — проверить тип объекта и связи";
        return "Прочий файл — определить вручную";
    }

    private static final class MigrationPreviewDialog extends TitleAreaDialog {
        private final Path gitRoot;
        private final Branch target;
        private final String targetCommit;
        private final String diffBase;
        private final String source;
        private final String extensionBranch;
        private final IProject baseProject;
        private final IProject extensionProject;
        private final List<Change> changes;
        private Text fileInfo;
        private Text extensionInfo;
        private StyledText details;
        private org.eclipse.swt.widgets.Button borrowButton;
        private Color diffAdded;
        private Color diffRemoved;
        private Color diffHunk;
        private Color diffSelection;
        private Font diffFont;

        private MigrationPreviewDialog(org.eclipse.swt.widgets.Shell parentShell, Path gitRoot, Branch target,
                String targetCommit, String diffBase, String source, String extensionBranch, IProject baseProject,
                IProject extensionProject, List<Change> changes) {
            super(parentShell);
            this.gitRoot = gitRoot;
            this.target = target;
            this.targetCommit = targetCommit;
            this.diffBase = diffBase;
            this.source = source;
            this.extensionBranch = extensionBranch;
            this.baseProject = baseProject;
            this.extensionProject = extensionProject;
            this.changes = changes;
        }

        @Override
        public void create() {
            super.create();
            setTitle("План переноса изменений");
            setMessage("Просмотр ничего не меняет. Создание ветки и заимствование выполняются отдельно после подтверждения.");
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            Composite content = new Composite(area, SWT.NONE);
            content.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
            content.setLayout(new GridLayout(1, false));

            Label summary = new Label(content, SWT.WRAP);
            summary.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
            long borrowed = changes.stream().filter(c -> c.modelState.contains("найден в расширении")).count();
            long missing = changes.stream().filter(c -> c.modelState.contains("не найден")).count();
            long unmapped = changes.stream().filter(c -> c.modelState.contains("не сопоставлен")).count();
            summary.setText("Файлов: " + changes.size() + "; объектов уже в расширении: " + borrowed
                    + "; не заимствовано: " + missing + "; не сопоставлено: " + unmapped
                    + "\nОсновной проект: " + baseProject.getName() + "; расширение: " + extensionProject.getName()
                    + "; источник: " + source + "; база diff: " + diffBase
                    + (extensionBranch == null ? "\nИмя ветки расширения не удалось определить по веткам release и feature/AFLT."
                            : "\nНовая целевая ветка: " + extensionBranch));

            Table table = new Table(content, SWT.BORDER | SWT.FULL_SELECTION | SWT.SINGLE | SWT.V_SCROLL | SWT.H_SCROLL);
            table.setHeaderVisible(true);
            table.setLinesVisible(true);
            table.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
            String[] headers = { "Статус", "Файл", "Проверка EDT" };
            int[] widths = { 75, 390, 520 };
            for (int i = 0; i < headers.length; i++) {
                TableColumn column = new TableColumn(table, SWT.LEFT);
                column.setText(headers[i]);
                column.setWidth(widths[i]);
            }
            for (Change change : changes) {
                TableItem item = new TableItem(table, SWT.NONE);
                item.setText(new String[] { change.status, change.path,
                        change.kind + "; " + change.modelState });
                item.setData(change);
            }
            table.addListener(SWT.Selection, event -> {
                if (table.getSelectionCount() == 0) return;
                Change selected = (Change) table.getSelection()[0].getData();
                showDiff(selected);
            });

            Label infoLabel = new Label(content, SWT.NONE);
            infoLabel.setText("Информация о выбранном файле");
            fileInfo = new Text(content, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.WRAP | SWT.V_SCROLL);
            GridData infoData = new GridData(SWT.FILL, SWT.FILL, true, false);
            infoData.heightHint = 58;
            fileInfo.setLayoutData(infoData);

            Label extensionInfoLabel = new Label(content, SWT.NONE);
            extensionInfoLabel.setText("Проверки специфики расширения");
            extensionInfo = new Text(content, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.WRAP | SWT.V_SCROLL);
            GridData extensionInfoData = new GridData(SWT.FILL, SWT.FILL, true, false);
            extensionInfoData.heightHint = 82;
            extensionInfo.setLayoutData(extensionInfoData);

            Label detailsLabel = new Label(content, SWT.NONE);
            detailsLabel.setText("Git diff");
            details = new StyledText(content, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.H_SCROLL);
            details.setEditable(false);
            details.setWordWrap(false);
            Color background = new Color(content.getDisplay(), 30, 30, 30);
            Color foreground = new Color(content.getDisplay(), 212, 212, 212);
            diffAdded = new Color(content.getDisplay(), 35, 65, 42);
            diffRemoved = new Color(content.getDisplay(), 75, 35, 35);
            diffHunk = new Color(content.getDisplay(), 35, 48, 65);
            diffSelection = new Color(content.getDisplay(), 38, 79, 120);
            details.setBackground(background);
            details.setForeground(foreground);
            details.setSelectionBackground(diffSelection);
            details.setSelectionForeground(foreground);
            FontData monoData = new FontData("Consolas", 10, SWT.NORMAL);
            diffFont = new Font(content.getDisplay(), monoData);
            details.setFont(diffFont);
            details.addDisposeListener(event -> {
                background.dispose(); foreground.dispose(); diffAdded.dispose(); diffRemoved.dispose();
                diffHunk.dispose(); diffSelection.dispose(); diffFont.dispose();
            });
            GridData detailsData = new GridData(SWT.FILL, SWT.FILL, true, true);
            detailsData.heightHint = 240;
            details.setLayoutData(detailsData);
            if (!changes.isEmpty()) {
                table.setSelection(0);
                Change first = changes.get(0);
                showDiff(first);
            }
            return area;
        }

        private void showDiff(Change change) {
            fileInfo.setText("Файл: " + change.path + "    Статус: " + change.status
                    + "\nПроверка EDT: " + change.kind + "    Состояние: " + change.modelState);
            extensionInfo.setText(extensionGuidance(change));
            String[] lines = change.diff.split("\\R", -1);
            StringBuilder rendered = new StringBuilder(change.diff.length() + lines.length * 18);
            int oldLine = 0;
            int newLine = 0;
            int offset = 0;
            List<org.eclipse.swt.custom.StyleRange> styles = new ArrayList<>();
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                Color lineColor = null;
                String numbers = "          ";
                if (line.startsWith("@@")) {
                    Matcher hunk = Pattern.compile("@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@").matcher(line);
                    if (hunk.find()) { oldLine = Integer.parseInt(hunk.group(1)); newLine = Integer.parseInt(hunk.group(3)); }
                    lineColor = diffHunk;
                } else if (line.startsWith("+") && !line.startsWith("+++")) {
                    numbers = String.format("%5s %5d ", "", newLine++);
                    lineColor = diffAdded;
                } else if (line.startsWith("-") && !line.startsWith("---")) {
                    numbers = String.format("%5d %5s ", oldLine++, "");
                    lineColor = diffRemoved;
                } else if (line.startsWith(" ")) {
                    numbers = String.format("%5d %5d ", oldLine++, newLine++);
                }
                String shown = numbers + line + (i + 1 < lines.length ? "\n" : "");
                rendered.append(shown);
                if (lineColor != null) {
                    org.eclipse.swt.custom.StyleRange range = new org.eclipse.swt.custom.StyleRange(offset, shown.length(), null, lineColor);
                    styles.add(range);
                }
                offset += shown.length();
            }
            details.setText(rendered.toString());
            for (org.eclipse.swt.custom.StyleRange style : styles) details.setStyleRange(style);
            details.setTopIndex(0);
        }

        private static String extensionGuidance(Change change) {
            if (!change.path.endsWith(".bsl"))
                return "Для этого типа файла правила переноса BSL неприменимы; требуется отдельный анализ метаданных или формы.";
            StringBuilder guidance = new StringBuilder();
            if (change.modelState.contains("EDT запрещает заимствование"))
                guidance.append("EDT запрещает штатно заимствовать этот объект; перенос изменения блокируется до ручного решения. ");
            else if (change.modelState.contains("не найден")
                    && change.modelState.contains("EDT подтверждает возможность заимствования"))
                guidance.append("Сначала заимствуйте объект: его нет в модели расширения. ");
            else if (change.modelState.contains("не найден"))
                guidance.append("Заимствованный объект отсутствует, а EDT не подтвердила возможность его заимствования. ");
            else if (change.modelState.contains("не сопоставлен"))
                guidance.append("Сначала вручную сопоставьте файл с объектом метаданных. ");
            else if (change.modelState.contains("найден в расширении"))
                guidance.append("Объект уже найден в расширении; это подтверждает только наличие объекта, не способ переноса кода. ");
            else
                guidance.append("Статус объекта в расширении требует проверки. ");
            if (change.modelState.contains("аннотации перехвата не разрешены"))
                guidance.append("По настройкам платформы/совместимости EDT аннотации перехвата недоступны. ");
            else if (change.modelState.contains("аннотации перехвата разрешены"))
                guidance.append("Настройки платформы/совместимости EDT допускают аннотации перехвата. ");
            if (change.methodAnalysis == null || change.methodAnalysis.isBlank())
                guidance.append("Методный анализ не сформирован. ");
            else guidance.append(change.methodAnalysis).append(" ");
            guidance.append("Для каждого изменённого метода нужно отдельно выбрать способ расширения и проверить контекст вызова. "
                    + "&Перед и &После сохраняют вызов типового метода; &Вместо заменяет его; "
                    + "&ИзменениеИКонтроль требует согласованных #Вставить/#Удалить маркеров и контрольной версии типового кода. "
                    + "AST определяет изменённые методы, но применимость способа к типу модуля и ограничения объекта ещё нужно подтвердить в EDT. "
                    + "Плагин не применяет текстовый diff к модулю расширения автоматически.");
            return guidance.toString();
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, IDialogConstants.CANCEL_ID, "Закрыть", true);
            createButton(parent, IDialogConstants.CLIENT_ID + 1, "Создать ветку расширения…", false)
                    .setEnabled(extensionBranch != null && !extensionBranch.equals(target.ref));
            long missing = changes.stream().filter(AnalyzeBranchChangesHandler::isAdoptableMissing)
                    .map(c -> c.modelUuid).distinct().count();
            borrowButton = createButton(parent, IDialogConstants.CLIENT_ID + 2, "Заимствовать объекты…", false);
            borrowButton.setEnabled(extensionBranch != null && extensionBranch.equals(target.ref) && missing > 0);
        }

        @Override
        protected void buttonPressed(int buttonId) {
            if (buttonId == IDialogConstants.CLIENT_ID + 1) {
                try {
                    String current = currentBranch(gitRoot).ref;
                    if (!target.ref.equals(current)) {
                        MessageDialog.openError(getShell(), "Создать ветку расширения",
                                "Текущая ветка изменилась после анализа: " + current
                                        + ". Повторите анализ, чтобы создать ветку от актуального HEAD.");
                        return;
                    }
                    String currentHead = runGit(gitRoot, "rev-parse", "HEAD").trim();
                    if (!targetCommit.equals(currentHead)) {
                        MessageDialog.openError(getShell(), "Создать ветку расширения",
                                "HEAD изменился после анализа. Повторите анализ, чтобы создать ветку от проверенной версии.");
                        return;
                    }
                    String dirty = runGit(gitRoot, "status", "--porcelain", "--untracked-files=normal");
                    if (!dirty.isBlank()) {
                        MessageDialog.openError(getShell(), "Создать ветку расширения",
                                "В рабочем дереве есть локальные изменения. Сначала сохраните или уберите их, затем повторите анализ.");
                        return;
                    }
                    if (listBranches(gitRoot).contains(extensionBranch)) {
                        MessageDialog.openError(getShell(), "Создать ветку расширения",
                                "Локальная ветка уже существует: " + extensionBranch);
                        return;
                    }
                    if (!MessageDialog.openConfirm(getShell(), "Создать ветку расширения",
                            "Создать локальную ветку " + extensionBranch + " от текущей ветки " + target.ref + "?"))
                        return;
                    runGit(gitRoot, "switch", "-c", extensionBranch);
                    MessageDialog.openInformation(getShell(), "Создать ветку расширения",
                            "Создана ветка " + extensionBranch + " от " + target.ref
                                    + ". Рабочее дерево переключено на новую ветку.");
                    close();
                } catch (Exception ex) {
                    MessageDialog.openError(getShell(), "Создать ветку расширения",
                            "Не удалось создать ветку: " + ex.getMessage());
                }
                return;
            }
            if (buttonId == IDialogConstants.CLIENT_ID + 2) {
                List<Change> missing = changes.stream().filter(AnalyzeBranchChangesHandler::isAdoptableMissing)
                        .collect(java.util.stream.Collectors.toMap(c -> c.modelUuid, c -> c,
                                (first, ignored) -> first, java.util.LinkedHashMap::new))
                        .values().stream().toList();
                try {
                    String current = currentBranch(gitRoot).ref;
                    if (!extensionBranch.equals(current)) {
                        MessageDialog.openError(getShell(), "Заимствование объектов",
                                "Сначала создайте и откройте целевую ветку " + extensionBranch + ".");
                        return;
                    }
                    String dirty = runGit(gitRoot, "status", "--porcelain", "--untracked-files=normal");
                    if (!dirty.isBlank()) {
                        MessageDialog.openError(getShell(), "Заимствование объектов",
                                "Рабочее дерево не чистое. Сохраните изменения и повторите анализ перед заимствованием.");
                        return;
                    }
                    StringBuilder names = new StringBuilder();
                    for (Change change : missing) names.append("\n• ")
                            .append(change.modelState.substring(0, change.modelState.indexOf(';')));
                    if (!MessageDialog.openConfirm(getShell(), "Заимствование объектов",
                            "Заимствовать в проект «" + extensionProject.getName() + "» (ветка " + current + "):\n"
                                    + names + "\n\nEDT добавит объекты в модель расширения. Продолжить?")) return;
                    borrowButton.setEnabled(false);
                    new Job("Заимствование объектов в EDT") {
                        @Override protected IStatus run(IProgressMonitor monitor) {
                            monitor.beginTask("Заимствование объектов", missing.size());
                            try {
                                borrowObjects(extensionProject, missing, monitor);
                                Display.getDefault().asyncExec(() -> {
                                    if (!getShell().isDisposed()) MessageDialog.openInformation(getShell(),
                                            "Заимствование завершено", "EDT обработала " + missing.size()
                                                    + " объект(а). Повторите анализ, чтобы проверить результат.");
                                });
                                return Status.OK_STATUS;
                            } catch (Exception ex) {
                                if (ex instanceof InterruptedException) {
                                    Thread.currentThread().interrupt();
                                    Display.getDefault().asyncExec(() -> {
                                        if (!getShell().isDisposed()) borrowButton.setEnabled(true);
                                    });
                                    return Status.CANCEL_STATUS;
                                }
                                Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID))
                                        .error("Не удалось заимствовать объекты EDT", ex);
                                Display.getDefault().asyncExec(() -> {
                                    if (!getShell().isDisposed()) {
                                        borrowButton.setEnabled(true);
                                        MessageDialog.openError(getShell(), "Ошибка заимствования",
                                                "EDT не завершила заимствование: " + ex.getMessage());
                                    }
                                });
                                return new Status(IStatus.ERROR, Activator.PLUGIN_ID,
                                        "Не удалось заимствовать объекты", ex);
                            } finally { monitor.done(); }
                        }
                    }.schedule();
                } catch (Exception ex) {
                    MessageDialog.openError(getShell(), "Заимствование объектов", ex.getMessage());
                }
                return;
            }
            super.buttonPressed(buttonId);
        }
    }

    private record Branch(String ref, String label) { }

    private record Change(String status, String path, String kind, String modelState, String diff,
            UUID modelUuid, Object modelObject, String methodAnalysis) {
    }

    private static boolean isAdoptableMissing(Change change) {
        return change.modelObject != null && change.modelState.contains("не найден")
                && change.modelState.contains("EDT подтверждает возможность заимствования объекта");
    }
}
