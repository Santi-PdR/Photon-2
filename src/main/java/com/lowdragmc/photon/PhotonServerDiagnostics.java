package com.lowdragmc.photon;

import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.event.lifecycle.FMLLoadCompleteEvent;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Minimal, crash-resilient startup trace for dedicated servers. It is deliberately independent of
 * Minecraft's logger so the first Photon milestones survive even when the normal log is unavailable.
 */
@Mod.EventBusSubscriber(modid = Photon.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class PhotonServerDiagnostics {
    private static final Object LOCK = new Object();
    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static volatile Path report;

    private PhotonServerDiagnostics() {}

    /** Starts before Photon registers its other systems. Safe to call on a client; it becomes a no-op there. */
    public static void begin() {
        if (FMLEnvironment.dist != Dist.DEDICATED_SERVER || !STARTED.compareAndSet(false, true)) return;
        try {
            Path directory = FMLPaths.GAMEDIR.get().resolve("photon").resolve("diagnostics");
            Files.createDirectories(directory);
            report = directory.resolve("server-startup.txt");
            rotateIfLarge(report);
            line("=== Photon dedicated-server diagnostic ===");
            line("time=" + Instant.now());
            line("phase=Photon mod constructor entered");
            line("hint=last phase is the last milestone reached; the shutdown-hook line appears only if the JVM ran shutdown hooks");
            line("java.version=" + System.getProperty("java.version", "unknown"));
            line("java.vendor=" + System.getProperty("java.vendor", "unknown"));
            line("java.vm=" + System.getProperty("java.vm.name", "unknown"));
            line("os=" + System.getProperty("os.name", "unknown") + " "
                    + System.getProperty("os.version", "unknown") + " "
                    + System.getProperty("os.arch", "unknown"));
            line("working.directory=" + FMLPaths.GAMEDIR.get().toAbsolutePath());
            line("photon.code.source=" + codeSource());
            line("photon.version=" + modVersion());
            line("java.pid=" + ProcessHandle.current().pid());
            listModFiles();
            installUncaughtExceptionRecorder();
            Runtime.getRuntime().addShutdownHook(new Thread(
                    () -> line("JVM shutdown hook ran; shutdown was orderly from the JVM's perspective"),
                    "Photon-diagnostic-shutdown"));
        } catch (Throwable failure) {
            // Diagnostics must never prevent the server from starting.
            failure.printStackTrace(System.err);
        }
    }

    /** Called at useful milestones in the mod constructor and Forge lifecycle. */
    public static void mark(String phase) {
        if (report != null) line("phase=" + phase);
    }

    /** Mod-bus listener registered by Photon before its other setup listeners. */
    public static void onCommonSetup(FMLCommonSetupEvent event) {
        mark("Forge common setup reached");
    }

    /** Mod-bus listener registered by Photon before its other setup listeners. */
    public static void onLoadComplete(FMLLoadCompleteEvent event) {
        mark("Forge load-complete reached");
    }

    @SubscribeEvent
    public static void onServerStarting(ServerStartingEvent event) {
        mark("Forge ServerStartingEvent reached");
    }

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        mark("Forge ServerStartedEvent reached; server finished startup");
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        mark("Forge ServerStoppingEvent reached");
    }

    private static String codeSource() {
        try {
            var source = Photon.class.getProtectionDomain().getCodeSource();
            return source == null ? "unknown" : source.getLocation().toExternalForm();
        } catch (Throwable ignored) {
            return "unavailable";
        }
    }

    private static String modVersion() {
        try {
            return ModList.get().getModContainerById(Photon.MOD_ID)
                    .map(container -> container.getModInfo().getVersion().toString())
                    .orElse("not-yet-registered");
        } catch (Throwable ignored) {
            return "not-yet-available";
        }
    }

    private static void listModFiles() {
        try (Stream<Path> entries = Files.list(FMLPaths.MODSDIR.get())) {
            var names = entries.map(path -> path.getFileName().toString())
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .toList();
            line("mods.directory=" + FMLPaths.MODSDIR.get().toAbsolutePath());
            line("mods.files=" + (names.isEmpty() ? "<empty>" : String.join(", ", names)));
            String photonJars = names.stream()
                    .filter(name -> name.toLowerCase(java.util.Locale.ROOT).startsWith("photon")
                            && name.toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))
                    .collect(Collectors.joining(", "));
            line("photon.jar.candidates=" + (photonJars.isEmpty() ? "<none found by filename>" : photonJars));
        } catch (Throwable failure) {
            line("mods.files=<could not inspect: " + failure + ">");
        }
    }

    private static void installUncaughtExceptionRecorder() {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            exception("uncaught exception on thread " + thread.getName(), error);
            if (previous != null) {
                previous.uncaughtException(thread, error);
            } else {
                // Preserve the JVM's usual visible stack trace if no handler was installed before us.
                error.printStackTrace(System.err);
            }
        });
    }

    private static void exception(String context, Throwable failure) {
        StringWriter text = new StringWriter();
        failure.printStackTrace(new PrintWriter(text));
        line(context + System.lineSeparator() + text);
    }

    private static void rotateIfLarge(Path path) throws Exception {
        if (Files.exists(path) && Files.size(path) > 1_000_000L) {
            Path previous = path.resolveSibling("server-startup-previous.txt");
            Files.move(path, previous, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void line(String text) {
        Path path = report;
        if (path == null) return;
        String[] lines = String.valueOf(text).split("\\R", -1);
        synchronized (LOCK) {
            try {
                StringBuilder output = new StringBuilder();
                for (String part : lines) output.append(Instant.now()).append(" ").append(part).append('\n');
                Files.writeString(path, output, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            } catch (Throwable failure) {
                // Fall back to the hosting panel's captured stdout/stderr if file access is unavailable.
                System.err.println("[Photon diagnostic] could not write " + path + ": " + failure);
            }
        }
    }
}
