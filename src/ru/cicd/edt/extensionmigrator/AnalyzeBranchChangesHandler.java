package ru.cicd.edt.extensionmigrator;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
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
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.LabelProvider;
import org.eclipse.ui.dialogs.ElementListSelectionDialog;
import org.eclipse.jface.window.Window;
import org.eclipse.ui.handlers.HandlerUtil;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.FileDialog;
import com._1c.g5.v8.dt.core.platform.IBmModelManager;
import com._1c.g5.v8.dt.metadata.mdclass.Configuration;
import com._1c.g5.v8.dt.metadata.mdclass.MdObject;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.Comparator;

public final class AnalyzeBranchChangesHandler extends AbstractHandler {
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        IProject project = selectedProject(event);
        if (project == null || !project.isAccessible()) {
            MessageDialog.openError(HandlerUtil.getActiveShell(event), "Перенос в расширение", "Выберите открытый проект основной конфигурации.");
            return null;
        }

        var shell = HandlerUtil.getActiveShell(event);
        try {
            Path root = findGitRoot(project.getLocation().toFile().toPath());
            Branch target = currentBranch(root);
            String source = chooseSourceBranch(shell, root, target.label);
            if (source == null) return null;
            IProject extension = chooseExtension(shell, project);
            if (extension == null) return null;
            Path projectRoot = project.getLocation().toFile().toPath().toAbsolutePath().normalize();
            String projectPrefix = root.relativize(projectRoot).toString().replace('\\', '/');
            List<Change> changes = readChanges(root, target.ref, source, projectPrefix);
            changes = enrichWithModels(project, extension, projectPrefix, changes);
            FileDialog saveDialog = new FileDialog(shell, SWT.SAVE);
            saveDialog.setText("Сохранить план переноса");
            saveDialog.setFileName("edt-extension-migration-plan-" + LocalDateTime.now().format(FILE_TIME) + ".md");
            saveDialog.setFilterExtensions(new String[] { "*.md", "*.*" });
            saveDialog.setFilterNames(new String[] { "Markdown (*.md)", "Все файлы (*.*)" });
            String selectedPath = saveDialog.open();
            if (selectedPath == null) return null;
            Path report = writeReport(Path.of(selectedPath), target.ref, target.label, source, changes);
            MessageDialog.openInformation(shell, "Перенос в расширение",
                    "Анализ завершён. Изменено файлов: " + changes.size() + ".\n" +
                    "Целевая ветка: " + target.label + "; источник: " + source + ".\n" +
                    "Основной проект: " + project.getName() + "; расширение: " + extension.getName() +
                    ".\nОтчёт: " + report);
        } catch (Exception ex) {
            Activator.getDefault().getLog().error("Не удалось проанализировать Git diff", ex);
            MessageDialog.openError(shell, "Перенос в расширение", "Не удалось построить план: " + ex.getMessage());
        }
        return null;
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
            String projectPrefix, List<Change> changes) throws Exception {
        var bundle = Platform.getBundle("com._1c.g5.v8.dt.core");
        if (bundle == null || bundle.getBundleContext() == null) throw new IOException("Сервис модели EDT недоступен.");
        var context = bundle.getBundleContext();
        var reference = context.getServiceReference(IBmModelManager.class);
        if (reference == null) throw new IOException("EDT не зарегистрировал IBmModelManager.");
        IBmModelManager manager = context.getService(reference);
        if (manager == null) throw new IOException("Не удалось получить IBmModelManager.");
        try {
            Map<UUID, MdObject> baseObjects = loadMdObjects(manager, baseProject);
            Map<UUID, MdObject> extensionObjects = loadMdObjects(manager, extensionProject);
            List<Change> result = new ArrayList<>();
            for (Change change : changes) {
                String relative = change.path.replace('\\', '/');
                if (!projectPrefix.isBlank() && relative.startsWith(projectPrefix + "/"))
                    relative = relative.substring(projectPrefix.length() + 1);
                MdObject baseObject = resolveByPath(baseObjects.values(), relative);
                String modelState = "Объект EDT не сопоставлен по пути; требуется ручная проверка";
                if (baseObject != null) {
                    MdObject borrowed = extensionObjects.get(baseObject.getUuid());
                    modelState = "Основной объект: " + baseObject.eClass().getName() + "." + baseObject.getName()
                            + " (" + baseObject.getUuid() + "); "
                            + (borrowed == null ? "заимствованный объект в расширении не найден"
                                    : "найден в расширении: " + borrowed.eClass().getName() + "." + borrowed.getName());
                }
                result.add(new Change(change.status, change.path, change.kind, modelState));
            }
            return result;
        } finally {
            context.ungetService(reference);
        }
    }

    private static Map<UUID, MdObject> loadMdObjects(IBmModelManager manager, IProject project) throws Exception {
        return manager.executeReadOnlyTask(project, tx -> {
            Map<UUID, MdObject> objects = new HashMap<>();
            Iterator<com._1c.g5.v8.bm.core.IBmObject> roots = tx.getTopObjectIterator();
            while (roots.hasNext()) {
                var root = roots.next();
                if (root instanceof Configuration configuration) collectMdObjects(configuration, objects);
            }
            return objects;
        });
    }

    private static void collectMdObjects(Configuration configuration, Map<UUID, MdObject> objects) {
        if (configuration.getUuid() != null) objects.put(configuration.getUuid(), configuration);
        Iterator<?> contents = configuration.eAllContents();
        while (contents.hasNext()) {
            Object value = contents.next();
            if (value instanceof MdObject object) {
                if (object.getUuid() != null) objects.put(object.getUuid(), object);
                UUID borrowedUuid = object.getExtendedConfigurationObject();
                if (borrowedUuid != null) objects.put(borrowedUuid, object);
            }
        }
    }

    private static MdObject resolveByPath(Iterable<MdObject> objects, String path) {
        String[] parts = path.split("/");
        for (int i = 0; i + 1 < parts.length; i++) {
            String segment = parts[i];
            for (MdObject object : objects) {
                if (!segment.equals(object.getName())) continue;
                String type = object.eClass().getName().toLowerCase();
                String parent = i == 0 ? "" : parts[i - 1].toLowerCase();
                if ((parent.equals("documents") && type.equals("document"))
                        || (parent.equals("catalogs") && type.equals("catalog"))
                        || (parent.equals("reports") && type.equals("report"))
                        || (parent.equals("dataprocessors") && type.equals("dataprocessor"))
                        || (parent.equals("commonmodules") && type.equals("commonmodule"))
                        || (parent.equals("informationregisters") && type.equals("informationregister"))
                        || (parent.equals("accumulationregisters") && type.equals("accumulationregister"))) return object;
            }
        }
        return null;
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
        if (branches.isEmpty()) throw new IOException("В Git worktree не найдены локальные и remote-tracking ветки.");
        String preferred = branches.stream().filter(b -> b.equals("dev")).findFirst()
                .orElseGet(() -> branches.stream().filter(b -> b.endsWith("/dev")).findFirst().orElse(branches.get(0)));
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
        String output = runGit(root, "for-each-ref", "--format=%(refname:short)", "refs/heads", "refs/remotes");
        return output.lines().map(String::trim).filter(s -> !s.isEmpty() && !s.endsWith("/HEAD"))
                .distinct().sorted(Comparator.comparing((String s) -> !s.equals("dev"))
                        .thenComparing(s -> !s.endsWith("/dev")).thenComparing(String::compareTo)).toList();
    }

    private static Branch currentBranch(Path root) throws IOException, InterruptedException {
        String name = runGit(root, "branch", "--show-current").trim();
        if (!name.isEmpty()) return new Branch(name, name);
        String hash = runGit(root, "rev-parse", "--short", "HEAD").trim();
        return new Branch("HEAD", "без активной ветки (коммит " + hash + ")");
    }

    private static String runGit(Path root, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try { process.getInputStream().transferTo(output); } catch (IOException ignored) { }
        });
        reader.start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Команда Git не завершилась за 60 секунд: " + String.join(" ", arguments));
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

    private static List<Change> readChanges(Path root, String base, String source, String projectPrefix)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("diff", "--name-status", "--find-renames", base + "..." + source));
        if (!projectPrefix.isBlank()) {
            command.add("--");
            command.add(projectPrefix);
        }
        String text = runGit(root, command.toArray(String[]::new));
        List<Change> changes = new ArrayList<>();
        for (String line : text.split("\\R")) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\\t", 3);
            if (parts.length < 2) continue;
            String path = parts[parts.length - 1];
            String status = parts[0];
            String kind = classify(path);
            changes.add(new Change(status, path, kind));
        }
        return changes;
    }

    private static String classify(String path) {
        if (path.endsWith(".bsl")) return "Модуль BSL — определить подходящий механизм расширения";
        if (path.endsWith(".form") || path.endsWith(".form.xml")) return "Форма — проверить заимствование и состав изменений";
        if (path.endsWith(".mdo")) return "Метаданные — проверить тип объекта и связи";
        if (path.endsWith(".mdo.xml")) return "Метаданные — проверить тип объекта и связи";
        return "Прочий файл — определить вручную";
    }

    private static Path writeReport(Path file, String targetRef, String targetLabel, String source,
            List<Change> changes) throws IOException {
        StringBuilder report = new StringBuilder();
        report.append("# План анализа переноса изменений\n\n")
              .append("- Текущая целевая ветка: `").append(escape(targetLabel)).append("`\n")
              .append("- Ветка-источник: `").append(escape(source)).append("`\n")
              .append("- Срез: `git diff ").append(escape(targetRef)).append("...").append(escape(source)).append("`\n\n")
              .append("> Анализ читает модели EDT основной конфигурации и выбранного расширения. Он не изменяет проекты; несопоставленные пути требуют ручной проверки.\n\n")
              .append("| Статус | Путь | Что проверить | Состояние модели EDT |\n|---|---|---|---|\n");
        for (Change change : changes) {
            report.append("| ").append(escape(change.status)).append(" | `").append(escape(change.path))
                  .append("` | ").append(change.kind).append(" | ").append(escape(change.modelState)).append(" |\n");
        }
        if (changes.isEmpty()) report.append("\nDiff не содержит изменений.\n");
        Path parent = file.toAbsolutePath().normalize().getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(file, report.toString(), StandardCharsets.UTF_8);
        return file;
    }

    private static String escape(String value) {
        return value.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    private record Branch(String ref, String label) { }

    private record Change(String status, String path, String kind, String modelState) {
        private Change(String status, String path, String kind) { this(status, path, kind, "Модель EDT не проверена"); }
    }
}
