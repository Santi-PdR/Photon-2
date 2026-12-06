package com.lowdragmc.photon.gui.editor;

import com.lowdragmc.lowdraglib2.editor.resource.FilePath;
import com.lowdragmc.lowdraglib2.editor.resource.IResourcePath;
import com.lowdragmc.photon.Photon;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceLocation;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Comparator;

/** Regression for packed library resources whose relative paths share a leaf filename. */
public final class FXProjectConverterRegression {
    private FXProjectConverterRegression() {
    }

    public static void verify() throws Exception {
        var directory = Files.createTempDirectory("photon-packed-resource-paths-");
        try {
            var material = new ResourceLocation("photon_fx", "material/shared.nbt");
            var graph = new ResourceLocation("photon_fx", "graph/shared.nbt");
            var root = new CompoundTag();
            root.putString("material", new FilePath(material).getPathWithType());
            root.putString("graph", new FilePath(graph).getPathWithType());

            var unpacker = new FXProjectConverter.Unpacker(FXProjectConverterRegression::payload, directory.toFile());
            unpacker.rewrite(root);

            var materialFile = localFile(root.getString("material"));
            var graphFile = localFile(root.getString("graph"));
            if (materialFile.equals(graphFile)) {
                throw new IllegalStateException("two packed library resources with the same leaf name were aliased");
            }
            if (!"material/shared.nbt".equals(NbtIo.read(materialFile).getString("sourcePath"))
                    || !"graph/shared.nbt".equals(NbtIo.read(graphFile).getString("sourcePath"))) {
                throw new IllegalStateException("packed resource copies overwrote one another");
            }

            // A cyclic pair of graph resources must be rewritten to two local copies, not left pointing at the pack.
            var first = new ResourceLocation("photon_fx", "graph/cycle_a.nbt");
            var second = new ResourceLocation("photon_fx", "graph/cycle_b.nbt");
            var cycleRoot = new CompoundTag();
            cycleRoot.putString("entry", new FilePath(first).getPathWithType());
            var cyclicUnpacker = new FXProjectConverter.Unpacker(location -> {
                var tag = new CompoundTag();
                tag.putString("sourcePath", location.getPath());
                tag.putString("ref", new FilePath(location.equals(first) ? second : first).getPathWithType());
                return encoded(tag);
            }, directory.toFile());
            cyclicUnpacker.rewrite(cycleRoot);
            var firstFile = localFile(cycleRoot.getString("entry"));
            var secondFile = localFile(NbtIo.read(firstFile).getString("ref"));
            var backReference = localFile(NbtIo.read(secondFile).getString("ref"));
            if (firstFile.equals(secondFile) || !firstFile.equals(backReference)) {
                throw new IllegalStateException("cyclic packed resources were not both made self-contained");
            }

            // Even a crafted location must not let a resource copy escape the sibling directory.
            var traversal = new CompoundTag();
            traversal.putString("unsafe", new FilePath(new ResourceLocation("photon_fx", "../outside.nbt")).getPathWithType());
            var rejected = false;
            try {
                new FXProjectConverter.Unpacker(FXProjectConverterRegression::payload, directory.toFile()).rewrite(traversal);
            } catch (IOException expected) {
                rejected = true;
            }
            if (!rejected || Files.exists(directory.resolve("outside.nbt"))) {
                throw new IllegalStateException("a packed library resource escaped its project resource directory");
            }
        } finally {
            try (var paths = Files.walk(directory)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
            }
        }
        Photon.LOGGER.info("[fxproject-packed-path-smoke] same-named and cyclic packed resources stay distinct, self-contained and inside the project folder");
    }

    private static byte[] payload(ResourceLocation location) throws IOException {
        var tag = new CompoundTag();
        tag.putString("sourcePath", location.getPath());
        return encoded(tag);
    }

    private static byte[] encoded(CompoundTag tag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            NbtIo.write(tag, out);
        }
        return bytes.toByteArray();
    }

    private static java.io.File localFile(String reference) {
        if (!(IResourcePath.parse(reference) instanceof FilePath path)) {
            throw new IllegalStateException("packed resource did not become a file reference: " + reference);
        }
        return path.getFile();
    }
}
