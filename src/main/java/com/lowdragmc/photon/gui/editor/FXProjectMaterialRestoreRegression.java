package com.lowdragmc.photon.gui.editor;

import com.lowdragmc.lowdraglib2.editor.resource.FilePath;
import com.lowdragmc.lowdraglib2.editor.resource.IResourcePath;
import com.lowdragmc.photon.Photon;
import com.lowdragmc.photon.client.gameobject.emitter.data.material.IMaterial;
import com.lowdragmc.photon.client.gameobject.emitter.data.material.TextureMaterial;
import com.lowdragmc.photon.client.gameobject.emitter.data.material.UIResourceMaterial;
import com.lowdragmc.photon.gui.editor.resource.MaterialResource;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;

import java.io.File;

/** Regression for restoring a snapshot when a local material already owns its fallback name. */
public final class FXProjectMaterialRestoreRegression {
    private FXProjectMaterialRestoreRegression() {
    }

    public static void verify() {
        var global = MaterialResource.INSTANCE.getResourceInstance().getGlobalProvider();
        var prefix = "restore_collision_" + java.util.UUID.randomUUID().toString().replace("-", "");
        var occupied = global.createSubPath(prefix);
        IResourcePath restored = null;
        try {
            if (!global.addResource(occupied, new TextureMaterial(Photon.id("textures/particle/ring.png")))) {
                throw new IllegalStateException("could not create occupied material restore test path");
            }
            var snapshot = new TextureMaterial(Photon.id("textures/particle/smoke.png"));
            restored = FXProject.addRestoredMaterial(global, prefix, snapshot);
            var expected = global.createSubPath(prefix + "_1");
            if (restored == null || !expected.getPathWithType().equals(restored.getPathWithType())) {
                throw new IllegalStateException("restored material did not skip its occupied fallback name");
            }
            var written = global.getResource(restored);
            if (!(written instanceof TextureMaterial texture)
                    || !Photon.id("textures/particle/smoke.png").equals(texture.getTexture())) {
                throw new IllegalStateException("collision fallback did not preserve the embedded material");
            }
        } finally {
            global.removeResource(occupied);
            if (restored != null) global.removeResource(restored);
        }

        // Simulate a project moved from an installation whose absolute library paths do not exist
        // here. Both fallback names are occupied, and the embedded chain must still resolve end to end.
        var suffix = java.util.UUID.randomUUID().toString().replace("-", "");
        var foreignRoot = new FilePath(new File("/photon-foreign/materials/restore_root_" + suffix + ".material.nbt"));
        var foreignChild = new FilePath(new File("/photon-foreign/materials/restore_child_" + suffix + ".material.nbt"));
        var foreignSibling = new FilePath(new File("/photon-foreign/materials/restore_sibling_" + suffix + ".material.nbt"));
        var occupiedRoot = global.createSubPath(foreignRoot.getResourceName());
        var occupiedChild = global.createSubPath(foreignChild.getResourceName());
        var occupiedSibling = global.createSubPath(foreignSibling.getResourceName());
        var restoredRoot = global.createSubPath(foreignRoot.getResourceName() + "_1");
        var restoredChild = global.createSubPath(foreignChild.getResourceName() + "_1");
        var restoredSibling = global.createSubPath(foreignSibling.getResourceName() + "_1");
        try {
            if (!global.addResource(occupiedRoot, new TextureMaterial(Photon.id("textures/particle/ring.png")))
                    || !global.addResource(occupiedChild, new TextureMaterial(Photon.id("textures/particle/ring.png")))
                    || !global.addResource(occupiedSibling, new TextureMaterial(Photon.id("textures/particle/ring.png")))) {
                throw new IllegalStateException("could not create occupied paths for relocated material chain");
            }
            var embedded = new ListTag();
            // This ordering mirrors a project with two slots sharing one library material:
            // root -> shared child, then sibling -> that already-seen child.
            embedded.add(snapshot(foreignRoot, new UIResourceMaterial(foreignChild)));
            embedded.add(snapshot(foreignChild, new TextureMaterial(Photon.id("textures/particle/smoke.png"))));
            embedded.add(snapshot(foreignSibling, new UIResourceMaterial(foreignChild)));
            var fx = new CompoundTag();
            fx.putString("materialPath", foreignRoot.getPathWithType());
            fx.putString("siblingPath", foreignSibling.getPathWithType());
            var restoredFx = FXProject.restoreLibraryMaterialsForFx(fx, embedded);
            if (!restoredRoot.getPathWithType().equals(restoredFx.getString("materialPath"))
                    || !restoredSibling.getPathWithType().equals(restoredFx.getString("siblingPath"))) {
                throw new IllegalStateException("project material references were not relocated from their foreign paths");
            }
            for (var target : new IResourcePath[]{restoredRoot, restoredSibling}) {
                var rootMaterial = global.getResource(target);
                if (!(rootMaterial instanceof UIResourceMaterial reference)
                        || !(reference.getRawMaterial() instanceof TextureMaterial texture)
                        || !Photon.id("textures/particle/smoke.png").equals(texture.getTexture())) {
                    throw new IllegalStateException("relocated shared-material branch still points to the foreign child path");
                }
            }
        } finally {
            global.removeResource(occupiedRoot);
            global.removeResource(occupiedChild);
            global.removeResource(occupiedSibling);
            global.removeResource(restoredRoot);
            global.removeResource(restoredChild);
            global.removeResource(restoredSibling);
        }
    }

    private static CompoundTag snapshot(IResourcePath path, IMaterial material) {
        var entry = new CompoundTag();
        entry.putString("path", path.getPathWithType());
        entry.put("material", material.serializeWrapper());
        return entry;
    }
}
