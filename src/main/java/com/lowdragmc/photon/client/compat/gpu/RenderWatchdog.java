package com.lowdragmc.photon.client.compat.gpu;

import com.lowdragmc.lowdraglib2.Platform;
import com.lowdragmc.photon.Photon;
import com.lowdragmc.photon.PhotonConfig;
import com.lowdragmc.photon.client.compat.iris.IrisCompat;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Writes a report and heartbeat trace when the render thread stops producing frames.
 *
 * <p>A GPU hang leaves no trace a user can send: no exception, no crash report, the log just stops. The render thread
 * sits in {@code glfwSwapBuffers} until the process is killed. The JVM's other threads keep running, so a daemon
 * thread can notice the silence and write down what the render thread is doing, which Photon pass ran last
 * ({@link GpuCompat}), what the driver is and which effects had just started — the whole picture, from the frozen
 * machine itself, with no steps for the user beyond sending the file.
 *
 * <p>Armed by the first {@link #heartbeat()}; a report needs {@value #STALL_SECONDS} s without a heartbeat. It watches
 * all screens, including the transition into a world, and records the last sampled screen/overlay so a startup freeze
 * is not silently excluded. One report per stall; the heartbeat re-arms it. A stall the render thread comes back from
 * — a shader compile burst on a software renderer, a long world save — was a slow frame, not a freeze: the report gets
 * a closing line saying so and the log an INFO.
 */
@OnlyIn(Dist.CLIENT)
public final class RenderWatchdog {
    public static final int STALL_SECONDS = 30;
    private static final long POLL_MILLIS = 1000;
    private static final long TRACE_INTERVAL_NANOS = 10_000_000_000L;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);
    private static final Object TRACE_LOCK = new Object();

    private static volatile long lastHeartbeat = System.nanoTime();
    private static volatile long frames;
    private static volatile String clientStateAtHeartbeat = "not sampled yet";
    private static volatile boolean reported;
    private static volatile Thread renderThread;
    private static volatile boolean started;
    private static volatile boolean armed;
    private static volatile int reports;
    private static volatile Path lastReport;
    private static volatile Path traceFile;
    /** Set by the heartbeat that ends a reported stall: how long it lasted; the watchdog thread closes the report. */
    private static volatile long resumedAfterNanos;

    private RenderWatchdog() {
    }

    /** Once per frame, on the render thread. */
    public static void heartbeat() {
        long now = System.nanoTime();
        if (reported) {
            resumedAfterNanos = now - lastHeartbeat;
            reported = false;
        }
        lastHeartbeat = now;
        frames++;
        if (!started) start();
        var mc = Minecraft.getInstance();
        var overlay = mc.getOverlay();
        var screen = mc.screen;
        clientStateAtHeartbeat = "level=" + (mc.level != null)
                + ", overlay=" + (overlay == null ? "none" : overlay.getClass().getName())
                + ", screen=" + (screen == null ? "none" : screen.getClass().getName());
    }

    public static boolean isArmed() {
        return armed;
    }

    private static synchronized void start() {
        if (started) return;
        boolean enabled;
        try {
            enabled = PhotonConfig.INSTANCE.freezeWatchdog.get();
        } catch (RuntimeException notLoaded) {
            return; // the config is not readable yet (first frames of the loading overlay); the next heartbeat retries
        }
        started = true;
        renderThread = Thread.currentThread();
        if (!enabled) {
            Photon.LOGGER.info("[freeze-watchdog-smoke] disabled by config (freeze_watchdog = false)");
            return;
        }
        var thread = new Thread(RenderWatchdog::run, "Photon-FreezeWatchdog");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
        armed = true;
        trace("ARMED; reports after " + STALL_SECONDS + " s without a render heartbeat; state=" + clientStateAtHeartbeat);
        Photon.LOGGER.info("[freeze-watchdog-smoke] armed: a render thread silent for {} s is reported to photon/diagnostics/freeze-*.txt; heartbeat trace={}",
                STALL_SECONDS, traceFile);
    }

    private static void run() {
        long lastTraceNanos = 0;
        while (true) {
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException interrupted) {
                return;
            }
            long now = System.nanoTime();
            long resumed = resumedAfterNanos;
            if (resumed > 0) {
                resumedAfterNanos = 0;
                closeReport(resumed);
            }
            long stalledNanos = now - lastHeartbeat;
            if (lastTraceNanos == 0 || now - lastTraceNanos >= TRACE_INTERVAL_NANOS) {
                trace("WATCHDOG alive; seconds-since-frame=" + String.format(Locale.ROOT, "%.1f", stalledNanos / 1e9)
                        + ", frames=" + frames + ", last-client-state=" + clientStateAtHeartbeat);
                lastTraceNanos = now;
            }
            if (stalledNanos < STALL_SECONDS * 1_000_000_000L || reported) continue;
            reported = true;
            try {
                var path = lastReport = report(String.format(Locale.ROOT,
                        "no frame for %.1f s; last client state: %s", stalledNanos / 1e9, clientStateAtHeartbeat));
                trace("FREEZE REPORT written=" + path + "; seconds-since-frame=" + String.format(Locale.ROOT, "%.1f", stalledNanos / 1e9));
                Photon.LOGGER.error("[freeze-watchdog] the render thread has produced no frame for {} s; report written to {}. Last Photon GPU stage: {}",
                        String.format(Locale.ROOT, "%.1f", stalledNanos / 1e9), path, GpuCompat.lastStageDescription());
            } catch (Throwable t) {
                trace("REPORT COLLECTION FAILED; partial-report=" + lastReport + "; error=" + t);
                Photon.LOGGER.error("[freeze-watchdog] the render thread has produced no frame for {} s; report collection failed, partial report path={}",
                        String.format(Locale.ROOT, "%.1f", stalledNanos / 1e9), lastReport, t);
            }
        }
    }

    /** Small persistent breadcrumbs let us distinguish "never armed" from "armed but no freeze threshold reached". */
    private static void trace(String message) {
        synchronized (TRACE_LOCK) {
            try {
                Path path = traceFile;
                if (path == null) {
                    Path directory = Platform.getGamePath().resolve("photon").resolve("diagnostics");
                    Files.createDirectories(directory);
                    path = directory.resolve("watchdog.log");
                    traceFile = path;
                }
                if (Files.exists(path) && Files.size(path) > 1_000_000L) {
                    Files.move(path, path.resolveSibling("watchdog-previous.log"),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                Files.writeString(path, LocalDateTime.now() + " " + message + System.lineSeparator(),
                        StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Throwable failure) {
                Photon.LOGGER.warn("[freeze-watchdog] could not write its heartbeat trace", failure);
            }
        }
    }

    /** The render thread came back: the last report described a slow frame, and says so from now on. */
    private static void closeReport(long stalledNanos) {
        var seconds = String.format(Locale.ROOT, "%.1f", stalledNanos / 1e9);
        var path = lastReport;
        Photon.LOGGER.info("[freeze-watchdog] the render thread resumed after {} s: {} describes a slow frame, not a freeze", seconds, path);
        if (path == null) return;
        try {
            Files.writeString(path, "\nRESOLVED: the render thread resumed after " + seconds + " s. This was a slow frame, not a GPU freeze.\n",
                    StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // the file may have been collected already; the log line carries the same fact
        }
    }

    /** Writes a report now, whatever the render thread is doing; for the smoke test. Returns the file. */
    public static Path selfTest() throws IOException {
        return report("self-test (not a freeze)");
    }

    private static Path report(String why) throws IOException {
        reports++;
        Path directory = Platform.getGamePath().resolve("photon").resolve("diagnostics");
        Files.createDirectories(directory);
        Path file = directory.resolve("freeze-" + STAMP.format(LocalDateTime.now()) + "-" + reports + ".txt");
        lastReport = file;
        // Persist a useful breadcrumb before collecting GL, mixin and thread details. If that collection
        // itself stalls or the process is killed, the diagnostic is still not an empty file.
        Files.writeString(file, "Photon freeze report\n====================\nReason: " + why
                        + "\nStatus: collecting diagnostic details; this file may be partial\n",
                StandardCharsets.UTF_8);

        var text = new StringBuilder(4096);
        text.append("Photon freeze report\n====================\n");
        text.append("Reason: ").append(why).append('\n');
        text.append("Written: ").append(LocalDateTime.now()).append('\n');
        text.append("Frames seen by the watchdog: ").append(frames).append(", reports so far: ").append(reports).append('\n');
        text.append("Client state at last frame: ").append(clientStateAtHeartbeat).append('\n');
        text.append("Photon version: ").append(photonVersion()).append('\n');
        text.append("Java: ").append(System.getProperty("java.version")).append(" on ").append(System.getProperty("os.name"))
                .append(' ').append(System.getProperty("os.arch")).append('\n');
        text.append('\n');
        for (var line : GpuCompat.describe()) text.append(line).append('\n');
        text.append('\n');
        appendConfig(text);
        text.append('\n');
        // who else is on the frame: a "mixin of mod X" claim is checked against this, not against memory
        for (var line : com.lowdragmc.photon.client.compat.MixinAudit.lines()) text.append(line).append('\n');
        text.append(com.lowdragmc.photon.client.compat.MixinAudit.modListLine()).append('\n');
        text.append('\n');
        var render = renderThread;
        text.append("Render thread: ").append(render == null ? "unknown" : render.getName() + " state=" + render.getState()).append('\n');
        if (render != null) {
            for (var frame : render.getStackTrace()) text.append("    at ").append(frame).append('\n');
        }
        text.append('\n');
        text.append("Other threads:\n");
        for (var entry : Thread.getAllStackTraces().entrySet()) {
            var thread = entry.getKey();
            if (thread == render) continue;
            text.append("  ").append(thread.getName()).append(" state=").append(thread.getState());
            var stack = entry.getValue();
            if (stack.length > 0) text.append(" top=").append(stack[0]);
            text.append('\n');
        }
        Files.writeString(file, text, StandardCharsets.UTF_8);
        return file;
    }

    private static void appendConfig(StringBuilder text) {
        try {
            var config = PhotonConfig.INSTANCE;
            // the last decision: the watchdog thread must not touch GL or re-decide the profile
            boolean safe = GpuCompat.lastDecisionSafe();
            text.append("Config: fx_composite_mode=").append(config.fxCompositeMode.get())
                    .append(" (effective ").append(GpuCompat.compositeModeFor(config.fxCompositeMode.get(), safe)).append(")\n");
            text.append("Config: dynamic_lights.enabled=").append(config.dynamicLights.get())
                    .append(" shadow_mode=").append(config.lightShadowMode.get())
                    .append(" (effective ").append(GpuCompat.shadowModeFor(config.lightShadowMode.get(), safe)).append(")")
                    .append(" soft_shadows=").append(config.lightSoftShadows.get())
                    .append(" shadowed_lights=").append(config.lightShadowedLights.get())
                    .append(" resolution=").append(config.lightResolution.get())
                    .append(" volumetric=").append(config.volumetricLights.get()).append(" (effective ").append(config.volumetricLights.get() && !safe).append(")\n");
            text.append("Config: enable_bloom=").append(config.enableBloom.get()).append(" bloom_mip_level=").append(config.bloomMipLevel.get())
                    .append(" enable_custom_effects=").append(config.enableCustomEffects.get())
                    .append(" postfx_pool_budget_mb=").append(config.postFxPoolBudgetMB.get()).append('\n');
            text.append("Config: gpu_profile=").append(config.gpuProfile.get()).append(" gpu_sync=").append(config.gpuSync.get())
                    .append(" freeze_watchdog=").append(config.freezeWatchdog.get()).append('\n');
            text.append("Shader pack active: ").append(IrisCompat.isUsingShaderPack()).append('\n');
        } catch (Throwable t) {
            text.append("Config unavailable: ").append(t).append('\n');
        }
    }

    private static String photonVersion() {
        try {
            var container = net.minecraftforge.fml.ModList.get().getModContainerById(Photon.MOD_ID);
            return container.map(c -> c.getModInfo().getVersion().toString()).orElse("unknown");
        } catch (Throwable t) {
            return "unknown";
        }
    }
}
