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
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.LabelProvider;
import org.eclipse.ui.dialogs.ElementListSelectionDialog;
import org.eclipse.jface.window.Window;
import org.eclipse.jface.dialogs.TitleAreaDialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.jface.text.IDocument;
import org.eclipse.ui.handlers.HandlerUtil;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.PlatformUI;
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
            String targetCommit = LocalGit.commit(root, target.ref);
            String sourceCommit = LocalGit.commit(root, source);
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
                        String dev = chooseDiffBase(selectedGitRoot);
                        String diffBaseCommit = taskBase(selectedGitRoot, dev, sourceCommit, monitor);
                        String diffBase = dev + " (предок " + diffBaseCommit.substring(0, 10) + ")";
                        monitor.subTask("Чтение Git diff");
                        List<Change> changes = readChanges(selectedGitRoot, diffBaseCommit, sourceCommit,
                                targetCommit, selectedProjectPrefix, monitor);
                        if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                        monitor.subTask("Сопоставление с моделями EDT");
                        changes = enrichWithModels(selectedBaseProject, selectedExtension,
                                selectedProjectPrefix, changes, monitor);
                        if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                        List<Change> result = List.copyOf(changes);
                        Display.getDefault().asyncExec(() -> {
                            if (shell.isDisposed()) return;
                            new MigrationPreviewDialog(shell, selectedGitRoot, selectedTarget, targetCommit,
                                    diffBase, selectedSource, sourceCommit, extensionBranch,
                                    selectedBaseProject, selectedExtension, result).open();
                        });
                        return Status.OK_STATUS;
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return Status.CANCEL_STATUS;
                    } catch (Exception ex) {
                        Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID))
                                .error("Не удалось проанализировать изменения", ex);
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
                                    "Ошибка загрузки API модели EDT: " + ex.getClass().getName() + ": "
                                            + String.valueOf(ex.getMessage())
                                            + "\n\nПодробности записаны в журнал.");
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
                    .error("Не удалось проанализировать изменения", ex);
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
            // BM's generic attribute lookup does not index MdObject.name in EDT 2025.2.
            // Resolve objects through their stable UUIDs from .mdo files; unresolved paths
            // remain visible for manual review instead of failing the whole analysis.
            Map<String, String> baseLookupNames = Map.of();
            if (baseLookupUuids.isEmpty() && baseLookupNames.isEmpty()) {
                List<Change> unresolved = new ArrayList<>();
                for (Change change : changes) unresolved.add(new Change(change.status, change.path, change.kind,
                        "Не удалось определить UUID объекта по изменённому файлу; требуется ручная проверка",
                        change.diff, null, null, change.methodAnalysis, change.changedMethods, change.guards, change.properties, change.dependencies));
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
                        modelUuid, baseObject, methodAnalysis, change.changedMethods, change.guards, change.properties, change.dependencies));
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

    private static void addEnabledContext(Object object, List<String> contexts, String method, String label) {
        try {
            if (enabledFlag(object, method)) contexts.add(label);
        } catch (ReflectiveOperationException ignored) {
            // Metadata API differs by object type; unavailable flags are omitted.
        }
    }

    private static boolean enabledFlag(Object object, String method) throws ReflectiveOperationException {
        return Boolean.TRUE.equals(object.getClass().getMethod(method).invoke(object));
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

    private static String describeObjectExtensionAvailability(Object baseObject, IProject extensionProject) {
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

    private static Object loadModuleExtensionService() {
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

    private static String describeExistingInterceptions(Object baseObject, Object extensionObject, String path,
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

    private static List<String> executionDirectiveNames(List<Object> pragmas, Class<?> pragmaType)
            throws ReflectiveOperationException {
        List<String> result = new ArrayList<>();
        for (Object item : pragmas) {
            String symbol = (String) pragmaType.getMethod("getSymbol").invoke(item);
            if (symbol.toLowerCase(java.util.Locale.ROOT).startsWith("на"))
                result.add("&" + symbol.toLowerCase(java.util.Locale.ROOT));
        }
        return result;
    }

    private static String parameterDescriptor(Class<?> formalParamType, Object parameter)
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

    private static Object moduleFromObject(Object object, String path) {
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

    private static Object formDefinitionFromObject(Object object, String path) {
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

    private static String moduleRole(String path) {
        String normalized = path.replace('\\', '/');
        if (normalized.endsWith("/ObjectModule.bsl")) return "модуль объекта";
        if (normalized.endsWith("/ManagerModule.bsl")) return "модуль менеджера";
        if (normalized.contains("/Forms/") || normalized.contains("/Form/")) return "модуль формы";
        return "BSL-модуль";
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
        // Integration branches are not transfer sources. ElementListSelectionDialog
        // selects its first item when there is no explicit selection, which used to
        // silently choose axioma-dev and produce a repository-wide comparison.
        List<String> branches = listBranches(root).stream()
                .filter(branch -> !isDevelopmentBranch(branch))
                .toList();
        if (branches.isEmpty()) throw new IOException("В Git worktree не найдены локальные ветки.");
        ElementListSelectionDialog dialog = new ElementListSelectionDialog(shell, new LabelProvider());
        dialog.setTitle("Ветка с переносимыми изменениями");
        dialog.setMessage("Выберите локальную feature/bugfix-ветку. Ветки разработки исключены. Целевая ветка текущего проекта: "
                + targetLabel);
        dialog.setElements(branches.toArray());
        dialog.setMultipleSelection(false);
        String taskBranch = suggestedTaskSource(targetLabel, branches);
        if (taskBranch != null) dialog.setInitialSelections(new Object[] { taskBranch });
        if (dialog.open() != Window.OK || dialog.getResult() == null) return null;
        return (String) dialog.getResult()[0];
    }

    private static boolean isDevelopmentBranch(String branch) {
        String normalized = branch.toLowerCase(Locale.ROOT);
        return normalized.equals("dev") || normalized.endsWith("-dev") || normalized.endsWith("/dev");
    }

    private static String suggestedTaskSource(String targetBranch, List<String> branches) {
        Matcher target = Pattern.compile("^ext\\d+/(AFLT-.+)$").matcher(targetBranch);
        if (!target.matches()) return null;
        String expected = "feature/" + target.group(1);
        return branches.stream().filter(branch -> branch.equalsIgnoreCase(expected)).findFirst().orElse(null);
    }

    private static List<String> listBranches(Path root) throws IOException, InterruptedException {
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

    private static String extensionPrefix(IProject project) {
        try (var stream = project.getFile("src/Configuration/Configuration.mdo").getContents()) {
            var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var nodes = factory.newDocumentBuilder().parse(stream).getElementsByTagName("namePrefix");
            String prefix = nodes.getLength() == 1 ? nodes.item(0).getTextContent().strip() : "";
            return prefix.matches("[\\p{L}_][\\p{L}\\p{N}_]*") ? prefix : "";
        } catch (Exception ex) { return ""; }
    }

    private static String chooseDiffBase(Path root) throws IOException, InterruptedException {
        List<String> branches = listBranches(root);
        if (branches.contains("axioma-dev")) return "refs/heads/axioma-dev";
        if (branches.contains("dev")) return "refs/heads/dev";
        throw new IOException("Не найдена внутренняя локальная ветка axioma-dev или dev.");
    }

    private static String taskBase(Path root, String dev, String tip, IProgressMonitor monitor)
            throws IOException, InterruptedException {
        return LocalGit.taskBase(root, dev, tip, monitor);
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

    private static Branch currentBranch(Path root) throws IOException, InterruptedException {
        String name = LocalGit.current(root);
        if (!name.isEmpty()) return new Branch(name, name);
        String hash = LocalGit.commit(root,"HEAD").substring(0,10);
        return new Branch("HEAD", "без активной ветки (коммит " + hash + ")");
    }

    private static Path findGitRoot(Path start) throws IOException, InterruptedException {
        Path current = start.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) return current;
            current = current.getParent();
        }
        throw new IOException("Проект не находится внутри Git worktree.");
    }

    private static List<Change> readChanges(Path root, String base, String source, String methodBase,
            String projectPrefix,
            IProgressMonitor monitor)
            throws IOException, InterruptedException {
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
                        if (!merged.clean()) {
                            methodAnalysis = "Трёхстороннее слияние конфликтует: основной проект целевой ветки "
                                    + "и feature-ветка изменили пересекающиеся участки. Черновик для файла не сформирован; "
                                    + "сначала требуется ручное согласование.";
                        } else {
                            BslMethodAnalyzer.Result taskAnalysis = BslMethodAnalyzer.compare(baseText, sourceText);
                            BslMethodAnalyzer.Result transferAnalysis = BslMethodAnalyzer.compare(targetText, merged.text());
                            changedMethods = BslMethodAnalyzer.restoreSourceFormatting(merged.text(), transferAnalysis.methods());
                            BslMethodAnalyzer.verifyChanges(targetText,merged.text(),changedMethods);
                            for (var method : changedMethods) {
                                if (method.newLine() < 1) continue;
                                List<String> context = compilationContext(merged.text(), method.newLine());
                                if (method.oldLine() > 0 && !context.equals(compilationContext(targetText, method.oldLine())))
                                    throw new IOException("Изменились условия компиляции метода " + method.name());
                                guards.put(method.newLine(), generationContext(merged.text(),method.newLine()));
                            }
                            methodAnalysis = "Трёхстороннее слияние без конфликтов. Дельта задачи (предок → feature):\n"
                                    + BslMethodAnalyzer.describe(taskAnalysis)
                                    + "\nИзменения для переноса (основной проект целевой ветки → результат слияния):\n"
                                    + BslMethodAnalyzer.describe(new BslMethodAnalyzer.Result(changedMethods,
                                            transferAnalysis.baseDirectives(), transferAnalysis.sourceDirectives(),
                                            transferAnalysis.baseHasSyntaxErrors(), transferAnalysis.sourceHasSyntaxErrors(),
                                            transferAnalysis.syntaxErrorDetails()));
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
                    methodAnalysis, changedMethods, guards, properties, review));
        }
        for (Change c:changes) requiredObjects.remove(c.path);
        requiredObjects.forEach((path,ref)->changes.add(new Change("Связь",path,
                "Связанный объект "+ref,"Модель EDT не проверена","",null,null,"",List.of(),Map.of(),null,
                "Объект нужен для ссылочного типа "+ref+". Если он отсутствует, используйте «Заимствовать объекты…». "
                +"Код объекта не переносится.")));
        monitor.worked(100 - reportedAnalysisWork);
        return changes;
    }

    private static MergeTextResult mergeText(Path root, IProgressMonitor monitor,
            String targetText, String baseText, String sourceText) throws IOException, InterruptedException {
        String merged = LocalGit.merge(targetText,baseText,sourceText,monitor);
        return new MergeTextResult(merged!=null, merged==null ? "" : merged);
    }

    private record MergeTextResult(boolean clean, String text) { }

    private static boolean propertyFile(String path) {
        return path.endsWith(".mdo") || path.endsWith("/Form.form") && !path.contains("/BaseForm/");
    }

    private static String classify(String path) {
        if (path.endsWith(".bsl")) return "Модуль BSL — определить подходящий механизм расширения";
        if (path.endsWith(".form") || path.endsWith(".form.xml")) return "Форма — проверить заимствование и состав изменений";
        if (path.endsWith(".mdo")) return "Метаданные — проверить тип объекта и связи";
        if (path.endsWith(".mdo.xml")) return "Метаданные — проверить тип объекта и связи";
        return "Прочий файл — определить вручную";
    }

    private static final class MethodDialog extends TitleAreaDialog {
        private final List<BslMethodAnalyzer.MethodChange> methods;
        private final String marker;
        private final Map<String,String> selected=new LinkedHashMap<>();

        MethodDialog(org.eclipse.swt.widgets.Shell shell,List<BslMethodAnalyzer.MethodChange> methods,String marker) {
            super(shell);
            this.methods=methods;
            this.marker=marker;
            setShellStyle(getShellStyle()|SWT.RESIZE);
        }

        @Override protected Control createDialogArea(Composite parent) {
            Composite area=(Composite)super.createDialogArea(parent);
            setTitle("Способ переноса методов");
            setMessage("Для каждого метода выбрана рекомендация. При замене через &&Вместо ответственность за весь алгоритм переходит к расширению.");
            var scroll=new org.eclipse.swt.custom.ScrolledComposite(area,SWT.V_SCROLL|SWT.H_SCROLL);
            var layout=new GridData(SWT.FILL,SWT.FILL,true,true);
            layout.widthHint=760;
            layout.heightHint=Math.min(490,methods.size()*120+60);
            scroll.setLayoutData(layout);
            Composite grid=new Composite(scroll,SWT.NONE);
            grid.setLayout(new GridLayout(2,false));
            for (var m:methods) {
                Label name=new Label(grid,SWT.NONE);
                name.setText(m.name());
                name.setLayoutData(new GridData(SWT.FILL,SWT.CENTER,true,false));
                var combo=new org.eclipse.swt.widgets.Combo(grid,SWT.READ_ONLY);
                List<String> options=new ArrayList<>();
                if (LocalMethods.eligible(m)) options.add("Собственный метод");
                else {
                    if (m.recommendation().startsWith("Добавлен только префикс/суффикс тела:"))
                        options.add(m.recommendation().contains("&Перед") ? "Перед" : "После");
                    if (!MigrationPreviewDialog.hasPreprocessorStructure(m.sourceText())
                            && !MigrationPreviewDialog.renderChangeControlMethod(m,marker).isBlank())
                        options.add("ИзменениеИКонтроль");
                    if (!MigrationPreviewDialog.renderInsteadMethod(m).isBlank()) options.add("Вместо");
                }
                combo.setItems(options.toArray(String[]::new));
                combo.select(0);
                selected.put(m.name(),combo.getText());
                combo.addListener(SWT.Selection,e->selected.put(m.name(),combo.getText()));
                Label note=new Label(grid,SWT.WRAP);
                var gd=new GridData(SWT.FILL,SWT.TOP,true,false,2,1);
                gd.widthHint=680;
                gd.verticalIndent=3;
                note.setLayoutData(gd);
                note.setText(m.recommendation().replace("&","&&"));
                new Label(grid,SWT.SEPARATOR|SWT.HORIZONTAL).setLayoutData(new GridData(SWT.FILL,SWT.CENTER,true,false,2,1));
            }
            scroll.setContent(grid);
            scroll.setExpandHorizontal(true);
            scroll.setExpandVertical(true);
            scroll.setMinSize(grid.computeSize(SWT.DEFAULT,SWT.DEFAULT));
            return area;
        }

        @Override protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent,IDialogConstants.CANCEL_ID,"Отмена",false);
            createButton(parent,IDialogConstants.OK_ID,"Открыть черновик",true);
        }
    }

    private static final class DraftEditorDialog extends TitleAreaDialog {
        private final String marker;
        private final String initialCode;
        private final String currentCode, conflict;
        private StyledText current;
        private Color added,removed;
        private int revision;
        private StyledText editor;
        private String draftCode;
        private Color keyword;
        private Color comment;
        private Color directive;
        private Color string;
        private Font font;

        private DraftEditorDialog(org.eclipse.swt.widgets.Shell parentShell, String marker, String initialCode, String currentCode, String conflict) {
            super(parentShell);
            setShellStyle(getShellStyle()|SWT.RESIZE);
            this.currentCode=currentCode;
            this.conflict=conflict;
            this.marker = marker;
            this.initialCode = initialCode;
        }

        @Override
        public void create() {
            super.create();
            if (conflict!=null) {
                setTitle("Не удалось объединить изменения");
                setErrorMessage(conflict);
                getShell().setSize(1120,720);
                return;
            }
            setTitle("Редактор черновика переноса");
            setMessage("Проверьте и при необходимости отредактируйте код. Перенос запишет текст редактора в модуль расширения.");
            getShell().setSize(1050, 720);
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            Composite content = new Composite(area, SWT.NONE);
            content.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
            content.setLayout(new GridLayout(1, false));
            Label instructions = new Label(content, SWT.WRAP);
            instructions.setText("Маркер задачи // " + marker + " должен остаться парным вокруг переносимого кода.");
            instructions.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
            if (conflict!=null) instructions.setText("Сравните версии. Для устранения пересечения откройте модуль в EDT. Запись отключена.");
            var split=new org.eclipse.swt.custom.SashForm(content,SWT.HORIZONTAL);
            split.setLayoutData(new GridData(SWT.FILL,SWT.FILL,true,true));
            if (!currentCode.isBlank()) {
                Composite left=new Composite(split,SWT.NONE);
                left.setLayout(new GridLayout(1,false));
                new Label(left,SWT.NONE).setText("Сейчас в расширении");
                current=new StyledText(left,SWT.READ_ONLY|SWT.BORDER|SWT.MULTI|SWT.V_SCROLL|SWT.H_SCROLL);
                current.setLayoutData(new GridData(SWT.FILL,SWT.FILL,true,true));
                current.setText(currentCode.replace("\r\n","\n"));
                current.setTabs(4);
            }
            Composite right=new Composite(split,SWT.NONE);
            right.setLayout(new GridLayout(1,false));
            new Label(right,SWT.NONE).setText(conflict==null ? "Результат переноса" : "Фрагменты задачи до объединения");
            editor = new StyledText(right, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL);
            editor.setEditable(conflict==null);
            editor.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
            editor.setText(initialCode);
            int first=initialCode.indexOf("// "+marker);
            if (first>=0) editor.setTopIndex(Math.max(0,editor.getLineAtOffset(first)-5));
            editor.setWordWrap(false);
            editor.setTabs(4);
            editor.setBackground(new Color(content.getDisplay(), 30, 30, 30));
            editor.setForeground(new Color(content.getDisplay(), 212, 212, 212));
            editor.setSelectionBackground(new Color(content.getDisplay(), 38, 79, 120));
            keyword = new Color(content.getDisplay(), 86, 156, 214);
            comment = new Color(content.getDisplay(), 106, 153, 85);
            directive = new Color(content.getDisplay(), 197, 134, 192);
            string = new Color(content.getDisplay(), 206, 145, 120);
            font = new Font(content.getDisplay(), new FontData("Consolas", 10, SWT.NORMAL));
            editor.setFont(font);
            added=new Color(content.getDisplay(),34,65,43);
            removed=new Color(content.getDisplay(),77,40,41);
            if (current!=null) {
                current.setFont(font);
                current.setBackground(editor.getBackground());
                current.setForeground(editor.getForeground());
                applySyntaxStyles(current);
                highlightChanges(true);
            }
            editor.addDisposeListener(event -> {
                added.dispose(); removed.dispose();
                editor.getBackground().dispose(); editor.getForeground().dispose();
                editor.getSelectionBackground().dispose(); keyword.dispose(); comment.dispose();
                directive.dispose(); string.dispose(); font.dispose();
            });
            editor.addModifyListener(event -> {
                int scheduled=++revision;
                editor.getDisplay().timerExec(160,()->{
                    if (editor.isDisposed() || revision!=scheduled) return;
                    applySyntaxStyles(editor);
                    if (current!=null) highlightChanges(false);
                });
            });
            applySyntaxStyles(editor);
            return area;
        }

        private void highlightChanges(boolean scroll) {
            var a=new org.eclipse.jgit.diff.RawText(current.getText().getBytes(StandardCharsets.UTF_8));
            var b=new org.eclipse.jgit.diff.RawText(editor.getText().replace("\r\n","\n").getBytes(StandardCharsets.UTF_8));
            var edits=new org.eclipse.jgit.diff.HistogramDiff().diff(org.eclipse.jgit.diff.RawTextComparator.DEFAULT,a,b);
            current.setLineBackground(0,current.getLineCount(),null);
            editor.setLineBackground(0,editor.getLineCount(),null);
            for (var edit:edits) {
                if (edit.getLengthA()>0) current.setLineBackground(edit.getBeginA(),edit.getLengthA(),removed);
                if (edit.getLengthB()>0) editor.setLineBackground(edit.getBeginB(),edit.getLengthB(),added);
            }
            if (scroll && !edits.isEmpty()) {
                current.setTopIndex(Math.max(0,edits.get(0).getBeginA()-4));
                editor.setTopIndex(Math.max(0,edits.get(0).getBeginB()-4));
            }
        }

        private void applySyntaxStyles(StyledText editor) {
            String text = editor.getText();
            Matcher matcher = Pattern.compile("(?iu)//.*|\\\"(?:[^\\\"]|\\\"\\\")*+\\\"|"
                    + "&[\\p{L}\\p{N}_]+(?:\\([^)]*\\))?|#[\\p{L}\\p{N}_]+|"
                    + "\\b(?:Процедура|Функция|КонецПроцедуры|КонецФункции|Если|Тогда|ИначеЕсли|Иначе|"
                    + "КонецЕсли|Для|Каждого|Из|Цикл|КонецЦикла|Пока|Возврат|Продолжить|Прервать|"
                    + "Попытка|Исключение|КонецПопытки|Новый|Истина|Ложь|Неопределено|Экспорт|Асинх)\\b")
                    .matcher(text);
            List<org.eclipse.swt.custom.StyleRange> styles = new ArrayList<>();
            while (matcher.find()) {
                String token = matcher.group();
                Color color = token.startsWith("//") ? comment : token.startsWith("\"") ? string
                        : token.startsWith("&") || token.startsWith("#") ? directive : keyword;
                styles.add(new org.eclipse.swt.custom.StyleRange(matcher.start(), token.length(), color, null));
            }
            editor.setStyleRanges(styles.toArray(org.eclipse.swt.custom.StyleRange[]::new));
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, IDialogConstants.CANCEL_ID, conflict==null ? "Отмена" : "Закрыть", conflict!=null);
            if (conflict==null) createButton(parent, IDialogConstants.OK_ID, "Перенести код в модуль", true);
        }

        @Override
        protected void buttonPressed(int buttonId) {
            if (buttonId == IDialogConstants.OK_ID) {
                if (conflict!=null) return;
                String text = editor.getText();
                if (text.isBlank()) {
                    MessageDialog.openError(getShell(), "Черновик переноса", "Текст черновика пуст.");
                    return;
                }
                try {
                    ControlledMerge.protect(initialCode,text,marker);
                    BslChecks.structure(text,marker);
                    if (!MigrationPreviewDialog.structure(initialCode).equals(MigrationPreviewDialog.structure(text)))
                        throw new IOException("Восстановите директивы и объявления методов.");
                    new org.eclipse.jface.dialogs.ProgressMonitorDialog(getShell()).run(true, false, monitor -> {
                        monitor.beginTask("Проверка синтаксиса BSL…", IProgressMonitor.UNKNOWN);
                        try { BslMethodAnalyzer.validateDraft(text,marker); }
                        catch (Exception ex) { throw new java.lang.reflect.InvocationTargetException(ex); }
                        finally { monitor.done(); }
                    });
                } catch (Exception ex) {
                    MessageDialog.openError(getShell(),"Проверка черновика",describeFailure(ex));
                    return;
                }
                draftCode = text;
            }
            super.buttonPressed(buttonId);
        }

        private String getDraftCode() { return draftCode; }
    }

    static final class MigrationPreviewDialog extends TitleAreaDialog {
        private final Path gitRoot;
        private final Branch target;
        private final String targetCommit;
        private final String diffBase;
        private final String source, sourceCommit;
        private final String extensionBranch;
        private final IProject baseProject;
        private final IProject extensionProject;
        private final List<Change> changes;
        private final Map<String,List<String>> dependencyGraph;
        private Text fileInfo;
        private Text extensionInfo;
        private StyledText details;
        private Label detailsLabel;
        private org.eclipse.swt.widgets.Button replacementDraftButton;
        private IFile selectedTargetFile;
        private String selectedTargetHash;
        private Change selectedChange;
        private boolean writingFile;
        private Table filesTable;
        private org.eclipse.swt.widgets.Button batchButton,undoButton,verifyButton;
        private final java.util.Deque<TableItem> pending=new java.util.ArrayDeque<>();
        private record Written(IFile file,byte[] prior,String hash,String path,TaskUpdate.Draft history,FormPair pair) {}
        private final java.util.Deque<Written> undoStack=new java.util.ArrayDeque<>();

        private void nextFile() {
            if (pending.isEmpty() || writingFile || getShell()==null || getShell().isDisposed()) return;
            TableItem row=pending.removeFirst();
            filesTable.setSelection(row);
            filesTable.showSelection();
            showDiff((Change)row.getData());
            if (!replacementDraftButton.isEnabled()) {
                pending.clear();
                MessageDialog.openWarning(getShell(),"Перенос остановлен","Проверьте выбранный файл. Его нельзя перенести автоматически.");
                return;
            }
            buttonPressed(IDialogConstants.CLIENT_ID+3);
            if (!writingFile) pending.clear();
        }

        private void updateRow(String path,boolean done) {
            for (var item:filesTable.getItems()) {
                Change change=(Change)item.getData();
                if (change.path.equals(path)) {
                    item.setText(0,done ? "Готово" : change.status);
                    item.setChecked(false);
                }
            }
        }

        private Job activeWrite;
        private final Set<String> transferred = new LinkedHashSet<>();

        @Override public boolean close() {
            if (writingFile) {
                setMessage("Дождитесь окончания записи и проверки расширения.");
                return false;
            }
            return super.close();
        }

        private void scheduleWrite(Job job) {
            activeWrite = job;
            writingFile = true;
            boolean canBorrow = borrowButton.isEnabled();
            filesTable.setEnabled(false);
            batchButton.setEnabled(false);
            verifyButton.setEnabled(false);
            undoButton.setEnabled(false);
            replacementDraftButton.setEnabled(false);
            borrowButton.setEnabled(false);
            setMessage(job.getName() + "…");
            job.addJobChangeListener(new org.eclipse.core.runtime.jobs.JobChangeAdapter() {
                @Override public void done(org.eclipse.core.runtime.jobs.IJobChangeEvent event) {
                    Display.getDefault().asyncExec(() -> {
                        if (getShell() == null || getShell().isDisposed()) return;
                        if (activeWrite != job) return;
                        activeWrite = null;
                        writingFile = false;
                        borrowButton.setEnabled(canBorrow);
                        filesTable.setEnabled(true);
                        batchButton.setEnabled(true);
                        verifyButton.setEnabled(true);
                        undoButton.setEnabled(!undoStack.isEmpty());
                        if (!event.getResult().isOK()) pending.clear();
                        setMessage("Файлов перенесено в этом окне: " + transferred.size());
                        if (selectedChange != null) showDiff(selectedChange);
                        if (!pending.isEmpty()) Display.getDefault().asyncExec(MigrationPreviewDialog.this::nextFile);
                    });
                }
            });
            job.schedule();
        }
        private org.eclipse.swt.widgets.Button borrowButton;
        private org.eclipse.swt.widgets.Button createBranchButton;
        private final String handlerPrefix;
        private Color diffAdded;
        private Color diffRemoved;
        private Color diffHunk;
        private Color diffSelection;
        private Color draftKeyword;
        private Color draftString;
        private Color draftComment;
        private Color draftDirective;
        private Font diffFont;

        private MigrationPreviewDialog(org.eclipse.swt.widgets.Shell parentShell, Path gitRoot, Branch target,
                String targetCommit, String diffBase, String source, String sourceCommit, String extensionBranch, IProject baseProject,
                IProject extensionProject, List<Change> changes) {
            super(parentShell);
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
            Map<String,List<BslMethodAnalyzer.MethodChange>> methods=new LinkedHashMap<>();
            for (Change c:changes) methods.put(c.path,c.changedMethods);
            dependencyGraph=Dependencies.graph(methods);
            Map<String,String> sources=new LinkedHashMap<>();
            for (Change c:changes) if (c.path.endsWith(".bsl"))
                sources.put(c.path,c.changedMethods.stream().map(BslMethodAnalyzer.MethodChange::sourceText)
                        .collect(java.util.stream.Collectors.joining("\n")));
            for (Change c:changes) if (c.properties!=null && !c.properties.additions().isEmpty()) {
                var names=new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
                for (var addition:c.properties.additions()) names.addAll(addition.names());
                if (!c.properties.handlers().isEmpty()) {
                    String module=c.path.substring(0,c.path.lastIndexOf('/')+1)+"Module.bsl";
                    var handlers=c.properties.handlers();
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
            long borrowed = changes.stream().filter(c -> c.modelState.contains("EDT подтверждает заимствование;")).count();
            long missing = changes.stream().filter(c -> c.modelState.contains("не найден")).count();
            long unmapped = changes.stream().filter(c -> c.modelState.contains("не сопоставлен")).count();
            long related = changes.stream().filter(c->"Связь".equals(c.status)).count();
            long manual = changes.stream().filter(c->!"Связь".equals(c.status))
                    .filter(c -> c.properties!=null ? !c.properties.available() : c.changedMethods.isEmpty()).count();
            summary.setText("Файлов для ручной проверки: " + manual
                    + ". Проверьте их отдельно. Отметьте файлы для последовательного переноса.\nИзменено файлов: " + (changes.size()-related) + "; связанных объектов: "+related+"; заимствованных объектов по данным EDT: " + borrowed
                    + "; не заимствовано: " + missing + "; не сопоставлено: " + unmapped
                    + "\nОсновной проект: " + baseProject.getName() + "; расширение: " + extensionProject.getName()
                    + "; источник: " + source + "; база diff: " + diffBase
                    + (extensionBranch == null ? "\nИмя ветки расширения не удалось определить по веткам release и feature/AFLT."
                            : "\nНовая целевая ветка: " + extensionBranch));

            Table table = filesTable = new Table(content, SWT.CHECK | SWT.BORDER | SWT.FULL_SELECTION | SWT.SINGLE | SWT.V_SCROLL | SWT.H_SCROLL);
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
                if (event.detail==SWT.CHECK && event.item instanceof TableItem row
                        && ("Связь".equals(((Change)row.getData()).status) || ((Change)row.getData()).path.contains("/Roles/"))) row.setChecked(false);
                Change selected = (Change) table.getSelection()[0].getData();
                showDiff(selected);
            });

            Composite actions=new Composite(content,SWT.NONE);
            actions.setLayout(new GridLayout(3,false));
            actions.setLayoutData(new GridData(SWT.FILL,SWT.CENTER,true,false));
            batchButton=new org.eclipse.swt.widgets.Button(actions,SWT.PUSH);
            batchButton.setText("Перенести отмеченные…");
            batchButton.addListener(SWT.Selection,e->{
                pending.clear();
                Map<String,TableItem> rows=new LinkedHashMap<>();
                for(var row:filesTable.getItems())
                    if(row.getChecked() && !"Связь".equals(((Change)row.getData()).status) && !((Change)row.getData()).path.contains("/Roles/")) rows.put(((Change)row.getData()).path,row);
                try {
                    for (String path:Dependencies.order(dependencyGraph,rows.keySet(),transferred)) pending.add(rows.get(path));
                } catch(IOException ex) {
                    MessageDialog.openWarning(getShell(),"Зависимости переноса",ex.getMessage());
                    return;
                }
                if (pending.isEmpty()) setMessage("Отметьте файлы в первом столбце таблицы.");
                else nextFile();
            });
            undoButton=new org.eclipse.swt.widgets.Button(actions,SWT.PUSH);
            undoButton.setText("Отменить последнюю запись…");
            undoButton.setEnabled(false);
            undoButton.addListener(SWT.Selection,e->{
                Written last=undoStack.peek();
                if(last!=null && MessageDialog.openQuestion(getShell(),"Откат",last.pair==null
                        ? "Восстановить предыдущую версию "+last.file.getProjectRelativePath()+"?"
                        : "Восстановить предыдущие версии Form.form и BaseForm/Form.form?"))
                    undoModule(last.file,last.prior,last.hash,last.path,last.history,last.pair);
            });
            verifyButton=new org.eclipse.swt.widgets.Button(actions,SWT.PUSH);
            verifyButton.setText("Проверить расширение…");
            verifyButton.addListener(SWT.Selection,e->verifyExtension());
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

            detailsLabel = new Label(content, SWT.NONE);
            detailsLabel.setText("Изменения файла");
            details = new StyledText(content, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.H_SCROLL);
            details.setEditable(false);
            details.setWordWrap(false);
            Color background = new Color(content.getDisplay(), 30, 30, 30);
            Color foreground = new Color(content.getDisplay(), 212, 212, 212);
            diffAdded = new Color(content.getDisplay(), 35, 65, 42);
            diffRemoved = new Color(content.getDisplay(), 75, 35, 35);
            diffHunk = new Color(content.getDisplay(), 35, 48, 65);
            diffSelection = new Color(content.getDisplay(), 38, 79, 120);
            draftKeyword = new Color(content.getDisplay(), 86, 156, 214);
            draftString = new Color(content.getDisplay(), 206, 145, 120);
            draftComment = new Color(content.getDisplay(), 106, 153, 85);
            draftDirective = new Color(content.getDisplay(), 197, 134, 192);
            details.setBackground(background);
            details.setForeground(foreground);
            details.setSelectionBackground(diffSelection);
            details.setSelectionForeground(foreground);
            FontData monoData = new FontData("Consolas", 10, SWT.NORMAL);
            diffFont = new Font(content.getDisplay(), monoData);
            details.setFont(diffFont);
            details.addDisposeListener(event -> {
                background.dispose(); foreground.dispose(); diffAdded.dispose(); diffRemoved.dispose();
                diffHunk.dispose(); diffSelection.dispose(); draftKeyword.dispose(); draftString.dispose();
                draftComment.dispose(); draftDirective.dispose(); diffFont.dispose();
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

        private String dependencyWarning(Change change) {
            var needed=dependencyGraph.getOrDefault(change.path,List.of()).stream()
                    .filter(path->!transferred.contains(path)).toList();
            return needed.isEmpty() ? change.dependencies : "Сначала перенесите связанные изменения:\n"
                    + String.join("\n",needed)+"\n"+change.dependencies;
        }

        private void showDiff(Change change) {
            selectedChange = change;
            String marker = taskMarker();
            boolean hasDraft = marker != null && !renderTransferCode(change, marker).isBlank();
            selectedTargetFile = "Связь".equals(change.status) ? null : targetModuleFile(change);
            selectedTargetHash = null;
            try {
                if (selectedTargetFile != null) selectedTargetHash = fileHash(selectedTargetFile);
            } catch (Exception ignored) {
                selectedTargetFile = null;
            }
            if (replacementDraftButton != null && !replacementDraftButton.isDisposed()) {
                boolean xml = change.properties != null;
                replacementDraftButton.setText(xml ? "Перенести изменения…" : "Редактировать и перенести код…");
                boolean available = xml ? change.properties.available()
                        && change.modelState.contains("найден в расширении:")
                        && !change.modelState.contains("недоступен для расширения")
                        && selectedTargetFile != null && selectedTargetFile.exists() : hasDraft;
                replacementDraftButton.setEnabled(!writingFile && !transferred.contains(change.path) && available && selectedTargetFile != null && selectedTargetHash != null);
            }
            detailsLabel.setText("Связь".equals(change.status) ? "Объект нужен для заимствования. Изменений файла нет."
                    : "Изменения файла");
            fileInfo.setText("Файл: " + change.path + "    Статус: " + change.status
                    + "\nПроверка EDT: " + change.kind + "    Состояние: " + change.modelState);
            String guidance = extensionGuidance(change);
            if (!dependencyWarning(change).isEmpty()) guidance = dependencyWarning(change) + "\n" + guidance;
            boolean targetBaselineConflict = change.changedMethods.stream().anyMatch(method ->
                    method.recommendation().startsWith("Целевая версия основного проекта")
                            || method.recommendation().startsWith("Целевая версия основного проекта и feature-ветка"));
            if (change.path.endsWith(".bsl") && targetBaselineConflict)
                guidance += "\nЧерновик не сформирован: текущая целевая версия основного проекта расходится "
                        + "с изменением feature-ветки в этом методе. Сначала сверьте обе версии вручную.";
            else if (change.path.endsWith(".bsl") && change.changedMethods.stream()
                    .anyMatch(method -> "Изменён".equals(method.change()))
                    && replacementDrafts(change).isEmpty())
                guidance += "\nНет подходящих методов. Проверьте заимствование, совместимость и сигнатуры.";
            if (!hasDraft && !change.changedMethods.isEmpty() && change.modelState.contains("найден в расширении:")) {
                for (var method:change.changedMethods) {
                    if (method.hasBaseMethod() && !targetSignatureMatches(change,method))
                        guidance = method.name()+": сигнатура или контекст в основной модели EDT не подтверждены. Обновите модель.\n"+guidance;
                }
            }
            if (change.path.endsWith(".bsl") && handlerPrefix.isBlank()) guidance += "\nНе удалось прочитать префикс расширения из Configuration.mdo.";
            if (!hasDraft && !change.changedMethods.isEmpty())
                guidance += "\nДля файла требуется ручная проверка. Неполный перенос заблокирован. Методы: "
                        + change.changedMethods.stream().map(m -> m.name() + " (" + m.change() + ")")
                                .collect(java.util.stream.Collectors.joining(", "));
            extensionInfo.setText(guidance);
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
                    // Hunk ranges are only needed to calculate the line-number gutter.
                    // The file path is already shown in the file list and metadata adds no value here.
                    continue;
                } else if (isDiffMetadata(line)) {
                    continue;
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

        private static boolean isDiffMetadata(String line) {
            return line.startsWith("diff --git ") || line.startsWith("index ")
                    || line.startsWith("--- ") || line.startsWith("+++ ")
                    || line.startsWith("new file mode ") || line.startsWith("deleted file mode ")
                    || line.startsWith("old mode ") || line.startsWith("new mode ")
                    || line.startsWith("similarity index ") || line.startsWith("dissimilarity index ")
                    || line.startsWith("rename from ") || line.startsWith("rename to ")
                    || line.startsWith("copy from ") || line.startsWith("copy to ")
                    || line.startsWith("\\ No newline at end of file")
                    || line.startsWith("Binary files ");
        }

        private void applyBslSyntaxStyles(String text, int startOffset) {
            if (startOffset < 0 || startOffset > text.length()) return;
            String code = text.substring(startOffset);
            Pattern tokenPattern = Pattern.compile(
                    "(?iu)//.*|\"(?:[^\"]|\"\")*\"|&[\\p{L}\\p{N}_]+(?:\\([^)]*\\))?|"
                            + "#[\\p{L}\\p{N}_]+|\\b(?:Процедура|Функция|КонецПроцедуры|"
                            + "КонецФункции|Если|Тогда|ИначеЕсли|Иначе|КонецЕсли|Для|Каждого|Из|Цикл|"
                            + "КонецЦикла|Пока|КонецЦикла|Возврат|Продолжить|Прервать|Попытка|Исключение|"
                            + "КонецПопытки|Новый|Истина|Ложь|Неопределено|Экспорт|Асинх)\\b");
            Matcher matcher = tokenPattern.matcher(code);
            List<org.eclipse.swt.custom.StyleRange> styles = new ArrayList<>();
            while (matcher.find()) {
                String token = matcher.group();
                Color color;
                if (token.startsWith("//")) color = draftComment;
                else if (token.startsWith("\"")) color = draftString;
                else if (token.startsWith("&") || token.startsWith("#")) color = draftDirective;
                else color = draftKeyword;
                org.eclipse.swt.custom.StyleRange style = new org.eclipse.swt.custom.StyleRange(
                        startOffset + matcher.start(), token.length(), color, null);
                styles.add(style);
            }
            details.setStyleRanges(styles.toArray(org.eclipse.swt.custom.StyleRange[]::new));
        }

        private String renderTransferCode(Change change, String marker) {
            return renderMethods(replacementDrafts(change), change.guards, handlerPrefix, marker, change.changedMethods.size());
        }

        private static String renderMethods(List<BslMethodAnalyzer.MethodChange> drafts,
                Map<Integer,List<String>> guards, String handlerPrefix, String marker, int expectedCount) {
            if (handlerPrefix.isEmpty() || drafts.isEmpty() || drafts.size() != expectedCount) return "";
            return renderParts(drafts,guards,handlerPrefix,marker,Map.of()).stream()
                    .map(TaskUpdate.Part::code).collect(java.util.stream.Collectors.joining());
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

        private static String markReplacement(BslMethodAnalyzer.MethodChange method,String body,String marker) {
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

        private static String renderInsteadMethod(BslMethodAnalyzer.MethodChange method) {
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
        private static String normalizeDraftLineEndings(String text) {
            return text.replace("\r\n", "\n").replace('\r', '\n')
                    .replace('\u0085', '\n').replace('\u2028', '\n').replace('\u2029', '\n');
        }

        private static String renderChangeControlMethod(BslMethodAnalyzer.MethodChange method, String marker) {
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

        private static String[] trimTrailingEmptyLines(String[] lines) {
            int end = lines.length;
            while (end > 0 && lines[end - 1].isEmpty()) end--;
            return java.util.Arrays.copyOf(lines, end);
        }

        private static boolean sameMethodHeader(String[] left, String[] right) {
            Pattern declaration = Pattern.compile("(?iu)^\\s*(?:(?:Асинх)\\s+)?(?:Процедура|Функция)\\s+");
            String leftHeader = java.util.Arrays.stream(left).filter(line -> declaration.matcher(line).find())
                    .findFirst().orElse("").trim();
            String rightHeader = java.util.Arrays.stream(right).filter(line -> declaration.matcher(line).find())
                    .findFirst().orElse("").trim();
            return !leftHeader.isBlank() && leftHeader.equalsIgnoreCase(rightHeader);
        }

        private static List<LineEdit> lineEdits(String[] left, String[] right) {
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

        private static boolean sameCodeLine(String left, String right) {
            return left.equals(right) || left.isBlank() && right.isBlank()
                    || left.stripLeading().equals(right.stripLeading()) && !left.stripLeading().startsWith("|");
        }

        private static String canonicalDirective(String directive) {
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

        private record LineEdit(char kind, String line) { }

        private static String leadingWhitespace(String text) {
            if (text == null || text.isEmpty()) return "";
            for (String line : text.split("\\n")) {
                if (line.isBlank()) continue;
                int index = 0;
                while (index < line.length() && (line.charAt(index) == ' ' || line.charAt(index) == '\t')) index++;
                return line.substring(0, index);
            }
            return "";
        }

        private String taskMarker() {
            Matcher matcher = Pattern.compile("AFLT-(\\d+)", Pattern.CASE_INSENSITIVE).matcher(source);
            return matcher.find() ? "AFLT-" + matcher.group(1) : null;
        }

        private IFile targetModuleFile(Change change) {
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

        private boolean targetFileMatchesObject(Change change, IFile file) throws IOException {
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

        private static Object eContainer(Object object) {
            if (object == null) return null;
            try { return object.getClass().getMethod("eContainer").invoke(object); }
            catch (ReflectiveOperationException ex) { return null; }
        }

        private static UUID mdObjectUuid(Object object) {
            if (object == null) return null;
            try {
                Object uuid = object.getClass().getMethod("getUuid").invoke(object);
                return uuid instanceof UUID value ? value : null;
            } catch (ReflectiveOperationException ex) {
                return null;
            }
        }

        private static boolean objectTypeEndsWith(Object object, String suffix) {
            if (object == null) return false;
            try {
                Object eClass = object.getClass().getMethod("eClass").invoke(object);
                String name = (String) eClass.getClass().getMethod("getName").invoke(eClass);
                return name != null && name.endsWith(suffix);
            } catch (ReflectiveOperationException ex) {
                return false;
            }
        }

        private boolean hasDirtyEditor(IFile file) {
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

        private static void ensureParentFolders(org.eclipse.core.resources.IContainer container,
                IProgressMonitor monitor) throws org.eclipse.core.runtime.CoreException {
            if (container.exists()) return;
            if (container instanceof IFolder folder) {
                ensureParentFolders(folder.getParent(), monitor);
                folder.create(true, true, monitor);
            }
        }

        private static boolean interceptionCheckIsClear(Change change) {
            return change.methodAnalysis != null
                    && change.methodAnalysis.contains("существующие перехваты в целевом модуле не найдены");
        }

        /**
         * Update an existing BSL module through Eclipse's shared text buffer.
         * EDT/Xtext and open editors observe that buffer; writing the IFile
         * directly can leave their model out of sync with the on-disk file.
         */
        private static void writeModuleContents(IFile file, String oldText, String updated,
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

        private static String fileHash(IFile file) throws Exception {
            if (!file.exists()) return "MISSING";
            byte[] data = Files.readAllBytes(file.getLocation().toFile().toPath());
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        }

        private boolean hasDirtyBaseFiles() throws Exception {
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

        private String relativeProjectPrefix(IProject project) throws IOException {
            try {
                Path root = gitRoot.toAbsolutePath().normalize();
                Path projectPath = project.getLocation().toFile().toPath().toAbsolutePath().normalize();
                if (!projectPath.startsWith(root)) throw new IOException("Проект вне Git worktree: " + project.getName());
                return root.relativize(projectPath).toString().replace('\\', '/');
            } catch (IllegalArgumentException ex) {
                throw new IOException("Не удалось определить путь проекта относительно Git worktree.", ex);
            }
        }

        private void verifyExtension() {
            if (writingFile) return;
            var writes = List.copyOf(undoStack);
            for (Written item : writes) if (hasDirtyEditor(item.file) || item.pair!=null && hasDirtyEditor(item.pair.base().file())) {
                MessageDialog.openWarning(getShell(), "Проверка расширения",
                        "Сначала сохраните изменения в редакторе " + item.file.getProjectRelativePath());
                return;
            }
            scheduleWrite(new Job("Проверка расширения в EDT") {
                @Override protected IStatus run(IProgressMonitor monitor) {
                    var issues = new LinkedHashSet<String>();
                    try {
                        if (!targetCommit.equals(LocalGit.commit(gitRoot,"HEAD"))
                                || !target.ref.equals(currentBranch(gitRoot).ref))
                            throw new IOException("Целевая ветка изменилась. Повторите анализ.");
                        if (!sourceCommit.equals(LocalGit.commit(gitRoot,source)))
                            issues.add("Ветка задачи изменилась. Обновите план.");
                        if (hasDirtyBaseFiles()) issues.add("В основной конфигурации есть незакоммиченные правки.");
                        long roles=changes.stream().filter(c->RightsReview.role(c.path)).count();
                        if (roles>0) issues.add("Изменены файлы прав ("+roles+"). Сверьте права ролей и ограничения доступа в плане.");
                        var done=writes.stream().map(Written::path).collect(java.util.stream.Collectors.toSet());
                        var pendingFiles=changes.stream().filter(c->!"Связь".equals(c.status) && !RightsReview.role(c.path)
                                && !done.contains(c.path)).map(Change::path).toList();
                        if (!pendingFiles.isEmpty()) issues.add("В этом сеансе не подтверждён перенос файлов: "
                                +pendingFiles.size()+". Проверьте ранее внесённые изменения и ручные правки.");
                        for (Written item : writes) {
                            if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                            try {
                                Change change = changes.stream().filter(c->c.path.equals(item.path)).findFirst().orElseThrow();
                                if (!item.file.exists() || !item.hash.equals(fileHash(item.file)))
                                    issues.add("Файл изменился после переноса: " + item.path);
                                if (item.pair!=null) item.pair.base().check(true);
                                if (change.properties!=null) {
                                    var links=new LinkedFiles(change,item.file);
                                    var root=PropertyTransfer.parse(links.read(item.file.getProjectRelativePath().toPortableString()));
                                    change.properties.links().verify(root,links,change.properties.relative());
                                    for (var addition:change.properties.additions()) {
                                        var parent=PropertyTransfer.index(root,true).get(addition.parent());
                                        if (parent==null || StructureTransfer.children(parent).stream()
                                                .noneMatch(e->e.getNodeName().equals(addition.tag())
                                                        && PropertyTransfer.child(e,"name").equals(addition.name())))
                                            issues.add("Не найден добавленный элемент "+addition.name());
                                    }
                                    links.verify();
                                } else if (item.path.endsWith(".bsl")) {
                                    try (var input=item.file.getContents()) {
                                        BslMethodAnalyzer.validateDraft(new String(input.readAllBytes(),
                                                Charset.forName(item.file.getCharset())).replaceFirst("^\\ufeff",""),taskMarker());
                                    }
                                }
                                if (!targetFileMatchesObject(change,item.file))
                                    issues.add("Не подтверждено заимствование: " + item.path);
                            } catch (Exception ex) { issues.add(item.path+" — "+describeFailure(ex)); }
                        }
                        String report = checkBuild(Set.of(),monitor);
                        if (!report.isBlank()) issues.add(report);
                    } catch (Exception ex) { issues.add(describeFailure(ex)); }
                    if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                    Display.getDefault().asyncExec(()->{
                        if (getShell()==null || getShell().isDisposed()) return;
                        String summary = "Расширение " + extensionProject.getName()
                                + "\nПроверено записей текущего сеанса: " + writes.size() + "\n\n";
                        if (issues.isEmpty()) MessageDialog.openInformation(getShell(),"Проверка расширения",
                                summary+"EDT не сообщила об ошибках. Применимость в базе 1С проверяется отдельно.");
                        else MessageDialog.openWarning(getShell(),"Проверка расширения",
                                summary+"Проверьте замечания, включая ранее существовавшие:\n"+String.join("\n",issues));
                    });
                    return Status.OK_STATUS;
                }
            });
        }

        private Set<String> errors() throws Exception {
            Set<String> result = new LinkedHashSet<>();
            for (var m : extensionProject.findMarkers(org.eclipse.core.resources.IMarker.PROBLEM, true, IResource.DEPTH_INFINITE)) {
                if (m.getAttribute("severity", -1) == org.eclipse.core.resources.IMarker.SEVERITY_ERROR)
                    result.add(m.getResource().getProjectRelativePath() + " (" + m.getAttribute("lineNumber", 0)
                            + ") " + m.getAttribute("message", ""));
            }
            if (!ModelIssues.collect(extensionProject, result)) result.add(MODEL_UNKNOWN);
            return result;
        }

        private static final String MODEL_UNKNOWN = "Не удалось получить диагностику модели EDT.";
        private String checkBuild(Set<String> before, IProgressMonitor monitor) {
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
        private static List<String> controlledBase(String code) {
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

        private static List<String> structure(String code) {
            return Pattern.compile("(?imu)^\\h*(?:&[^\\r\\n]+|#[^\\r\\n]+|(?:КонецПроцедуры|КонецФункции)\\b|(?:Процедура|Функция)\\h+[^\\r\\n]*)")
                    .matcher(code).results().map(m -> m.group().strip()).toList();
        }

        private void undoModule(IFile file, byte[] prior, String hash, String path, TaskUpdate.Draft draft,FormPair pair) {
            if (hasDirtyEditor(file) || pair!=null && hasDirtyEditor(pair.base().file())) {
                MessageDialog.openError(getShell(), "Откат", "В редакторе есть несохранённые изменения.");
                return;
            }
            Job job = new Job("Отмена записи модуля") {
                @Override protected IStatus run(IProgressMonitor monitor) {
                    try {
                        if (!hash.equals(fileHash(file)) || !extensionBranch.equals(currentBranch(gitRoot).ref)
                                || !targetCommit.equals(LocalGit.commit(gitRoot, "HEAD")))
                            throw new IOException("Модуль или ветка изменились после записи.");
                        if (pair!=null) pair.commit(true,monitor);
                        else if (prior == null) file.delete(IResource.KEEP_HISTORY, monitor);
                        else file.setContents(new ByteArrayInputStream(prior), IResource.KEEP_HISTORY, monitor);
                        if (draft!=null) {
                            try { draft.undo(); }
                            catch (IOException ex) {
                                Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID)).warn("Файл восстановлен, история переноса не обновлена.",ex);
                            }
                        }
                        Display.getDefault().asyncExec(() -> {
                            transferred.remove(path);
                            if (!undoStack.isEmpty() && undoStack.peek().path.equals(path)) undoStack.pop();
                            if (getShell()!=null && !getShell().isDisposed()) updateRow(path,false);
                        });
                        return Status.OK_STATUS;
                    } catch (Exception ex) {
                        return new Status(IStatus.ERROR, Activator.PLUGIN_ID, "Откат не выполнен. " + describeFailure(ex), ex);
                    }
                }
            };
            job.setRule(file);
            pending.clear();
            scheduleWrite(job);
        }

        private final class LinkedFiles implements MetadataLinks.Files {
            private final Map<IFile,String> hashes=new LinkedHashMap<>();
            private final Map<IFile,String> contents=new LinkedHashMap<>();
            private final String text;
            private FormPair pair;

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

            boolean dirty() { return hashes.keySet().stream().anyMatch(MigrationPreviewDialog.this::hasDirtyEditor); }

            void verify() throws Exception {
                for (var item:hashes.entrySet()) if (!item.getValue().equals(fileHash(item.getKey())))
                    throw new IOException("Изменился связанный файл "+item.getKey().getProjectRelativePath()
                            +". Повторите проверку.");
            }
        }

        private void applySelectedDraft(String code, TaskUpdate.Draft plan, LinkedFiles handlers) {
            if (selectedChange == null) return;
            String marker = taskMarker();
            IFile file = targetModuleFile(selectedChange);
            String expectedHash = selectedTargetHash;
            if (file == null || !file.equals(selectedTargetFile) || expectedHash == null || code.isBlank()) {
                MessageDialog.openError(getShell(), "Перенос кода", "Не найден связанный файл в проекте расширения.");
                return;
            }
            boolean xml = selectedChange.properties != null;
            if (!xml) {
                long markerCount = java.util.regex.Pattern.compile("(?im)^\\s*//\\s*"
                        + java.util.regex.Pattern.quote(marker) + "\\s*$").matcher(code).results().count();
                if (markerCount < 2 || markerCount % 2 != 0) {
                    MessageDialog.openError(getShell(), "Перенос кода",
                            "Сохраните парные маркеры // " + marker + " вокруг переносимого кода.");
                    return;
                }
                String expected = plan.preview();
                try {
                    ControlledMerge.protect(expected, code, marker);
                } catch (IOException ex) {
                    MessageDialog.openError(getShell(), "Перенос кода", ex.getMessage());
                    return;
                }
                if (!controlledBase(code).equals(controlledBase(expected))) {
                    MessageDialog.openError(getShell(), "Перенос кода",
                            "Изменён контролируемый исходный код. Редактируйте только содержимое #Вставка.");
                    return;
                }
                if (!structure(code).equals(structure(expected))) {
                    MessageDialog.openError(getShell(), "Перенос кода", "Изменились директивы или объявления методов. Восстановите структуру черновика.");
                    return;
                }
            }
            if (hasDirtyEditor(file)) {
                MessageDialog.openError(getShell(), "Перенос кода",
                        "Файл открыт с несохранёнными изменениями. Сохраните его и повторите анализ перед переносом.");
                return;
            }
            String current;
            try {
                current = currentBranch(gitRoot).ref;
                if (extensionBranch == null || !extensionBranch.equals(current)) {
                    MessageDialog.openError(getShell(), "Перенос кода",
                            "Сначала откройте целевую ветку расширения " + extensionBranch + " и повторите анализ.");
                    return;
                }
                if (!targetCommit.equals(LocalGit.commit(gitRoot, "HEAD"))) {
                    MessageDialog.openError(getShell(), "Перенос кода",
                            "HEAD изменился после анализа. Повторите анализ, чтобы сверить код с актуальной веткой.");
                    return;
                }
                if (!expectedHash.equals(fileHash(file))) {
                    MessageDialog.openError(getShell(), "Перенос кода",
                            "Файл расширения изменился после анализа. Повторите анализ, чтобы не записать код поверх новых правок.");
                    return;
                }
            } catch (Exception ex) {
                MessageDialog.openError(getShell(), "Перенос кода", "Не удалось проверить ветку: " + ex.getMessage());
                return;
            }
            if (!MessageDialog.openConfirm(getShell(), "Внести изменения в расширение",
                    (dependencyWarning(selectedChange).isBlank() ? "" : dependencyWarning(selectedChange) + "\n\n")
                            + (xml ? code + "\n\nОбновить метаданные в файле:\n" : !plan.original().isEmpty() ? "Записать проверенный модуль расширения:\n" : file.exists() ? "Добавить черновик в файл:\n" : "Создать файл модуля и внести код:\n")
                            + file.getProjectRelativePath()
                            + "\n\nПредыдущая версия будет сохранена в локальной истории Eclipse. Продолжить?"))
                return;
            replacementDraftButton.setEnabled(false);
            Change writing = selectedChange;
            String taskMarker = marker;
            String generatedCode = code;
            FormPair pair=handlers==null?null:handlers.pair;
            Job transfer = new Job("Перенос изменений в расширение") {
                @Override protected IStatus run(IProgressMonitor monitor) {
                    try {
                        if (!extensionBranch.equals(currentBranch(gitRoot).ref)
                                || !targetCommit.equals(LocalGit.commit(gitRoot, "HEAD")))
                            throw new IOException("Целевая ветка или HEAD изменились; повторите анализ.");
                        if (hasDirtyBaseFiles()) throw new IOException("Основной проект содержит незакоммиченные изменения; повторите анализ после их фиксации.");
                        if (file.exists() && file.isReadOnly()) throw new IOException("Файл расширения недоступен для записи.");
                        final boolean[] dirtyEditor = { false };
                        Display.getDefault().syncExec(() -> dirtyEditor[0] = hasDirtyEditor(file)
                                || handlers!=null && handlers.dirty());
                        if (dirtyEditor[0]) throw new IOException("Файл расширения открыт с несохранёнными изменениями.");
                        if (!expectedHash.equals(fileHash(file)))
                            throw new IOException("Файл расширения изменился после анализа; повторите анализ.");
                        String charsetName = file.exists() ? file.getCharset() : file.getProject().getDefaultCharset();
                        Charset charset = Charset.forName(charsetName);
                        final byte[] prior;
                        String oldText;
                        if (file.exists()) {
                            try (var input = file.getContents()) {
                                prior = input.readAllBytes();
                                oldText = new String(prior, charset).replaceFirst("^\\ufeff", "");
                            }
                        } else {
                            prior = null;
                            oldText = "";
                        }
                        String updated;
                        if (xml) {
                            if (!targetFileMatchesObject(writing, file))
                                throw new IOException("Изменилось заимствование объекта. Повторите анализ.");
                            handlers.verify();
                            updated = pair==null?PropertyTransfer.apply(writing.properties, oldText, handlers.text, handlerPrefix, handlers)
                                    :new String(pair.form().after(),charset).replaceFirst("^\ufeff","");
                        } else {
                            if (!plan.original().equals(oldText)) throw new IOException("Модуль изменился. Обновите план.");
                            String delimiter=oldText.contains("\r\n") ? "\r\n" : "\n";
                            updated=generatedCode.replace("\r\n","\n").replace('\r','\n').replace("\n",delimiter);
                            if (oldText.equals(updated)) throw new IOException("Изменений нет.");
                            BslMethodAnalyzer.validateDraft(updated,taskMarker);
                        }
                        if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                        Set<String> before = errors();
                        if (!expectedHash.equals(fileHash(file)) || !extensionBranch.equals(currentBranch(gitRoot).ref)
                                || !targetCommit.equals(LocalGit.commit(gitRoot, "HEAD")))
                            throw new IOException("Файл или ветка изменились во время проверки.");
                        if (!sourceCommit.equals(LocalGit.commit(gitRoot,source)))
                            throw new IOException("Исходная ветка обновилась после анализа. Постройте план заново.");
                        if (xml) handlers.verify();
                        if (pair!=null) pair.commit(false,monitor);
                        else writeModuleContents(file, oldText, updated, charset, monitor);
                        String hash = fileHash(file);
                        String reportText;
                        boolean remembered=false;
                        try {
                            String actual;
                            try (var saved = file.getContents()) {
                                actual = new String(saved.readAllBytes(), charset).replaceFirst("^\\ufeff", "");
                            }
                            if (actual.equals(updated) && plan!=null) {
                                plan.remember();
                                remembered=true;
                            }
                            reportText = actual.equals(updated) ? checkBuild(before, monitor)
                                    : "Сохранённый текст отличается от черновика. Проверьте файл.";
                        } catch (Exception ex) {
                            reportText = "Файл записан, но проверка не завершена. " + describeFailure(ex);
                        }
                        final boolean savedHistory=remembered;
                        String report = reportText;
                        Display.getDefault().asyncExec(() -> {
                            if (getShell() != null && !getShell().isDisposed()) {
                                transferred.add(writing.path);
                                updateRow(writing.path,true);
                                undoStack.push(new Written(file,prior,hash,writing.path,savedHistory ? plan : null,pair));
                                if (!report.isEmpty()) {
                                    pending.clear();
                                    if (MessageDialog.openQuestion(getShell(), "Проверка после переноса",
                                            report + (pair==null?"\n\nОтменить запись этого файла? Заимствования сохранятся.":"\n\nВосстановить оба файла формы?")))
                                        undoModule(file, prior, hash, writing.path, savedHistory ? plan : null,pair);
                                    return;
                                }
                                if (pending.isEmpty()) MessageDialog.openInformation(getShell(), "Изменения внесены",
                                         "Изменения внесены в " + file.getProjectRelativePath()
                                                + ". Новых ошибок в доступной диагностике Eclipse и EDT не найдено. Проверьте применимость расширения.");
                                if (writing == selectedChange) replacementDraftButton.setEnabled(false);
                            }
                        });
                        return Status.OK_STATUS;
                    } catch (Exception ex) {
                        Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID))
                                .error("Не удалось записать код в модуль расширения", ex);
                        Display.getDefault().asyncExec(() -> {
                            if (getShell() != null && !getShell().isDisposed()) {
                                MessageDialog.openError(getShell(), "Ошибка переноса изменений", ex.getMessage());
                            }
                        });
                        return new Status(IStatus.ERROR, Activator.PLUGIN_ID, "Не удалось записать черновик в расширение", ex);
                    }
                }
            };
            scheduleWrite(transfer);
        }

        private static List<BslMethodAnalyzer.MethodChange> replacementDrafts(Change change) {
            if (!change.path.endsWith(".bsl") || change.modelUuid == null
                    || !change.modelState.contains("аннотации перехвата разрешены")
                    || change.modelState.contains("недоступен для расширения")
                    || !change.modelState.contains("найден в расширении:")
                    || change.modelState.contains("не сопоставлен")) return List.of();
            return change.changedMethods.stream()
                    .filter(method -> LocalMethods.eligible(method) || method.hasBaseMethod() && "Изменён".equals(method.change())
                            && isDraftableRecommendation(method)
                            && method.sourceDeclarationCount() == 1 && !method.sourceAsync()
                            && !method.sourceText().isBlank()
                            // A complete &Вместо method keeps its own preprocessor
                            // structure intact. Only the local &ИзменениеИКонтроль
                            // patch renderer must reject edits across preprocessor blocks.

                            && targetSignatureMatches(change, method) && sourceAndBaseSignaturesMatch(method))
                    .filter(method -> change.changedMethods.stream()
                            .filter(other -> other.name().equalsIgnoreCase(method.name()))
                            .count() == 1)
                    .toList();
        }

        private static boolean isDraftableRecommendation(BslMethodAnalyzer.MethodChange method) {
            return isInsteadRecommendation(method)
                    || isChangeControlRecommendation(method)
                    || method.recommendation().startsWith("Добавлен только префикс/суффикс тела:")
                    || method.recommendation().startsWith("Добавлен код до и после типового тела:");
        }

        private static boolean isInsteadRecommendation(BslMethodAnalyzer.MethodChange method) {
            return method.recommendation().startsWith("Существенно изменено тело метода: рассмотрите &Вместо");
        }

        private static boolean isChangeControlRecommendation(BslMethodAnalyzer.MethodChange method) {
            return method.recommendation().contains("предпочтительна &ИзменениеИКонтроль");
        }

        private static void appendBoundaryDrafts(StringBuilder text, BslMethodAnalyzer.MethodChange method,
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

        private static void appendBoundaryHandler(StringBuilder text, BslMethodAnalyzer.MethodChange method,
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

        private static int findSubsequence(List<String> values, List<String> sequence) {
            if (sequence.isEmpty() || sequence.size() > values.size()) return -1;
            int found = -1;
            for (int i = 0; i <= values.size() - sequence.size(); i++) {
                if (!values.subList(i, i + sequence.size()).equals(sequence)) continue;
                if (found >= 0) return -1;
                found = i;
            }
            return found;
        }

        private static boolean hasPreprocessorStructure(String methodText) {
            return Pattern.compile("(?im)^\\s*#(?:Если|ИначеЕсли|Иначе|КонецЕсли)\\b")
                    .matcher(methodText).find();
        }

        private static boolean targetSignatureMatches(Change change, BslMethodAnalyzer.MethodChange sourceMethod) {
            if (change.modelObject == null || !change.modelState.contains("аннотации перехвата разрешены")
                    || change.modelState.contains("недоступен для расширения")
                    || !change.modelState.contains("найден в расширении:")) return false;
            try {
                Object module = moduleFromObject(change.modelObject, change.path);
                if (module == null) return false;
                var bslBundle = Platform.getBundle("com._1c.g5.v8.dt.bsl.model");
                if (bslBundle == null) return false;
                Class<?> moduleType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Module");
                Class<?> methodType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Method");
                Class<?> functionType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Function");
                Class<?> formalParamType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.FormalParam");
                Class<?> pragmaType = bslBundle.loadClass("com._1c.g5.v8.dt.bsl.model.Pragma");
                if (!moduleType.isInstance(module)) return false;
                @SuppressWarnings("unchecked")
                List<Object> methods = (List<Object>) moduleType.getMethod("getMethods").invoke(module);
                Object targetMethod = null;
                for (Object method : methods) {
                    String name = (String) methodType.getMethod("getName").invoke(method);
                    if (!name.equalsIgnoreCase(sourceMethod.name())) continue;
                    if (targetMethod != null) return false;
                    targetMethod = method;
                }
                // EDT omits declarations in inactive compilation branches. Both raw methods
                // have already passed isolated AST checks. An actual model mismatch still fails.
                if (targetMethod == null && change.guards.getOrDefault(sourceMethod.newLine(),List.of()).stream().anyMatch(g->!g.startsWith("#Область ")))
                    return sourceAndBaseSignaturesMatch(sourceMethod);
                if (targetMethod == null || functionType.isInstance(targetMethod) != sourceMethod.sourceFunction())
                    return false;
                if ((boolean) methodType.getMethod("isExport").invoke(targetMethod) != sourceMethod.sourceExported()
                        || (boolean) methodType.getMethod("isAsync").invoke(targetMethod) != sourceMethod.sourceAsync())
                    return false;
                @SuppressWarnings("unchecked")
                List<Object> parameters = (List<Object>) methodType.getMethod("getFormalParams").invoke(targetMethod);
                List<String> parameterModes = new ArrayList<>();
                for (Object parameter : parameters) parameterModes.add(parameterDescriptor(formalParamType, parameter));
                if (!parameterModes.equals(sourceMethod.sourceParameterModes())) return false;
                @SuppressWarnings("unchecked")
                List<Object> pragmas = (List<Object>) methodType.getMethod("getPragmas").invoke(targetMethod);
                return executionDirectiveNames(pragmas, pragmaType)
                        .equals(sourceMethod.sourceExecutionDirectives());
            } catch (Exception ex) {
                return false;
            }
        }

        private static boolean sourceAndBaseSignaturesMatch(BslMethodAnalyzer.MethodChange method) {
            String base = method.baseDescription().strip();
            String source = method.sourceDescription().strip();
            return !base.isBlank() && base.equals(source);
        }

        private String extensionGuidance(Change change) {
            if (RightsReview.role(change.path)) return "Действующие права зависят от набора ролей пользователя и ограничений доступа.";
            if ("Связь".equals(change.status)) return "Связанный объект не входит в изменения задачи.";
            if (change.properties != null) return change.properties.description(handlerPrefix);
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
            if (change.modelState.contains("недоступен для расширения"))
                guidance.append("EDT считает этот тип объекта недоступным для расширения в целевом проекте; перенос BSL заблокирован. ");
            if (change.modelState.contains("аннотации перехвата не разрешены"))
                guidance.append("По настройкам платформы/совместимости EDT аннотации перехвата недоступны. ");
            else if (change.modelState.contains("аннотации перехвата разрешены"))
                guidance.append("Настройки платформы/совместимости EDT допускают аннотации перехвата. ");
            if (change.methodAnalysis == null || change.methodAnalysis.isBlank())
                guidance.append("Методный анализ не сформирован. ");
            else guidance.append(change.methodAnalysis).append(" ");
            guidance.append("Для каждого изменённого метода нужно отдельно выбрать способ расширения и проверить контекст вызова. "
                    + "&Перед и &После сохраняют вызов типового метода; &Вместо заменяет его; "
                    + "&ИзменениеИКонтроль требует согласованных #Вставка/#Удаление маркеров и контрольной версии типового кода. "
                    + "AST определяет изменённые методы, но применимость способа к типу модуля и ограничения объекта ещё нужно подтвердить в EDT. "
                    + "Плагин не применяет текстовый diff к модулю расширения автоматически.");
            return guidance.toString();
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, IDialogConstants.CANCEL_ID, "Закрыть", true);
            boolean branchExists = localExtensionBranchExists();
            boolean branchIsCurrent = extensionBranch != null && extensionBranch.equals(currentTargetBranch());
            String branchAction = branchExists
                    ? branchIsCurrent ? "Целевая ветка уже открыта" : "Открыть существующую ветку…"
                    : "Создать ветку расширения…";
            createBranchButton = createButton(parent, IDialogConstants.CLIENT_ID + 1, branchAction, false);
            createBranchButton.setEnabled(extensionBranch != null && !branchIsCurrent
                    && (branchExists || target.ref.equals(currentTargetBranch())));
            if (extensionBranch != null && branchExists && !branchIsCurrent)
                createBranchButton.setToolTipText("Локальная ветка уже существует: " + extensionBranch
                        + ". Мастер откроет её вместо создания новой.");
            long missing = changes.stream().filter(AnalyzeBranchChangesHandler::isAdoptableMissing)
                    .map(c -> c.modelUuid).distinct().count();
            borrowButton = createButton(parent, IDialogConstants.CLIENT_ID + 2, "Заимствовать объекты…", false);
            borrowButton.setEnabled(extensionBranch != null && extensionBranch.equals(currentTargetBranch()) && missing > 0);
            replacementDraftButton = createButton(parent, IDialogConstants.CLIENT_ID + 3,
                    "Редактировать и перенести код…", false);
            replacementDraftButton.setEnabled(false);
            // createDialogArea selects the first row before SWT creates the
            // button bar. Re-evaluate the selected change now, when the buttons
            // exist; otherwise all buttons stay disabled until a row is clicked.
            if (selectedChange != null) showDiff(selectedChange);
        }

        @Override
        protected void buttonPressed(int buttonId) {
            if (buttonId == IDialogConstants.CLIENT_ID + 3) {
                if (selectedChange == null || writingFile) return;
                String marker = taskMarker();
                if (selectedChange.properties != null) {
                    IFile file = selectedTargetFile;
                    Change change = selectedChange;
                    LinkedFiles[] snapshot = new LinkedFiles[1];
                    try {
                        new org.eclipse.jface.dialogs.ProgressMonitorDialog(getShell()).run(true, false, monitor -> {
                            monitor.beginTask("Проверка структуры расширения", IProgressMonitor.UNKNOWN);
                            try (var input = file.getContents()) {
                                String xml = new String(input.readAllBytes(), Charset.forName(file.getCharset()));
                                snapshot[0]=new LinkedFiles(change,file);
                                var projection=FormAdoption.prepare(change.properties,xml,snapshot[0].text,handlerPrefix,snapshot[0]);
                                if (projection.paired()) {
                                    IFile base=extensionProject.getFile(projection.snapshotPath());
                                    snapshot[0].pair=new FormPair(FormPair.Revision.capture(file,xml,projection.form()),
                                            FormPair.Revision.capture(base,snapshot[0].read(projection.snapshotPath()),projection.snapshot()));
                                }
                                snapshot[0].verify();
                            } catch (Exception ex) { throw new java.lang.reflect.InvocationTargetException(ex); }
                            finally { monitor.done(); }
                        });
                        if (selectedChange == change) applySelectedDraft(change.properties.description(handlerPrefix)
                                +(snapshot[0].pair==null?"":"\nЗаимствовать основной реквизит в Form.form и BaseForm/Form.form. Откат восстановит оба файла."), null, snapshot[0]);
                    } catch (java.lang.reflect.InvocationTargetException ex) {
                        MessageDialog.openError(getShell(), "Проверка структуры расширения", ex.getCause().getMessage());
                    } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    return;
                }
                String initialCode = marker == null ? "" : renderTransferCode(selectedChange, marker);
                if (initialCode.isBlank()) return;
                try {
                    if (selectedTargetFile == null || !fileHash(selectedTargetFile).equals(selectedTargetHash))
                        throw new IOException("Модуль изменился. Обновите план.");
                    String module = "";
                    if (selectedTargetFile.exists()) {
                        try (var input = selectedTargetFile.getContents()) {
                            module = new String(input.readAllBytes(), Charset.forName(selectedTargetFile.getCharset()))
                                    .replaceFirst("^\\ufeff", "");
                        }
                    }
                    var methods=replacementDrafts(selectedChange);
                    var choices=new MethodDialog(getShell(),methods,marker);
                    if (choices.open()!=Window.OK) return;
                    var parts=renderParts(methods,selectedChange.guards,handlerPrefix,marker,choices.selected);
                    if (parts.size()!=selectedChange.changedMethods.size())
                        throw new IOException("Нельзя сформировать все методы выбранным способом.");
                    Path state=Activator.getDefault().getStateLocation().toFile().toPath();
                    Path history=TaskUpdate.location(state,selectedTargetFile.getLocationURI()+"|"+extensionBranch+"|"+marker);
                    TaskUpdate.Draft plan;
                    String formPath=selectedChange.path.substring(0,selectedChange.path.lastIndexOf('/')+1)+"Form.form";
                    var formPlan=changes.stream().filter(c->c.path.equals(formPath) && c.properties!=null)
                            .map(Change::properties).findFirst().orElse(null);
                    try { plan=TaskUpdate.prepare(history,module,marker,parts,formPlan); }
                    catch (IOException conflict) {
                        String incoming=parts.stream().map(TaskUpdate.Part::code).collect(java.util.stream.Collectors.joining());
                        new DraftEditorDialog(getShell(),marker,incoming,module,conflict.getMessage()).open();
                        return;
                    }
                    DraftEditorDialog editor = new DraftEditorDialog(getShell(), marker, plan.preview(),module,null);
                    if (editor.open() == Window.OK) applySelectedDraft(editor.getDraftCode(), plan, null);
                } catch (Exception ex) {
                    MessageDialog.openError(getShell(), "Сверка с расширением", describeFailure(ex));
                }
                return;
            }
            if (buttonId == IDialogConstants.CLIENT_ID + 1) {
                try {
                    String current = currentBranch(gitRoot).ref;
                    boolean branchExists = listBranches(gitRoot).contains(extensionBranch);
                    if (branchExists && !extensionBranch.equals(current)) {
                        if (!MessageDialog.openConfirm(getShell(), "Открыть ветку расширения",
                                "Ветка " + extensionBranch + " уже существует. Открыть её вместо создания новой?"))
                            return;
                        switchBranch(false);
                        createBranchButton.setEnabled(false);
                        createBranchButton.setText("Целевая ветка уже открыта");
                        freezePlan();
                        refreshPlan(true);
                        return;
                    }
                    if (branchExists) {
                        createBranchButton.setEnabled(false);
                        createBranchButton.setText("Целевая ветка уже открыта");
                        setMessage("Целевая ветка уже открыта: " + extensionBranch);
                        return;
                    }
                    if (!target.ref.equals(current)) {
                        MessageDialog.openError(getShell(), "Создать ветку расширения",
                                "Текущая ветка изменилась после анализа: " + current
                                        + ". Повторите анализ, чтобы создать ветку от актуального HEAD.");
                        return;
                    }
                    String currentHead = LocalGit.commit(gitRoot, "HEAD");
                    if (!targetCommit.equals(currentHead)) {
                        MessageDialog.openError(getShell(), "Создать ветку расширения",
                                "HEAD изменился после анализа. Повторите анализ, чтобы создать ветку от проверенной версии.");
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
                    switchBranch(true);
                    MessageDialog.openInformation(getShell(), "Создать ветку расширения",
                            "Создана ветка " + extensionBranch + " от " + target.ref
                                    + ". Рабочее дерево переключено на новую ветку. Можно продолжить перенос в этом окне.");
                    createBranchButton.setEnabled(false);
                    if (borrowButton != null && !borrowButton.isDisposed())
                        borrowButton.setEnabled(missingCount() > 0);
                    setMessage("Целевая ветка: " + extensionBranch + ". Выберите следующий шаг переноса.");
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
                    StringBuilder names = new StringBuilder();
                    for (Change change : missing) names.append("\n• ")
                            .append(change.modelState.substring(0, change.modelState.indexOf(';')));
                    if (!MessageDialog.openConfirm(getShell(), "Заимствование объектов",
                            "Заимствовать в проект «" + extensionProject.getName() + "» (ветка " + current + "):\n"
                                    + names + "\n\nEDT добавит объекты в модель расширения. Продолжить?")) return;
                    freezePlan();
                    new Job("Заимствование объектов в EDT") {
                        @Override protected IStatus run(IProgressMonitor monitor) {
                            monitor.beginTask("Заимствование объектов", missing.size());
                            try {
                                if (!extensionBranch.equals(currentBranch(gitRoot).ref)
                                        || !targetCommit.equals(LocalGit.commit(gitRoot, "HEAD")))
                                    throw new IOException("Ветка или HEAD изменились. Повторите анализ.");
                                if (!sourceCommit.equals(LocalGit.commit(gitRoot,source)))
                                    throw new IOException("Исходная ветка изменилась. Повторите анализ.");
                                if (!LocalGit.dirty(gitRoot).isEmpty())
                                    throw new IOException("Рабочее дерево содержит изменения. Сохраните их и повторите анализ.");
                                Set<String> before = errors();
                                borrowObjects(extensionProject, missing, monitor);
                                String issues = checkBuild(before, monitor);
                                Display.getDefault().asyncExec(() -> {
                                    if (getShell() == null || getShell().isDisposed()) return;
                                    if (!issues.isEmpty()) MessageDialog.openWarning(getShell(), "Проверка заимствования",
                                            "Объекты заимствованы. Проверьте диагностику до переноса:\n" + issues);
                                    refreshPlan(false);
                                });
                                return Status.OK_STATUS;
                            } catch (Exception ex) {
                                if (ex instanceof InterruptedException) {
                                    Thread.currentThread().interrupt();
                                    Display.getDefault().asyncExec(() -> {
                                        if (getShell() != null && !getShell().isDisposed()) refreshPlan(false);
                                    });
                                    return Status.CANCEL_STATUS;
                                }
                                Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID))
                                        .error("Не удалось заимствовать объекты EDT", ex);
                                Display.getDefault().asyncExec(() -> {
                                    if (getShell() != null && !getShell().isDisposed()) {
                                        refreshPlan(false);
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

        private long missingCount() {
            return changes.stream().filter(AnalyzeBranchChangesHandler::isAdoptableMissing)
                    .map(c -> c.modelUuid).distinct().count();
        }

        private void switchBranch(boolean create) throws Exception {
            try {
                new org.eclipse.jface.dialogs.ProgressMonitorDialog(getShell()).run(true, false, monitor -> {
                    monitor.beginTask("Проверка рабочего дерева и переключение ветки…", IProgressMonitor.UNKNOWN);
                    try {
                        if (!target.ref.equals(currentBranch(gitRoot).ref))
                            throw new IOException("Текущая ветка изменилась. Обновите план.");
                        LocalGit.checkout(gitRoot, extensionBranch, create, targetCommit);
                    } catch (IOException ex) {
                        throw new java.lang.reflect.InvocationTargetException(ex);
                    } finally { monitor.done(); }
                });
            } catch (java.lang.reflect.InvocationTargetException ex) {
                throw new IOException(ex.getCause().getMessage(),ex.getCause());
            }
        }

        private String currentTargetBranch() {
            try { return currentBranch(gitRoot).ref; }
            catch (Exception ex) { return target.ref; }
        }

        private boolean localExtensionBranchExists() {
            if (extensionBranch == null) return false;
            try { return listBranches(gitRoot).contains(extensionBranch); }
            catch (Exception ex) {
                Platform.getLog(Platform.getBundle(Activator.PLUGIN_ID)).warn(
                        "Не удалось проверить наличие целевой ветки " + extensionBranch, ex);
                return false;
            }
        }

        private void freezePlan() {
            filesTable.setEnabled(false);
            borrowButton.setEnabled(false);
            batchButton.setEnabled(false);
            verifyButton.setEnabled(false);
            replacementDraftButton.setEnabled(false);
            createBranchButton.setEnabled(false);
            undoButton.setEnabled(false);
        }

        private void refreshPlan(boolean switched) {
            if (getShell() == null || getShell().isDisposed()) return;
            setMessage("Обновляю план переноса по текущей ветке и модели EDT…");
            new Job("Обновление плана переноса") {
                @Override protected IStatus run(IProgressMonitor monitor) {
                    try {
                        Path projectRoot = baseProject.getLocation().toFile().toPath().toAbsolutePath().normalize();
                        String prefix = gitRoot.relativize(projectRoot).toString().replace('\\', '/');
                        String expectedHead=switched ? LocalGit.commit(gitRoot,"HEAD") : targetCommit;
                        List<Change> input=changes;
                        String label=diffBase;
                        if (switched) {
                            baseProject.refreshLocal(IResource.DEPTH_INFINITE,monitor);
                            extensionProject.refreshLocal(IResource.DEPTH_INFINITE,monitor);
                            Job.getJobManager().join(ResourcesPlugin.FAMILY_AUTO_BUILD,monitor);
                            String dev=chooseDiffBase(gitRoot);
                            String fork=taskBase(gitRoot,dev,sourceCommit,monitor);
                            label=dev+" (предок "+fork.substring(0,10)+")";
                            input=readChanges(gitRoot,fork,sourceCommit,expectedHead,prefix,monitor);
                        }
                        String refreshedLabel=label;
                        List<Change> refreshed = List.copyOf(enrichWithModels(baseProject, extensionProject,
                                prefix, input, monitor));
                        if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                        Display.getDefault().asyncExec(() -> {
                            if (getShell() == null || getShell().isDisposed()) return;
                            try {
                                Branch now = currentBranch(gitRoot);
                                String head = LocalGit.commit(gitRoot, "HEAD");
                                if (!expectedHead.equals(head) || !extensionBranch.equals(now.ref) || !sourceCommit.equals(LocalGit.commit(gitRoot,source)))
                                    throw new IOException("Ветка изменилась во время обновления плана.");
                                MigrationPreviewDialog next = new MigrationPreviewDialog(getParentShell(), gitRoot,
                                        now, head, refreshedLabel, source, sourceCommit, extensionBranch, baseProject,
                                        extensionProject, refreshed);
                                close();
                                next.open();
                            } catch (Exception ex) {
                                MessageDialog.openError(getShell(), "Обновление плана",
                                        "Не удалось обновить план: " + ex.getMessage()
                                                + ". Запустите анализ повторно.");
                                close();
                            }
                        });
                        return Status.OK_STATUS;
                    } catch (Exception ex) {
                        Display.getDefault().asyncExec(() -> {
                            if (getShell() != null && !getShell().isDisposed()) {
                                borrowButton.setEnabled(false);
                                setMessage("План не обновлён. Запустите анализ повторно.");
                                MessageDialog.openError(getShell(), "Обновление плана переноса",
                                        ex.getMessage());
                            }
                        });
                        return new Status(IStatus.ERROR, Activator.PLUGIN_ID,
                                "Не удалось обновить план после заимствования", ex);
                    }
                }
            }.schedule();
        }
    }

    private record Branch(String ref, String label) { }

    private record Change(String status, String path, String kind, String modelState, String diff,
            UUID modelUuid, Object modelObject, String methodAnalysis,
            List<BslMethodAnalyzer.MethodChange> changedMethods, Map<Integer, List<String>> guards,
            PropertyTransfer.Plan properties, String dependencies) {
    }

    private static boolean isAdoptableMissing(Change change) {
        return !change.path.contains("/Roles/") && change.modelObject != null && change.modelState.contains("не найден")
                && change.modelState.contains("EDT подтверждает возможность заимствования объекта")
                && !change.modelState.contains("недоступен для расширения");
    }
}
