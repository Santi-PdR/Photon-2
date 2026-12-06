package com.lowdragmc.photon.gui.editor;

import com.lowdragmc.lowdraglib2.LDLib2;
import com.lowdragmc.lowdraglib2.Platform;
import com.lowdragmc.lowdraglib2.editor.ui.Editor;
import com.lowdragmc.lowdraglib2.gui.texture.Icons;
import com.lowdragmc.lowdraglib2.gui.ui.UIElement;
import com.lowdragmc.lowdraglib2.gui.ui.data.TextWrap;
import com.lowdragmc.lowdraglib2.gui.ui.data.ScrollerMode;
import com.lowdragmc.lowdraglib2.gui.ui.elements.ScrollerView;
import com.lowdragmc.lowdraglib2.gui.ui.elements.Button;
import com.lowdragmc.lowdraglib2.gui.ui.elements.Dialog;
import com.lowdragmc.lowdraglib2.gui.ui.elements.Label;
import com.lowdragmc.lowdraglib2.gui.ui.elements.TextField;
import com.lowdragmc.lowdraglib2.gui.ui.elements.Toggle;
import com.lowdragmc.lowdraglib2.gui.util.TreeBuilder;
import com.lowdragmc.photon.Photon;
import com.lowdragmc.photon.client.fx.FX;
import com.lowdragmc.photon.client.fx.FXHelper;
import com.lowdragmc.photon.client.fx.FXInstances;
import com.lowdragmc.photon.client.gameobject.FXInstanceObject;
import com.lowdragmc.photon.client.fx.fxpack.FXPackExporter;
import com.lowdragmc.photon.client.fx.fxpack.FXPacks;
import com.lowdragmc.photon.client.util.PhotonPaths;
import com.lowdragmc.photon.gui.editor.resource.ResourceDialogs;
import dev.vfyjxf.taffy.style.AlignItems;
import dev.vfyjxf.taffy.style.FlexDirection;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * The FX editor's own File-menu entries. Exporting the open project needs one; exporting every saved project at
 * once, converting {@code .fx} definitions into projects and managing {@code .fxpack} files work without one.
 */
@OnlyIn(Dist.CLIENT)
public final class FXFileActions {
    private FXFileActions() {
    }

    static void appendTo(Editor editor, TreeBuilder.Menu menu) {
        var project = editor.getCurrentProject() instanceof FXProject fxProject ? fxProject : null;
        menu.branch("ldlib.gui.editor.menu.export", export -> {
            if (project == null) {
                PhotonMenus.disabledLeaf(export, "photon.export_fx");
                PhotonMenus.disabledLeaf(export, "photon.export_fxpack");
            } else {
                export.leaf("photon.save_project", () -> Minecraft.getInstance().tell(() -> showSaveProjectDialog(editor, project)));
                // plain .fx: pure definition data (references only) — usable wherever the
                // referenced resources already exist (this machine, a mod jar, an .fxpack)
                // Let the submenu close before the dialog takes focus.
                export.leaf("photon.export_fx", () -> Minecraft.getInstance().tell(() -> showExportFxDialog(editor, project)));
                // .fxpack: a resource-pack zip carrying the fx plus everything it references —
                // the self-contained distribution format (additive: exports into the same pack
                // accumulate, shared resources are stored once)
                export.leaf("photon.export_fxpack", () -> Minecraft.getInstance().tell(() -> showExportFxPackDialog(editor, project)));
            }
            // every saved project of the projects folder into one pack in one go, instead of opening and
            // exporting them one by one (what authors with a dozen effects were doing)
            export.leaf("photon.export_fxpack_all", () -> Minecraft.getInstance().tell(() -> showExportAllFxPackDialog(editor, project)));
        });
        menu.leaf(Icons.IMPORT, "photon.convert_fx", () -> showConvertFxDialog(editor));
        menu.leaf(Icons.FOLDER, "photon.manage_fxpack", () -> showManageFxPackDialog(editor));
    }

    // ---- export ------------------------------------------------------------------------------------

    private static void showSaveProjectDialog(Editor editor, FXProject project) {
        var root = PhotonPaths.getProjectsDir();
        var currentFile = editor.getCurrentProjectFile();
        var name = currentFile != null ? baseName(currentFile, FXProject.TYPE.getSuffix()) : "effect";
        var target = new File(root, name + FXProject.TYPE.getSuffix());
        for (int i = 1; target.exists(); i++) target = new File(root, name + "_" + i + FXProject.TYPE.getSuffix());
        Dialog.showFileDialog("photon.save_project", root, false, target, Dialog.suffixFilter(FXProject.TYPE.getSuffix()), file -> {
            if (file == null || file.isDirectory()) return;
            var projectFile = withSuffix(file, FXProject.TYPE.getSuffix());
            if (projectFile.exists()) {
                Dialog.showCheckBox("photon.save_project", Component.translatable("photon.convert_fx.overwrite", projectFile.getName()), overwrite -> {
                    if (overwrite) saveProject(editor, project, projectFile);
                }).show(editor);
            } else {
                saveProject(editor, project, projectFile);
            }
        }).show(editor.getModularUI());
    }

    private static void saveProject(Editor editor, FXProject project, File target) {
        try {
            FXProject.TYPE.saveProjectToFile(project, target);
            notify(editor, "photon.save_project", Component.translatable("photon.save_project.saved", target.getAbsolutePath()));
        } catch (Exception e) {
            Photon.LOGGER.error("Failed to save Photon project to {}", target, e);
            showError(editor, "photon.save_project", e);
        }
    }

    private static void showExportFxDialog(Editor editor, FXProject project) {
        var fx = project.getFx();
        var directory = new File(PhotonPaths.getAssetsDir(), "%s/fx/".formatted(Photon.MOD_ID));
        var projectFile = editor.getCurrentProjectFile();
        var name = projectFile != null ? baseName(projectFile, FXProject.TYPE.getSuffix()) : "effect";
        Dialog.showFileDialog("ldlib.gui.editor.tips.save_as", directory, false, new File(directory, name + FX.SUFFIX),
                Dialog.suffixFilter(FX.SUFFIX), file -> {
                    if (file == null || file.isDirectory()) return;
                    var target = withSuffix(file, FX.SUFFIX);
                    var id = FXInstanceEditing.idOf(target);
                    if (id != null && refuseCycle(editor, project, id)) return;
                    try {
                        project.bakeEditorRoot();
                        var fileData = fx.serializeNBT(Platform.getFrozenRegistry());
                        // stamp the format version so FXHelper can run the datafixer on future loads
                        fileData.putInt("version", FXProject.VERSION);
                        NbtIo.writeCompressed(fileData, target);
                        if (id != null) project.addKnownAs(id);
                        // The Photon workspace pack is mounted when resources load. Exporting into
                        // its folder at runtime must reload packs before commands can resolve the new FX.
                        Minecraft.getInstance().reloadResourcePacks().whenComplete((ignored, failure) ->
                                Minecraft.getInstance().execute(() -> {
                                    if (failure != null) {
                                        Photon.LOGGER.error("Failed to reload resources after exporting FX {}", target, failure);
                                        notify(editor, "photon.export_fx", Component.translatable(
                                                "photon.export_fx.reload_failed", target.getAbsolutePath()));
                                        return;
                                    }
                                    FXHelper.clearCache();
                                    notify(editor, "photon.export_fx", Component.translatable(
                                            "photon.export_fx.reloaded", id == null ? target.getAbsolutePath() : id.toString()));
                                }));
                    } catch (Exception e) {
                        Photon.LOGGER.error("Failed to export fx to {}", target, e);
                        showError(editor, "photon.export_fx", e);
                    }
                }).show(editor.getModularUI());
    }

    private static void showExportFxPackDialog(Editor editor, FXProject project) {
        var fx = project.getFx();
        var directory = FXPacks.getFxPacksDir();
        var sourceFile = editor.getCurrentProjectFile();
        var suggestedName = sourceFile != null ? baseName(sourceFile, FXProject.TYPE.getSuffix()) : "effect";
        Dialog.showFileDialog("ldlib.gui.editor.tips.save_as", directory, false, new File(directory, suggestedName + FXPacks.SUFFIX),
                Dialog.suffixFilter(FXPacks.SUFFIX), file -> {
                    if (file == null || file.isDirectory()) return;
                    var packFile = withSuffix(file, FXPacks.SUFFIX);
                    // the fx's id becomes <packname>:<name>
                    var projectFile = editor.getCurrentProjectFile();
                    var defaultName = projectFile != null ? baseName(projectFile, FXProject.TYPE.getSuffix()) : "effect";
                    Dialog.stringEditorDialog("photon.export_fxpack.fx_name", defaultName, null,
                            name -> exportIntoFxPack(editor, project, packFile, name)).show(editor);
                }).show(editor.getModularUI());
    }

    private static void exportIntoFxPack(Editor editor, FXProject project, File packFile, String fxName) {
        var fx = project.getFx();
        var namespace = baseName(packFile, FXPacks.SUFFIX);
        var fxId = FXPackExporter.fxId(namespace, fxName);
        if (refuseCycle(editor, project, fxId)) return;
        project.bakeEditorRoot();
        FXPackExporter.Result result;
        try {
            result = FXPackExporter.exportInto(packFile, namespace, fxName, fx, Platform.getFrozenRegistry());
        } catch (Exception e) {
            Photon.LOGGER.error("Failed to export fx into {}", packFile, e);
            showError(editor, "photon.export_fxpack", e);
            return;
        }
        result.warnings().forEach(warning -> Photon.LOGGER.warn("fxpack export: {}", warning));
        project.addKnownAs(result.fxId());
        Photon.LOGGER.info("Exported fx '{}' into {} ({} files)", result.fxId(), packFile, result.fileCount());
        Component message = Component.translatable("photon.fxpack.exported", result.fxId().toString(), packFile.getName());
        if (!result.warnings().isEmpty()) {
            message = join(message, Component.translatable("photon.fxpack.warnings", result.warnings().size()));
        }
        reportResolution(editor, packFile, result.fxId(), message);
    }

    /** Tells the author what playing the fx in game loads now, and offers the reload a pack new to the game needs. */
    private static void reportResolution(Editor editor, File packFile, ResourceLocation fxId, Component message) {
        if (!FXPacks.isLoadable(packFile)) {
            notify(editor, "photon.export_fxpack", join(message, Component.translatable("photon.fxpack.not_loadable")));
            return;
        }
        var resolution = FXPacks.resolve(packFile, fxId);
        switch (resolution.status()) {
            case LIVE -> notify(editor, "photon.export_fxpack", join(message, Component.translatable("photon.fxpack.live")));
            case SHADOWED -> notify(editor, "photon.export_fxpack",
                    join(message, Component.translatable("photon.fxpack.shadowed", resolution.sourcePackId())));
            case NOT_MOUNTED -> {
                // the folder watcher (FxPackWatcher) mounts the pack in place on its own a second or two after the file
                // stops changing, with no reload, and takes a reload started from this box as settling the matter, so
                // the box is the "do it now" shortcut rather than the only way to make the export usable
                Dialog.showCheckBox("photon.export_fxpack",
                        join(message, Component.translatable("photon.fxpack.not_mounted")), reload -> {
                            if (reload) {
                                Minecraft.getInstance().reloadResourcePacks();
                            }
                        }).show(editor);
            }
        }
    }

    // ---- export all --------------------------------------------------------------------------------

    /**
     * One effect the batch export offers: its file — a saved {@code .fxproj}, or a playable {@code .fx} of the
     * workspace — and the name it is exported as (the id becomes {@code <pack>:<fxName>}, the way the one-project
     * export names it after the file). {@code standsFor} is the id the file already plays as, when it has one: an
     * {@code editfx/} working copy's effect, or the {@code .fx}'s own id; null for a plain project.
     */
    record ProjectCandidate(File file, String fxName, @Nullable ResourceLocation standsFor) {
        /** A playable definition rather than an editor project. */
        boolean definition() {
            return file.getName().endsWith(FX.SUFFIX);
        }
    }

    /**
     * Every {@code .fxproj} under the configured project roots, named by its path under the first root that supplies it.
     * The working copies {@code /photon fx editfx} writes under {@code editfx/}
     * are named by the effect they edit (its path), so exporting them into the pack they came from replaces it.
     */
    static List<ProjectCandidate> findProjects(File projectsDir) {
        return findProjects(List.of(projectsDir));
    }

    /** Current workspace first, then the Photon 2 and Photon 1 asset trees older builds used for projects. */
    static List<ProjectCandidate> findProjects(List<File> projectRoots) {
        var out = new ArrayList<ProjectCandidate>();
        var seenNames = new java.util.HashSet<String>();
        var suffix = FXProject.TYPE.getSuffix();
        for (var projectsDir : projectRoots) {
            var root = projectsDir.getAbsoluteFile().toPath().normalize();
            if (!Files.isDirectory(root)) continue;
            try (var walk = Files.walk(root)) {
                walk.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(suffix))
                        .sorted()
                        .forEach(path -> {
                            var relative = root.relativize(path).toString().replace('\\', '/');
                            var name = relative.substring(0, relative.length() - suffix.length());
                            ResourceLocation edited = null;
                            if (name.startsWith("editfx/")) {
                                edited = FXProject.editFxIdFromProjectFile(path.toFile(), projectsDir);
                                if (edited == null) return; // not <namespace>/<path>: nothing it stands for
                                name = edited.getPath();
                            }
                            if (!seenNames.add(name)) {
                                Photon.LOGGER.warn("Skipping duplicate FX project name {} from {}", name, path);
                                return;
                            }
                            out.add(new ProjectCandidate(path.toFile(), name, edited));
                        });
            } catch (java.io.IOException e) {
                Photon.LOGGER.error("Could not list the projects in {}", projectsDir, e);
            }
        }
        return out;
    }

    /**
     * Every {@code .fx} under {@code assets/<namespace>/fx/} of the given asset roots, each named by its path under
     * {@code fx/} — its id's path, the name an {@code editfx/} copy of it gets too — in root order, then path order.
     * The ids in {@code covered} are left out, and an id met twice (the same effect in two roots) is listed once,
     * from the first root. A file whose name no id allows (uppercase, a space: Export FX writes what was typed, and
     * the game never loads it) is offered all the same, standing for no id; the pack names it the sanitized way the
     * one-project export does.
     */
    static List<ProjectCandidate> findDefinitions(List<File> assetRoots, java.util.Set<ResourceLocation> covered) {
        var out = new ArrayList<ProjectCandidate>();
        var seen = new java.util.HashSet<>(covered);
        for (var assets : assetRoots) {
            var namespaces = assets.getAbsoluteFile().listFiles(File::isDirectory);
            if (namespaces == null) continue;
            java.util.Arrays.sort(namespaces);
            for (var namespace : namespaces) {
                var fxDir = new File(namespace, "fx").toPath();
                if (!Files.isDirectory(fxDir)) continue;
                try (var walk = Files.walk(fxDir)) {
                    walk.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(FX.SUFFIX))
                            .sorted()
                            .forEach(path -> {
                                var relative = fxDir.relativize(path).toString().replace('\\', '/');
                                var name = relative.substring(0, relative.length() - FX.SUFFIX.length());
                                var id = LDLib2.isValidResourceLocation(namespace.getName() + ":" + name)
                                        ? new ResourceLocation(namespace.getName(), name) : null;
                                if (id != null && !seen.add(id)) return; // a working copy, or an earlier root, stands for it
                                out.add(new ProjectCandidate(path.toFile(), name, id));
                            });
                } catch (java.io.IOException e) {
                    Photon.LOGGER.error("Could not list the effects in {}", fxDir, e);
                }
            }
        }
        return out;
    }

    /**
     * What the batch export offers: every saved project, then every playable {@code .fx} of the workspace that no
     * project already stands for — an {@code editfx/} working copy is the same effect as the {@code .fx} it edits (and
     * carries the author's unsaved edits when it is the open project), and a project named like an {@code .fx} is
     * exported as that name, so the {@code .fx} would only be skipped as a name taken twice. Converted Photon 1
     * effects, {@code Export FX} output and effects edited in place all live as {@code .fx} under
     * {@code photon/assets} (older ones under {@code ldlib2/assets} and {@code ldlib/assets}); a batch that listed only
     * the new workspace's projects left most of an author's effects behind ("only 20 exported, and only the .fxproj").
     */
    static List<ProjectCandidate> findCandidates(File projectsDir, List<File> assetRoots) {
        return findCandidates(projectRoots(projectsDir), assetRoots);
    }

    static List<ProjectCandidate> findCandidates(List<File> projectRoots, List<File> assetRoots) {
        var out = new ArrayList<>(findProjects(projectRoots));
        var covered = new java.util.HashSet<ResourceLocation>();
        var names = new java.util.HashSet<String>();
        for (var project : out) {
            if (project.standsFor() != null) covered.add(project.standsFor());
            names.add(project.fxName());
        }
        for (var definition : findDefinitions(assetRoots, covered)) {
            if (names.contains(definition.fxName())) {
                Photon.LOGGER.info("fxpack export: {} is exported from the project of the same name, not listed twice", definition.file());
                continue;
            }
            out.add(definition);
        }
        return out;
    }

    /** The folders whose {@code assets/<namespace>/fx/*.fx} the batch export offers, newest first. */
    static List<File> workspaceAssetRoots() {
        return List.of(PhotonPaths.getAssetsDir(), LDLib2.getAssetsDir(), photon1AssetsRoot());
    }

    /** Projects written under the workspace or either older editor asset tree. */
    static List<File> projectRoots(File projectsDir) {
        return List.of(projectsDir, LDLib2.getAssetsDir(), photon1AssetsRoot());
    }

    private static File photon1AssetsRoot() {
        return Platform.getGamePath().resolve("ldlib/assets").toFile();
    }

    /** Find the file backing a loaded FX id in the same order as the editor's mounted compatibility packs. */
    static File findFxFile(ResourceLocation id, List<File> assetRoots) {
        if (!PhotonPaths.isSafeAssetLocation(id)) {
            throw new IllegalArgumentException("Unsafe FX resource location: " + id);
        }
        for (var assets : assetRoots) {
            var file = fxFile(assets, id);
            if (file.isFile()) return file;
        }
        return null;
    }

    private static void showExportAllFxPackDialog(Editor editor, @Nullable FXProject openProject) {
        var candidates = findCandidates(PhotonPaths.getProjectsDir(), workspaceAssetRoots());
        if (candidates.isEmpty()) {
            notify(editor, "photon.export_fxpack_all", Component.translatable("photon.export_fxpack_all.none",
                    PhotonPaths.getProjectsDir().getAbsolutePath(), PhotonPaths.getAssetsDir().getAbsolutePath()));
            return;
        }
        var directory = FXPacks.getFxPacksDir();
        Dialog.showFileDialog("ldlib.gui.editor.tips.save_as", directory, false, new File(directory, "effects" + FXPacks.SUFFIX),
                Dialog.suffixFilter(FXPacks.SUFFIX), file -> {
                    if (file == null || file.isDirectory()) return;
                    showExportAllSelection(editor, openProject, withSuffix(file, FXPacks.SUFFIX), candidates);
                }).show(editor.getModularUI());
    }

    private static final String EXPORT_ALL_SIZE_KEY = "photon_export_all_selection";

    /** Lists what goes into the pack as what, every project ticked; the author unticks the ones to leave out. */
    private static void showExportAllSelection(Editor editor, @Nullable FXProject openProject, File packFile,
                                               List<ProjectCandidate> candidates) {
        var namespace = baseName(packFile, FXPacks.SUFFIX);
        var remembered = PhotonDialogSizes.get(EXPORT_ALL_SIZE_KEY);
        float width = remembered != null ? remembered.x : PACK_CONTENTS_WIDTH;
        float height = remembered != null ? remembered.y : PACK_CONTENTS_HEIGHT;
        var dialog = new Dialog().windowMode(
                editor.getPositionX() + Math.max(0, (editor.getSizeWidth() - width) / 2f),
                editor.getPositionY() + Math.max(0, (editor.getSizeHeight() - height) / 2f),
                width, height);
        PhotonDialogSizes.remember(dialog, EXPORT_ALL_SIZE_KEY);
        dialog.setTitle("photon.export_fxpack_all");
        dialog.addContent(wrappedLabel(Component.translatable("photon.export_fxpack_all.intro", candidates.size(), packFile.getName())));
        var list = new ScrollerView();
        list.scrollerStyle(style -> style.mode(ScrollerMode.VERTICAL));
        list.layout(layout -> {
            layout.widthPercent(100);
            layout.flex(1);
        });
        var selected = new java.util.LinkedHashSet<>(candidates);
        for (var candidate : candidates) {
            var fxId = FXPackExporter.fxId(namespace, candidate.fxName());
            var row = new UIElement().layout(layout -> {
                layout.widthPercent(100);
                layout.flexDirection(FlexDirection.ROW);
                layout.alignItems(AlignItems.CENTER);
                layout.gapAll(4);
            });
            var toggle = new Toggle().noText().setOn(true, false).setOnToggleChanged(on -> {
                if (on) selected.add(candidate);
                else selected.remove(candidate);
            });
            var text = Component.translatable("photon.export_fxpack_all.row", fxId.toString(), shownPath(candidate.file()));
            // a long row is cut at the window, rolls while hovered and reads whole in the tooltip
            var label = new Label().setText(text)
                    .textStyle(style -> style.textWrap(TextWrap.HOVER_ROLL))
                    .layout(layout -> layout.flex(1).minWidth(0));
            label.setOverflowVisible(false);
            label.style(style -> style.tooltips(text));
            list.addScrollViewChild(row.addChildren(toggle, label));
        }
        dialog.addContent(list);
        dialog.addButton(new Button().setOnClick(e -> {
            dialog.close();
            exportAllIntoFxPack(editor, openProject, packFile, candidates.stream().filter(selected::contains).toList());
        }).setText("photon.export_fxpack_all.export").addClass("__confirm-button__"));
        dialog.addButton(new Button().setOnClick(e -> dialog.close()).setText("ldlib.gui.tips.cancel"));
        dialog.show(editor);
    }

    /** What one batch export did, for the summary: the ids written, the project files left out, warnings logged. */
    record BatchOutcome(List<ResourceLocation> exported, List<String> skipped, int warnings) {
    }

    private static void exportAllIntoFxPack(Editor editor, @Nullable FXProject openProject, File packFile,
                                            List<ProjectCandidate> chosen) {
        var namespace = baseName(packFile, FXPacks.SUFFIX);
        var outcome = exportProjects(openProject, editor.getCurrentProjectFile(), packFile, namespace, chosen);
        Component message = Component.translatable("photon.export_fxpack_all.exported", outcome.exported().size(), packFile.getName());
        if (!outcome.skipped().isEmpty()) {
            message = join(message, Component.translatable("photon.export_fxpack_all.skipped",
                    outcome.skipped().size(), String.join(", ", outcome.skipped())));
        }
        if (outcome.warnings() > 0) {
            message = join(message, Component.translatable("photon.fxpack.warnings", outcome.warnings()));
        }
        if (outcome.exported().isEmpty()) {
            notify(editor, "photon.export_fxpack_all", message);
            return;
        }
        reportResolution(editor, packFile, outcome.exported().get(0), message);
    }

    /**
     * Exports {@code chosen} into {@code packFile} one after another (the pack accumulates, shared resources are
     * stored once). The open project is exported as it is in the editor, unsaved edits included, like the
     * one-project export; the others are read from their files — a playable {@code .fx} is converted in memory,
     * nothing is written next to it. A candidate that fails — unreadable, a cycle, a name another one already
     * took — is logged and skipped, not the reason to stop the rest. Without dialogs so the smoke test can drive it.
     */
    static BatchOutcome exportProjects(@Nullable FXProject openProject, @Nullable File openProjectFile, File packFile,
                                       String namespace, List<ProjectCandidate> chosen) {
        var exported = new ArrayList<ResourceLocation>();
        var skipped = new ArrayList<String>();
        var warnings = 0;
        var taken = new java.util.HashSet<ResourceLocation>();
        for (var candidate : chosen) {
            var fxId = FXPackExporter.fxId(namespace, candidate.fxName());
            var shortName = candidate.file().getName();
            if (!taken.add(fxId)) {
                Photon.LOGGER.warn("fxpack export: {} would also export as {}, which another project already did; skipped",
                        candidate.file(), fxId);
                skipped.add(shortName);
                continue;
            }
            FXProject project;
            try {
                project = openProject != null && sameFile(candidate.file(), openProjectFile)
                        ? openProject : load(candidate);
            } catch (Exception e) {
                Photon.LOGGER.error("fxpack export: could not read {}", candidate.file(), e);
                skipped.add(shortName);
                continue;
            }
            var through = cycleThrough(project, fxId);
            if (through != null) {
                Photon.LOGGER.warn("fxpack export: exporting {} as {} would make an FX instance in it place itself (through {}); skipped",
                        candidate.file(), fxId, through);
                skipped.add(shortName);
                continue;
            }
            project.bakeEditorRoot();
            FXPackExporter.Result result;
            try {
                result = FXPackExporter.exportInto(packFile, namespace, candidate.fxName(), project.getFx(), Platform.getFrozenRegistry());
            } catch (Exception e) {
                Photon.LOGGER.error("fxpack export: failed to export {} into {}", candidate.file(), packFile, e);
                skipped.add(shortName);
                continue;
            }
            result.warnings().forEach(warning -> Photon.LOGGER.warn("fxpack export ({}): {}", result.fxId(), warning));
            warnings += result.warnings().size();
            project.addKnownAs(result.fxId());
            exported.add(result.fxId());
            Photon.LOGGER.info("Exported fx '{}' from {} into {} ({} files)", result.fxId(), shortName, packFile, result.fileCount());
        }
        return new BatchOutcome(exported, skipped, warnings);
    }

    private static boolean sameFile(File a, @Nullable File b) {
        if (b == null) return false;
        try {
            return a.getCanonicalFile().equals(b.getCanonicalFile());
        } catch (java.io.IOException e) {
            return a.getAbsoluteFile().equals(b.getAbsoluteFile());
        }
    }

    private static FXProject loadProject(File file) throws Exception {
        if (FXProject.TYPE.loadProjectFromFile(file) instanceof FXProject project) return project;
        throw new IllegalStateException(file + " is not a Photon FX project");
    }

    /**
     * What a candidate exports: the saved project read back, or — for a playable {@code .fx} — the definition
     * converted in memory the way {@code /photon fx editfx} opens one, knowing the id it plays as so an FX instance
     * leading back to it reads as the cycle it is. No project file is written.
     */
    private static FXProject load(ProjectCandidate candidate) throws Exception {
        if (!candidate.definition()) return loadProject(candidate.file());
        var tag = FXProjectConverter.readFileTag(candidate.file());
        var result = FXProjectConverter.convertInMemory(tag, candidate.standsFor());
        result.warnings().forEach(warning -> Photon.LOGGER.warn("fxpack export ({}): {}", candidate.file(), warning));
        return result.project();
    }

    /**
     * A candidate's file the way the author knows it: under the projects folder relative to it (the way projects
     * were always shown), elsewhere relative to the game folder ({@code photon/assets/<ns>/fx/<name>.fx}).
     */
    private static String shownPath(File file) {
        var path = file.getAbsoluteFile().toPath();
        var projects = PhotonPaths.getProjectsDir().getAbsoluteFile().toPath();
        if (path.startsWith(projects)) return projects.relativize(path).toString().replace('\\', '/');
        var game = Platform.getGamePath().toAbsolutePath();
        if (path.startsWith(game)) return game.relativize(path).toString().replace('\\', '/');
        return path.toString();
    }

    // ---- conversion --------------------------------------------------------------------------------

    private static void showConvertFxDialog(Editor editor) {
        var fxDir = new File(PhotonPaths.getAssetsDir(), Photon.MOD_ID + "/fx");
        Dialog.showFileDialog("photon.convert_fx", Platform.getGamePath().toFile(), true,
                fxDir.isDirectory() ? fxDir : PhotonPaths.getAssetsDir(), Dialog.suffixFilter(FX.SUFFIX), file -> {
                    if (file == null || !file.isFile()) return;
                    pickProjectFile(editor, baseName(file, FX.SUFFIX), projectFile -> openConverted(editor, projectFile,
                            () -> FXProjectConverter.convertFile(file, projectFile)));
                }).show(editor);
    }

    /** Asks where a converted project goes, confirming before it replaces an existing file. */
    private static void pickProjectFile(Editor editor, String name, Consumer<File> onPicked) {
        var root = PhotonPaths.getProjectsDir();
        var suffix = FXProject.TYPE.getSuffix();
        var defaultFile = new File(root, name + suffix);
        for (int i = 1; defaultFile.exists(); i++) {
            defaultFile = new File(root, name + "_" + i + suffix);
        }
        Dialog.showFileDialog("photon.convert_fx.save_as", root, false, defaultFile, Dialog.suffixFilter(suffix), file -> {
            if (file == null || file.isDirectory()) return;
            var projectFile = withSuffix(file, suffix);
            if (!projectFile.exists()) {
                onPicked.accept(projectFile);
                return;
            }
            Dialog.showCheckBox("photon.convert_fx", Component.translatable("photon.convert_fx.overwrite", projectFile.getName()),
                    overwrite -> {
                        if (overwrite) {
                            onPicked.accept(projectFile);
                        }
                    }).show(editor);
        }).show(editor);
    }

    @FunctionalInterface
    private interface Conversion {
        FXProjectConverter.Result run() throws Exception;
    }

    private static void openConverted(Editor editor, File projectFile, Conversion conversion) {
        FXProjectConverter.Result result;
        try {
            result = conversion.run();
        } catch (Exception e) {
            Photon.LOGGER.error("Failed to convert fx into {}", projectFile, e);
            showError(editor, "photon.convert_fx", e);
            return;
        }
        result.warnings().forEach(warning -> Photon.LOGGER.warn("fx conversion: {}", warning));
        var current = editor.getCurrentProjectFile();
        if (current != null && current.getAbsoluteFile().toPath().normalize()
                .equals(projectFile.getAbsoluteFile().toPath().normalize())) {
            // its file was replaced on purpose: offering to save the old project over it would undo that
            editor.closeCurrentProject(false, null);
        }
        editor.loadProject(result.project(), projectFile);
        if (!result.warnings().isEmpty()) {
            notify(editor, "photon.convert_fx", Component.translatable("photon.convert_fx.missing", result.warnings().size()));
        }
    }

    // ---- pack management ---------------------------------------------------------------------------

    private static void showManageFxPackDialog(Editor editor) {
        Dialog.showFileDialog("photon.manage_fxpack", FXPacks.getFxPacksDir(), true,
                Dialog.suffixFilter(FXPacks.SUFFIX), file -> {
                    if (file != null && file.isFile()) {
                        showFxPackContents(editor, file);
                    }
                }).show(editor);
    }

    private static final String PACK_CONTENTS_SIZE_KEY = "photon.manage_fxpack.contents";
    private static final float PACK_CONTENTS_WIDTH = 360;
    private static final float PACK_CONTENTS_HEIGHT = 240;

    /** A pack's effects, each one convertible into a project or removable from the pack. */
    private static void showFxPackContents(Editor editor, File packFile) {
        var fxIds = listFx(editor, packFile);
        if (fxIds == null) return;
        var remembered = PhotonDialogSizes.get(PACK_CONTENTS_SIZE_KEY);
        float width = remembered != null ? remembered.x : PACK_CONTENTS_WIDTH;
        float height = remembered != null ? remembered.y : PACK_CONTENTS_HEIGHT;
        var dialog = new Dialog().windowMode(
                editor.getPositionX() + Math.max(0, (editor.getSizeWidth() - width) / 2f),
                editor.getPositionY() + Math.max(0, (editor.getSizeHeight() - height) / 2f),
                width, height);
        PhotonDialogSizes.remember(dialog, PACK_CONTENTS_SIZE_KEY);
        dialog.setTitle(packFile.getName());
        var notices = new UIElement().layout(layout -> {
            layout.widthPercent(100);
            layout.gapAll(2);
        });
        var list = new ScrollerView();
        list.scrollerStyle(style -> style.mode(ScrollerMode.VERTICAL));
        list.layout(layout -> {
            layout.widthPercent(100);
            layout.flex(1);
        });
        var all = new ArrayList<>(fxIds);
        var query = new String[]{""};
        var contents = new PackContents(editor, dialog, packFile, notices, list, all, query);
        var search = new TextField();
        search.setId("photon_fxpack_search");
        search.layout(layout -> layout.widthPercent(100).height(16));
        search.setTextResponder(word -> {
            query[0] = word == null ? "" : word;
            contents.fill();
        });
        contents.fill();
        dialog.addContent(notices);
        dialog.addContent(new Label().setText("photon.manage_fxpack.search"));
        dialog.addContent(search);
        dialog.addContent(list);
        dialog.addButton(new Button().setOnClick(e -> dialog.close())
                .setText("ldlib.gui.tips.confirm").addClass("__confirm-button__"));
        dialog.show(editor);
    }

    @Nullable
    private static List<ResourceLocation> listFx(Editor editor, File packFile) {
        try {
            // zip order is arbitrary; a long list has to be scannable
            return FXPacks.listFx(packFile).stream().sorted(Comparator.comparing(ResourceLocation::toString)).toList();
        } catch (Exception e) {
            Photon.LOGGER.error("Failed to read fx pack {}", packFile, e);
            showError(editor, "photon.manage_fxpack", e);
            return null;
        }
    }

    private record PackContents(Editor editor, Dialog dialog, File packFile, UIElement notices, ScrollerView list,
                               List<ResourceLocation> all, String[] query) {
        void fill() {
            notices.clearAllChildren();
            if (!FXPacks.isLoadable(packFile)) {
                notices.addChild(wrappedLabel(Component.translatable("photon.fxpack.not_loadable")));
            } else if (!FXPacks.isMounted(packFile)) {
                notices.addChildren(wrappedLabel(Component.translatable("photon.manage_fxpack.not_mounted")),
                        new Button().setText("photon.fxpack.reload").setOnClick(e -> {
                            dialog.close();
                            Minecraft.getInstance().reloadResourcePacks();
                        }));
            }
            notices.setDisplay(!notices.getChildren().isEmpty());
            list.clearAllScrollViewChildren();
            var search = query[0] == null ? "" : query[0].toLowerCase(Locale.ROOT);
            var shown = 0;
            for (var fxId : all) {
                if (!search.isEmpty() && !fxId.toString().toLowerCase(Locale.ROOT).contains(search)) continue;
                list.addScrollViewChild(row(fxId));
                shown++;
            }
            if (shown == 0) {
                list.addScrollViewChild(new Label().setText("photon.manage_fxpack.empty"));
            }
        }

        private UIElement row(ResourceLocation fxId) {
            var row = new UIElement().layout(layout -> {
                layout.widthPercent(100);
                layout.flexDirection(FlexDirection.ROW);
                layout.alignItems(AlignItems.CENTER);
                layout.gapAll(4);
            });
            var name = fxId.getPath().substring(fxId.getPath().lastIndexOf('/') + 1);
            // a long id is cut at the buttons, rolls while hovered and reads whole in the tooltip
            var label = new Label().setText(fxId.toString())
                    .textStyle(style -> style.textWrap(TextWrap.HOVER_ROLL))
                    .layout(layout -> layout.flex(1).minWidth(0));
            label.setOverflowVisible(false);
            label.style(style -> style.tooltips(Component.literal(fxId.toString())));
            return row.addChildren(label,
                    ResourceDialogs.iconButton(Icons.IMPORT, "photon.manage_fxpack.convert", e ->
                            pickProjectFile(editor, name, projectFile -> {
                                dialog.close();
                                openConverted(editor, projectFile,
                                        () -> FXProjectConverter.convertPacked(packFile, fxId, projectFile));
                            })),
                    ResourceDialogs.iconButton(Icons.DELETE, "photon.manage_fxpack.remove", e -> confirmRemove(fxId)));
        }

        private void confirmRemove(ResourceLocation fxId) {
            Dialog.showCheckBox("photon.manage_fxpack", Component.translatable("photon.manage_fxpack.remove_confirm", fxId.toString()),
                    remove -> {
                        if (!remove) return;
                        try {
                            // garbage-collects the resources nothing else in the pack uses
                            FXPacks.removeFx(packFile, fxId);
                        } catch (Exception e) {
                            Photon.LOGGER.error("Failed to remove {} from {}", fxId, packFile, e);
                            showError(editor, "photon.manage_fxpack", e);
                            return;
                        }
                        var fxIds = listFx(editor, packFile);
                        if (fxIds == null) {
                            dialog.close();
                            return;
                        }
                        // refilled in place: the window keeps its position, size and scroll
                        all.clear();
                        all.addAll(fxIds);
                        fill();
                        dialog.focus();
                    }).show(editor);
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static void showError(Editor editor, String title, Exception e) {
        notify(editor, title, e instanceof FXPacks.PackInUseException
                ? Component.translatable("photon.fxpack.in_use")
                : Component.translatable("photon.fxpack.failed", String.valueOf(e.getMessage())));
    }

    /**
     * Whether exporting {@code project} as {@code id} would make one of its FX instances place it inside
     * itself; if so the author is told through which effect.
     */
    private static boolean refuseCycle(Editor editor, FXProject project, ResourceLocation id) {
        var through = cycleThrough(project, id);
        if (through == null) return false;
        notify(editor, "photon.fx_instance", Component.translatable("photon.fx_instance.export_cycle", id.toString(), through.toString()));
        return true;
    }

    /** The effect through which {@code project} exported as {@code id} would place itself, or null. */
    @Nullable
    public static ResourceLocation cycleThrough(FXProject project, ResourceLocation id) {
        for (var object : project.getFx().getFxData().objects()) {
            if (!(object instanceof FXInstanceObject instance) || instance.getFx() == null) continue;
            if (instance.getFx().equals(id)) return id;
            for (var placed : FXInstances.templates().closure(instance.getFx())) {
                if (placed.equals(id)) return instance.getFx();
            }
        }
        return null;
    }

    /** Workspace file that plays as {@code id}: {@code photon/assets/<ns>/fx/<path>.fx}. */
    public static File playableFile(ResourceLocation id) {
        return fxFile(PhotonPaths.getAssetsDir(), id);
    }

    /** Build a definition path without allowing a resource id to escape its assets root. */
    private static File fxFile(File assets, ResourceLocation id) {
        if (!PhotonPaths.isSafeAssetLocation(id)) {
            throw new IllegalArgumentException("Unsafe FX resource location: " + id);
        }
        try {
            var root = assets.getCanonicalFile().toPath();
            var target = root.resolve(id.getNamespace()).resolve("fx")
                    .resolve(id.getPath() + FX.SUFFIX).toFile().getCanonicalFile().toPath();
            if (!target.startsWith(root)) {
                throw new IllegalArgumentException("FX resource location escapes its assets root: " + id);
            }
            return target.toFile();
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("Could not safely resolve FX resource location: " + id, e);
        }
    }

    /**
     * Write the project's definition as the playable {@code .fx} for {@code id} and drop the cached copy
     * so the next {@link FXHelper#getFX} reads this file. The Photon workspace pack sits at the top of
     * the pack list, so this replaces a mod or .fxpack of the same id without F3+T.
     */
    public static void writePlayable(FXProject project, ResourceLocation id) throws Exception {
        var target = playableFile(id);
        project.bakeEditorRoot();
        var targetPath = target.toPath();
        var parent = targetPath.getParent();
        if (parent != null) java.nio.file.Files.createDirectories(parent);
        var fileData = project.getFx().serializeNBT(Platform.getFrozenRegistry());
        fileData.putInt("version", FXProject.VERSION);
        var temporary = targetPath.resolveSibling(targetPath.getFileName() + ".tmp");
        try {
            java.nio.file.Files.deleteIfExists(temporary);
            NbtIo.writeCompressed(fileData, temporary.toFile());
            try {
                java.nio.file.Files.move(temporary, targetPath,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                java.nio.file.Files.move(temporary, targetPath,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            java.nio.file.Files.deleteIfExists(temporary);
        }
        project.addKnownAs(id);
        FXHelper.invalidate(java.util.List.of(id));
        int live = com.lowdragmc.photon.client.fx.FXEffectExecutor.replacePlaying(id);
        Photon.LOGGER.info("Replaced playable FX {} at {} ({} playing)", id, target.getAbsolutePath(), live);
        var player = Minecraft.getInstance().player;
        if (player != null) {
            player.sendSystemMessage(live > 0
                    ? Component.translatable("photon.editfx.replaced_live", id.toString(), live)
                    : Component.translatable("photon.editfx.replaced", id.toString()));
        }
    }

    /**
     * Load {@code id} as an editor project that, when saved, writes back over the playable {@code .fx}.
     *
     * @return null if no definition is loaded under that id
     */
    @Nullable
    public static FXProject projectFromFx(ResourceLocation id) throws Exception {
        if (!PhotonPaths.isSafeAssetLocation(id)) {
            throw new IllegalArgumentException("Unsafe FX resource location: " + id);
        }
        var tag = FXHelper.readTag(id);
        if (tag == null) return null;
        var result = FXProjectConverter.convertInMemory(tag, id);
        result.warnings().forEach(warning -> Photon.LOGGER.warn("photon fx editfx {}: {}", id, warning));
        result.project().setReplacePlayable(id);
        return result.project();
    }

    /**
     * {@code /photon fx editfx}: open the editor with that effect. Saving the project replaces the
     * playable workspace copy of the same id.
     *
     * @return false if the id is not loaded
     */
    public static boolean openForEdit(ResourceLocation id) throws Exception {
        if (!PhotonPaths.isSafeAssetLocation(id)) {
            throw new IllegalArgumentException("Unsafe FX resource location: " + id);
        }
        var project = projectFromFx(id);
        if (project == null) return false;
        PhotonPaths.ensureDirectories();
        try {
            var projectRoot = PhotonPaths.getProjectsDir().getCanonicalFile().toPath();
            var projectPath = projectRoot.resolve("editfx").resolve(id.getNamespace())
                    .resolve(id.getPath() + FXProject.TYPE.getSuffix()).toFile().getCanonicalFile().toPath();
            if (!projectPath.startsWith(projectRoot)) {
                throw new IllegalArgumentException("FX editor project path escapes the Photon workspace: " + id);
            }
            var projectFile = projectPath.toFile();
            var parent = projectFile.getParentFile();
            if (parent != null) parent.mkdirs();
            // write the working project without also exporting the playable overlay (that happens on Save)
            var replace = project.getReplacePlayable();
            project.setReplacePlayable(null);
            try {
                FXProject.TYPE.saveProjectToFile(project, projectFile);
            } finally {
                project.setReplacePlayable(replace);
            }
            var editor = FXEditor.openScreen();
            editor.loadProject(project, projectFile);
            if (editor.getCurrentProject() instanceof FXProject loaded) {
                loaded.setReplacePlayable(id);
                loaded.addKnownAs(id);
            }
            return true;
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("Could not safely resolve FX editor project path: " + id, e);
        }
    }

    /** Open the source of an FX instance: the {@code .fx} under the editor's assets folder, converted into a project. */
    public static void openSource(Editor editor, @Nullable ResourceLocation fx) {
        if (fx == null) return;
        if (!PhotonPaths.isSafeAssetLocation(fx)) {
            notify(editor, "photon.fx_instance", Component.translatable("photon.fx_instance.open_source.elsewhere", fx.toString()));
            return;
        }
        var file = findFxFile(fx, workspaceAssetRoots());
        if (file == null) {
            notify(editor, "photon.fx_instance", Component.translatable("photon.fx_instance.open_source.elsewhere", fx.toString()));
            return;
        }
        convertAndOpen(editor, file);
    }

    static void convertAndOpen(Editor editor, File file) {
        pickProjectFile(editor, baseName(file, FX.SUFFIX), projectFile -> openConverted(editor, projectFile,
                () -> FXProjectConverter.convertFile(file, projectFile)));
    }

    /** An {@code .fx} outside an assets folder's {@code <namespace>/fx/} has no id an effect can load it by. */
    public static void notifyOutsideAssets(Editor editor, File file) {
        notify(editor, "photon.fx_instance", Component.translatable(FXInstanceEditing.isUnderFxFolder(file)
                ? "photon.fx_instance.add_file.invalid_named" : "photon.fx_instance.add_file.outside_named", file.getName()));
    }

    static void notify(Editor editor, String title, Component message) {
        var dialog = new Dialog();
        dialog.setTitle(title);
        dialog.addContent(wrappedLabel(message));
        dialog.addButton(new Button().setOnClick(e -> dialog.close())
                .setText("ldlib.gui.tips.confirm").addClass("__confirm-button__"));
        dialog.show(editor);
    }

    /** Two sentences as one message, spaced the way the language spaces sentences. */
    private static Component join(Component first, Component second) {
        return Component.translatable("photon.fxpack.join", first, second);
    }

    private static UIElement wrappedLabel(Component text) {
        return new Label().textStyle(style -> style.textWrap(TextWrap.WRAP).adaptiveHeight(true))
                .setText(text).layout(layout -> layout.widthPercent(100));
    }

    private static File withSuffix(File file, String suffix) {
        return file.getName().endsWith(suffix) ? file : new File(file.getParentFile(), file.getName() + suffix);
    }

    static String baseName(File file, String suffix) {
        var name = file.getName();
        return name.endsWith(suffix) ? name.substring(0, name.length() - suffix.length()) : name;
    }
}
