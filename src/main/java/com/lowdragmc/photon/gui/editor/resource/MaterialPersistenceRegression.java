package com.lowdragmc.photon.gui.editor.resource;

import com.lowdragmc.lowdraglib2.editor.resource.FilePath;
import com.lowdragmc.photon.Photon;
import com.lowdragmc.photon.client.gameobject.emitter.data.material.IMaterial;
import com.lowdragmc.photon.client.gameobject.emitter.data.material.TextureMaterial;
import com.lowdragmc.photon.client.gameobject.emitter.data.material.UIResourceMaterial;
import com.lowdragmc.photon.client.gameobject.emitter.particle.ParticleEmitter;
import com.lowdragmc.photon.gui.editor.FXProject;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.nio.file.Files;

/**
 * Materials one creates in the editor live in the resource library (the global file provider), while
 * every material slot in an fx only references one by path. Two things must hold for a created
 * material to "stay saved":
 * <ol>
 *   <li>creating it writes it to disk and it round-trips through the library, and</li>
 *   <li>a project referencing it carries a snapshot, so the reference still resolves after the
 *       library copy is gone (another machine, a reinstall, a deleted file).</li>
 * </ol>
 * The second half covers {@link FXProject#serializeProject}'s {@code libraryMaterials} embed and
 * {@code restoreLibraryMaterials}' heal-on-load, added after an audit showed projects silently fell
 * back to the missing material outside the author's machine.
 */
public final class MaterialPersistenceRegression {
    private MaterialPersistenceRegression() {
    }

    public static void verify() throws Exception {
        com.lowdragmc.photon.gui.editor.FXProjectMaterialRestoreRegression.verify();
        var instance = MaterialResource.INSTANCE.getResourceInstance();
        var global = instance.getGlobalProvider();
        var paths = new java.util.ArrayList<com.lowdragmc.lowdraglib2.editor.resource.IResourcePath>();
        var prefix = "persistence_smoke_" + java.util.UUID.randomUUID().toString().replace("-", "");
        var depth = 20; // longer than the former 16-hop snapshot limit
        for (int i = 0; i < depth; i++) paths.add(global.createSubPath(prefix + "_" + i));
        var file = Files.createTempFile("photon-material-persistence-", ".fxproj");
        try {
            // 1. a long reference chain reaches the library, ending in a real material on disk
            var material = new TextureMaterial(Photon.id("textures/particle/ring.png"));
            material.setDiscardThreshold(0.37f);
            for (int i = depth - 1; i >= 0; i--) {
                IMaterial value = i == depth - 1 ? material : new UIResourceMaterial(paths.get(i + 1));
                if (!global.addResource(paths.get(i), value)) {
                    throw new IllegalStateException("could not create material in the persistence smoke chain: " + i);
                }
            }
            var finalPath = paths.get(depth - 1);
            if (!(finalPath instanceof FilePath filePath) || !filePath.getFile().isFile()) {
                throw new IllegalStateException("the final smoke material did not reach the disk: " + finalPath.getPathWithType());
            }
            if (!(instance.getResource(finalPath) instanceof TextureMaterial roundTrip)
                    || Float.compare(roundTrip.getDiscardThreshold(), 0.37f) != 0) {
                throw new IllegalStateException("the final smoke material did not round-trip through the library");
            }

            // 2. a project referencing it embeds every link, including the tail beyond the old limit
            var project = new FXProject();
            var emitter = new ParticleEmitter();
            emitter.config.renderer.getMaterials().get(0).setMaterial(new UIResourceMaterial(paths.get(0)));
            project.getFx().getFxData().objects().add(emitter);
            FXProject.TYPE.saveProjectToFile(project, file.toFile());
            var saved = NbtIo.read(file.toFile());
            var embedded = saved.getCompound("data").getList("libraryMaterials", Tag.TAG_COMPOUND);
            if (embedded.size() != depth) {
                throw new IllegalStateException("the project did not embed the entire material chain: " + embedded.size());
            }

            // 3. with every library copy gone, loading the project heals the complete chain
            paths.forEach(global::removeResource);
            for (var path : paths) {
                if (instance.getResource(path) != null) {
                    throw new IllegalStateException("a smoke material link is still resolvable after removal: " + path.getPathWithType());
                }
            }
            var loaded = FXProject.TYPE.loadProjectFromFile(file.toFile());
            if (!(instance.getResource(finalPath) instanceof TextureMaterial healed)
                    || Float.compare(healed.getDiscardThreshold(), 0.37f) != 0) {
                throw new IllegalStateException("the project did not restore the tail of its missing material chain");
            }
            if (!(loaded instanceof FXProject loadedProject)
                    || !(loadedProject.getFx().getFxData().objects().get(0) instanceof ParticleEmitter loadedEmitter)) {
                throw new IllegalStateException("the smoke project did not load its emitter");
            }
            var slot = loadedEmitter.config.renderer.getMaterials().get(0).getMaterial();
            if (!(slot instanceof UIResourceMaterial reference) || reference.getRawMaterial() == IMaterial.MISSING) {
                throw new IllegalStateException("the loaded project's material chain does not resolve");
            }
        } finally {
            // leave no library entries or temp file behind
            paths.forEach(global::removeResource);
            Files.deleteIfExists(file);
        }
        Photon.LOGGER.info("[material-persistence-smoke] long user-material chains persist on disk and travel inside the project file");
    }
}
