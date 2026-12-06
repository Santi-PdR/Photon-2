package com.lowdragmc.photon.client.fx;

import com.lowdragmc.lowdraglib2.Platform;
import com.lowdragmc.photon.Photon;
import com.lowdragmc.photon.client.gameobject.emitter.data.fixer.PhotonFXProjectDataFixer;
import com.lowdragmc.photon.gui.editor.FXProject;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;

import javax.annotation.Nullable;
import javax.annotation.ParametersAreNonnullByDefault;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.io.IOException;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.zip.GZIPInputStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Loads and caches {@link FX} definitions from {@code assets/<ns>/fx/<path>.fx} resources (resource
 * packs, mod jars, or the injected {@code <gameDir>/ldlib2} pack the editor exports into).
 * <p>
 * The id passed to {@link #getFX} omits the {@code fx/} prefix and {@code .fx} suffix:
 * {@code photon:example} → {@code assets/photon/fx/example.fx}.
 */
@OnlyIn(Dist.CLIENT)
@ParametersAreNonnullByDefault
public class FXHelper {
    // concurrent: sub-emitter spawns may query the cache while other threads do (never mutate mid-load;
    // loadFX does not re-enter getFX, so computeIfAbsent cannot recurse)
    private final static Map<ResourceLocation, FX> CACHE = new ConcurrentHashMap<>();
    // volatile: listAllFX is called from search worker threads as well as the game thread
    @Nullable
    private static volatile List<ResourceLocation> idCache = null;
    private static final AtomicInteger generation = new AtomicInteger();
    // ids whose last load failed, with the System.nanoTime after which a load may be tried again. A sub-emitter
    // pointing at an effect that is not on the instance asked for it on every particle it emitted, and each ask
    // walked every pack and logged a stack trace (63 traces in six minutes in one report): the miss is kept for
    // MISSING_RETRY_NANOS, logged once, and forgotten with the cache (reload, invalidate) so a file added
    // meanwhile is picked up.
    private static final Map<ResourceLocation, Long> MISSING = new ConcurrentHashMap<>();
    static final long MISSING_RETRY_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    /** How long a miss is remembered; the regression shortens it to see the retry. */
    static volatile long missingRetryNanos = MISSING_RETRY_NANOS;
    /** Per id, how often its file was opened since the client started, found or not; {@link #readAttempts}. */
    private static final Map<ResourceLocation, Integer> READS = new ConcurrentHashMap<>();
    public static final String FX_PATH = "fx/";
    /** Maximum uncompressed NBT payload for a single effect, including legacy raw-NBT files. */
    private static final long MAX_FX_NBT_BYTES = 64L * 1024 * 1024;

    public static int clearCache() {
        var count = CACHE.size();
        CACHE.clear();
        MISSING.clear();
        FXInstances.clear();
        idCache = null;
        generation.incrementAndGet();
        return count;
    }

    /**
     * Forget these effects, e.g. after the pack providing them was rewritten, so the next play loads them
     * again. Unlike {@link #clearCache()} every other loaded effect stays cached; preloads under way start
     * over, so none of them publishes what it read before, and kept effects are preloaded again in the
     * background.
     */
    public static void invalidate(Collection<ResourceLocation> fxLocations) {
        // and every effect that places one of them as an FX instance, at any depth
        FXInstances.invalidate(fxLocations).forEach(CACHE::remove);
        fxLocations.forEach(CACHE::remove);
        fxLocations.forEach(MISSING::remove);
        idCache = null;
        generation.incrementAndGet();
        FXPreloader.onInvalidated();
    }

    /** The resource an fx id is read from: {@code photon:example} → {@code photon:fx/example.fx}. */
    public static ResourceLocation fileLocation(ResourceLocation fxLocation) {
        return fxLocation.withPath(path -> FX_PATH + path + FX.SUFFIX);
    }

    /** Bumped whenever loaded effects are forgotten (a reload, {@link #invalidate}, {@link #clearCache}). */
    public static int generation() {
        return generation.get();
    }

    /**
     * Preload an effect in the background, so its first play does not stall on loading. Warms the shader
     * variants it draws with, its textures and the effects its sub-emitters spawn: file reads and image
     * decoding run on worker threads, GL work runs on the render thread a few milliseconds per frame.
     * <p>
     * Callable from any thread. The future completes on the render thread with the cached definition, or null
     * if the effect cannot be loaded. Never {@code join()} it on the render thread; use {@link #preloadNow} there.
     */
    public static CompletableFuture<FX> preload(ResourceLocation fxLocation) {
        return FXPreloader.preload(fxLocation);
    }

    /** {@link #preload(ResourceLocation)} for several effects; completes once all of them are warm. */
    public static CompletableFuture<Void> preload(Collection<ResourceLocation> fxLocations) {
        return FXPreloader.preload(fxLocations);
    }

    /**
     * {@link #preload(ResourceLocation)} done synchronously: everything is warm when it returns. Render thread
     * only, e.g. behind a loading screen of your own.
     *
     * @return the cached definition, or null if the effect cannot be loaded
     */
    @Nullable
    public static FX preloadNow(ResourceLocation fxLocation) {
        return FXPreloader.preloadNow(fxLocation);
    }

    /**
     * Keep effects warm for the whole session. A resource reload drops every loaded effect, so these are
     * preloaded again during each reload, behind the loading screen. Once the game has loaded, newly kept
     * effects are also preloaded right away in the background. Callable from any thread, including mod
     * construction and setup.
     */
    public static void keepPreloaded(ResourceLocation... fxLocations) {
        FXPreloader.keep(List.of(fxLocations));
    }

    /** {@link #keepPreloaded(ResourceLocation...)} for a collection. */
    public static void keepPreloaded(Collection<ResourceLocation> fxLocations) {
        FXPreloader.keep(fxLocations);
    }

    /** The cached definition of an effect, or null if it has not been loaded. Never loads it. */
    @Nullable
    public static FX getCachedFX(ResourceLocation fxLocation) {
        return CACHE.get(fxLocation);
    }

    @Nullable
    public static FX getFX(ResourceLocation fxLocation) {
        return getFX(fxLocation, true);
    }

    /**
     * Every fx id currently loadable through {@link #getFX} — from mod jars, resource packs and
     * mounted {@code .fxpack}s alike (anything providing {@code assets/<ns>/fx/<name>.fx}).
     * <p>
     * Cached, because walking every pack is far too expensive to repeat per keystroke of a search box
     * and the answer only changes when the packs do: {@link #clearCache()} drops it, and Photon's
     * reload listener calls that. The returned list is immutable and shared.
     */
    public static List<ResourceLocation> listAllFX() {
        var cached = idCache;
        if (cached != null) {
            return cached;
        }
        var result = new ArrayList<ResourceLocation>();
        Minecraft.getInstance().getResourceManager()
                .listResources("fx", location -> location.getPath().endsWith(FX.SUFFIX))
                .forEach((location, resource) -> {
                    var path = location.getPath(); // fx/<name>.fx
                    result.add(new ResourceLocation(location.getNamespace(),
                            path.substring(FX_PATH.length(), path.length() - FX.SUFFIX.length())));
                });
        // by namespace first, so the list reads the way it is displayed ("ns:path") and every effect from
        // one pack sits together. ResourceLocation's own order is path-first, which interleaves packs.
        result.sort(Comparator.comparing(ResourceLocation::getNamespace).thenComparing(ResourceLocation::getPath));
        var listing = Collections.unmodifiableList(result);
        idCache = listing;
        return listing;
    }

    /**
     * The search every effect picker runs: the ids that match {@code word}, handed to {@code handler} in listing
     * order. The empty word lists everything, and an empty entry is what clears the selection.
     * <p>
     * The listing is read on every search rather than captured when the picker was built: a picker (or an
     * emitter's configurator) can outlive a resource reload, and a mounted {@code .fxpack} only becomes listable
     * then — a list frozen at build time would keep showing the effects that existed when the panel opened, and
     * nothing at all when it opened before the first scan finished. {@link #listAllFX()} is cached, so this is a
     * list read per keystroke, not a walk over every pack. Any thread: the search runs on a worker.
     */
    public static void searchFX(String word, java.util.function.Consumer<String> handler) {
        searchFX(word, handler, true);
    }

    /** {@link #searchFX(String, java.util.function.Consumer)}, with the leading empty entry optional: a picker
     *  whose result cannot be cleared has no use for a "---" row. */
    public static void searchFX(String word, java.util.function.Consumer<String> handler, boolean clearEntry) {
        if (clearEntry) handler.accept("");
        var search = word == null ? "" : word.toLowerCase(java.util.Locale.ROOT);
        for (var fx : listAllFX()) {
            // the search runs off-thread and is cancelled when the query moves on
            if (Thread.currentThread().isInterrupted()) return;
            var id = fx.toString();
            if (id.toLowerCase(java.util.Locale.ROOT).contains(search)) {
                handler.accept(id);
            }
        }
    }


    @Nullable
    public static FX getFX(ResourceLocation fxLocation, boolean useCache) {
        if (!useCache) return loadFX(fxLocation, true);
        var cached = CACHE.get(fxLocation);
        if (cached != null) return cached;
        var retryAt = MISSING.get(fxLocation);
        if (retryAt != null && System.nanoTime() - retryAt < 0) return null;
        // a retry once the cool-down is over is silent: the first miss was logged and nothing was reloaded since
        var fx = CACHE.computeIfAbsent(fxLocation, location -> loadFX(location, retryAt == null));
        if (fx == null) {
            MISSING.put(fxLocation, System.nanoTime() + missingRetryNanos);
        } else {
            MISSING.remove(fxLocation);
        }
        return fx;
    }

    /** Whether {@link #getFX} is currently answering null for this id without reading it, after a failed load. */
    public static boolean isKnownMissing(ResourceLocation fxLocation) {
        var retryAt = MISSING.get(fxLocation);
        return retryAt != null && System.nanoTime() - retryAt < 0;
    }

    /** How many times this effect's file was opened for reading since the client started, whether or not it existed. */
    public static int readAttempts(ResourceLocation fxLocation) {
        return READS.getOrDefault(fxLocation, 0);
    }

    @Nullable
    private static FX loadFX(ResourceLocation fxLocation, boolean logFailure) {
        var tag = readTag(fxLocation, logFailure);
        return tag == null ? null : deserialize(fxLocation, tag);
    }

    @Nullable
    public static CompoundTag readTag(ResourceLocation fxLocation) {
        return readTag(fxLocation, true);
    }

    /** @param logFailure false for a silent retry of a load that already failed and was logged: neither the game log nor
     *  the diagnostics hear of it again. */
    @Nullable
    private static CompoundTag readTag(ResourceLocation fxLocation, boolean logFailure) {
        var resourceLocation = fileLocation(fxLocation);
        READS.merge(fxLocation, 1, Integer::sum);
        try (var inputStream = Minecraft.getInstance().getResourceManager().open(resourceLocation)) {
            // Photon 1's exported effects are often raw NBT, while Photon 2 .fx files use gzip NBT.
            // Accept both so old effects stored under assets/<namespace>/fx can be migrated in memory.
            var tag = readNbt(inputStream);
            tag = applyVersionFixes(tag);
            if (tag.contains("resources", Tag.TAG_COMPOUND)) {
                // short-lived dev format that embedded assets in the .fx — superseded by .fxpack
                Photon.LOGGER.warn("fx {} carries an embedded 'resources' section, which is no longer "
                        + "supported — re-export it (assets travel in .fxpack files now)", fxLocation);
            }
            return tag;
        } catch (StackOverflowError tooDeep) {
            // 1.20.1's NBT reader has no nesting limit: a crafted .fx from an untrusted pack can recurse
            // past the stack. Fail this load gracefully instead of crashing the client (a deep stack
            // trace is not logged — building it would itself be megabytes).
            if (!logFailure) return null;
            Photon.LOGGER.warn("Failed to load fx {} ({}): NBT nesting is too deep", fxLocation, resourceLocation);
            FXDiagnostics.failure(fxLocation, "read", "NBT nesting is too deep in " + resourceLocation, null, null);
            return null;
        } catch (java.io.FileNotFoundException missing) {
            // the id names no file in any loaded pack, .fxpack or asset folder; a stack trace adds nothing to that
            if (!logFailure) return null;
            Photon.LOGGER.warn("Failed to load fx {} ({}): no such file in any loaded resource pack, .fxpack or asset folder; "
                    + "fix the id or export that effect", fxLocation, resourceLocation);
            FXDiagnostics.failure(fxLocation, "read", "Could not read " + resourceLocation + ": no such file", null, missing);
            return null;
        } catch (Exception e) {
            if (!logFailure) return null;
            Photon.LOGGER.warn("Failed to load fx {} ({})", fxLocation, resourceLocation, e);
            FXDiagnostics.failure(fxLocation, "read", "Could not read " + resourceLocation, null, e);
            return null;
        }
    }

    public static CompoundTag readNbt(InputStream input) throws IOException {
        var buffered = new PushbackInputStream(input, 2);
        int first = buffered.read();
        int second = buffered.read();
        if (second >= 0) buffered.unread(second);
        if (first >= 0) buffered.unread(first);
        InputStream payload = first == 0x1f && second == 0x8b ? new GZIPInputStream(buffered) : buffered;
        var limited = new LimitedInputStream(payload, MAX_FX_NBT_BYTES);
        // The stream cap also limits gzipped payloads after decompression; use the 1.20.1-safe NBT reader.
        return NbtIo.read(new DataInputStream(limited));
    }

    /** Caps the bytes presented to the NBT parser, including bytes expanded from a gzip stream. */
    private static final class LimitedInputStream extends FilterInputStream {
        private long remaining;

        private LimitedInputStream(InputStream input, long limit) {
            super(input);
            remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int value = super.read();
            if (value >= 0) remaining--;
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining <= 0) return -1;
            int read = super.read(bytes, offset, (int) Math.min(length, remaining));
            if (read > 0) remaining -= read;
            return read;
        }
    }

    /** Render thread only: a custom shader material compiles while it deserializes. */
    @Nullable
    static FX publish(ResourceLocation fxLocation, CompoundTag tag) {
        var cached = CACHE.get(fxLocation);
        if (cached != null) return cached;
        var fx = deserialize(fxLocation, tag);
        if (fx == null) return null;
        var existing = CACHE.putIfAbsent(fxLocation, fx);
        MISSING.remove(fxLocation); // e.g. a preload that read a file added after a play asked for it
        return existing != null ? existing : fx;
    }

    @Nullable
    private static FX deserialize(ResourceLocation fxLocation, CompoundTag tag) {
        try {
            if (tag.contains("libraryMaterials", Tag.TAG_LIST)) {
                tag = FXProject.restoreLibraryMaterialsForFx(tag,
                        tag.getList("libraryMaterials", Tag.TAG_COMPOUND));
                tag.remove("libraryMaterials");
            }
            var fx = new FX();
            fx.setFxLocation(fxLocation);
            fx.deserializeNBT(Platform.getFrozenRegistry(), tag);
            var expected = tag.getCompound("fxData").getList("fxObjects", Tag.TAG_COMPOUND).size();
            var loaded = fx.getFxData().objects().size();
            if (loaded < expected && !com.lowdragmc.photon.client.fx.instance.InstanceBaker.hasInstances(tag.getCompound("fxData"))) {
                FXDiagnostics.failure(fxLocation, "decode", "Loaded " + loaded + " of " + expected
                        + " objects; see preceding object decode messages", tag, null);
            }
            return fx;
        } catch (StackOverflowError tooDeep) {
            // same containment as readTag: deeply nested (or cyclic-reference) data must fail this one
            // effect, not the client; the partial fx is discarded
            Photon.LOGGER.warn("Failed to load fx {}: nested data is too deep", fxLocation);
            FXDiagnostics.failure(fxLocation, "decode", "Nested data is too deep", null, null);
            return null;
        } catch (Exception e) {
            Photon.LOGGER.warn("Failed to load fx {}", fxLocation, e);
            FXDiagnostics.failure(fxLocation, "decode", "Effect deserialization threw an exception", tag, e);
            return null;
        }
    }

    /**
     * Run the project datafixer on a versioned {@code .fx} root tag. Files without a {@code version}
     * (everything exported before versioning) pass through untouched: they span all historical
     * versions and the deserializers' inline legacy fallbacks already handle them — running the
     * V1→current fixers on data of unknown true version would risk double-migration.
     */
    /**
     * An {@code .fx} that was overwritten with a Photon 2 editor project ({@code meta} + {@code data.fx}).
     * Opening or playing that file used to yield an empty effect because the definition sits under
     * {@code data.fx}, not at the root.
     */
    public static boolean isProjectDocument(CompoundTag tag) {
        return tag.contains("meta", Tag.TAG_COMPOUND)
                && tag.contains("data", Tag.TAG_COMPOUND)
                && tag.getCompound("data").contains("fx", Tag.TAG_COMPOUND);
    }

    public static CompoundTag applyVersionFixes(CompoundTag tag) {
        // A project saved over an .fx still has to play: unwrap to the definition.
        if (isProjectDocument(tag)) {
            var projectData = tag.getCompound("data");
            var fx = projectData.getCompound("fx").copy();
            // Keep snapshots on the unwrapped tag: readTag can run on a worker, so registration is deferred
            // until FX deserialization on the client thread.
            if (projectData.contains("libraryMaterials", Tag.TAG_LIST)) {
                fx.put("libraryMaterials", projectData.getList("libraryMaterials", Tag.TAG_COMPOUND).copy());
            }
            var meta = tag.getCompound("meta");
            if (meta.contains("version_num", Tag.TAG_INT) && !fx.contains("version", Tag.TAG_INT)) {
                fx.putInt("version", meta.getInt("version_num"));
            }
            tag = fx;
        }
        // Photon 1 used {fx:{mainFX:{fxObjects:[...]}}}; recognize that exact
        // shape before the versioned Photon 2 fixer. Conversion only changes
        // this in-memory tag and never overwrites the author's original file.
        var photon1 = tag.contains("fx", Tag.TAG_COMPOUND) ? tag.getCompound("fx") : tag;
        if ((photon1.contains("mainFX", Tag.TAG_COMPOUND)
                && photon1.getCompound("mainFX").contains("fxObjects", Tag.TAG_LIST))
                || tag.contains("emitters", Tag.TAG_LIST)) {
            var converted = com.lowdragmc.photon.client.fx.compat.FXCompat.mapEffect(tag);
            converted.putInt("version", FXProject.VERSION);
            return converted;
        }
        if (!tag.contains("version", Tag.TAG_INT)) {
            return tag;
        }
        int version = tag.getInt("version");
        if (version >= FXProject.VERSION) {
            return tag;
        }
        // the fixers navigate the project "data" shape {fx: {fxData: ...}} — wrap, fix, unwrap
        var wrapped = new CompoundTag();
        wrapped.put("fx", tag);
        var fixed = PhotonFXProjectDataFixer.INSTANCE.applyFixes(version, FXProject.VERSION, wrapped).getCompound("fx");
        fixed.putInt("version", FXProject.VERSION);
        return fixed;
    }

}

