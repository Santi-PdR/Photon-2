package com.lowdragmc.photon.client.fx.compat;

import com.lowdragmc.photon.Photon;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.contents.TranslatableContents;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** Regression for nested FX paths: ordinary nested IDs are valid; only the known old fx_old output is reported. */
public final class FXCompatRegression {
    private FXCompatRegression() {
    }

    public static void verify() throws Exception {
        var destination = Files.createTempDirectory("photon-fx-compat-report-");
        var source = Files.createTempDirectory("photon-fx-compat-source-");
        try {
            var nestedFx = destination.resolve("nested/example.fx");
            var oldFx = destination.resolve("fx_old/deeper/example.fx");
            Files.createDirectories(nestedFx.getParent());
            Files.createDirectories(oldFx.getParent());
            Files.write(nestedFx, new byte[]{1});
            Files.write(oldFx, new byte[]{1});

            var report = FXCompat.reportNestedLeftovers(destination);
            if (report.skipped().size() != 1
                    || !(report.skipped().get(0).getContents() instanceof TranslatableContents contents)
                    || !contents.getArgs()[0].toString().replace('\\', '/').equals("fx_old/deeper/example.fx")) {
                throw new IllegalStateException("ordinary nested FX was misreported or legacy output path was lost: "
                        + report.skipped());
            }

            // Legacy trees can contain different effects with a shared leaf filename. Flattening them into
            // destination/<filename> silently skipped one; preserve the path below each fx_old root.
            var first = source.resolve("combat/idle.fx");
            var second = source.resolve("ambient/idle.fx");
            Files.createDirectories(first.getParent());
            Files.createDirectories(second.getParent());
            var legacy = new CompoundTag();
            legacy.put("emitters", new ListTag());
            NbtIo.writeCompressed(legacy, first.toFile());
            NbtIo.writeCompressed(legacy, second.toFile());
            var conversion = FXCompat.convertFX(source, destination);
            if (conversion.converted() != 2 || !Files.isRegularFile(destination.resolve("combat/idle.fx"))
                    || !Files.isRegularFile(destination.resolve("ambient/idle.fx"))) {
                throw new IllegalStateException("nested Photon 1 FX with the same leaf name were not both converted: "
                        + conversion);
            }
        } finally {
            for (var root : java.util.List.of(destination, source)) {
                try (var paths = Files.walk(root)) {
                    for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                }
            }
        }
        Photon.LOGGER.info("[nested-fx-compat-smoke] nested FX IDs stay valid, same-named legacy effects both convert, only fx_old leftovers are listed");
    }
}
