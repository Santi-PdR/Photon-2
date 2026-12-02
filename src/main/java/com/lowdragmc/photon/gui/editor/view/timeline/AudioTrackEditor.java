package com.lowdragmc.photon.gui.editor.view.timeline;

import com.lowdragmc.lowdraglib2.configurator.ui.BooleanConfigurator;
import com.lowdragmc.lowdraglib2.configurator.ui.Configurator;
import com.lowdragmc.lowdraglib2.configurator.ui.ConfiguratorGroup;
import com.lowdragmc.lowdraglib2.configurator.ui.ConfiguratorSelectorConfigurator;
import com.lowdragmc.lowdraglib2.configurator.ui.NumberConfigurator;
import com.lowdragmc.lowdraglib2.configurator.ui.RegistrySearchComponent;
import com.lowdragmc.lowdraglib2.configurator.ui.SelectorConfigurator;
import com.lowdragmc.lowdraglib2.gui.ColorPattern;
import com.lowdragmc.lowdraglib2.gui.ui.UIElement;
import com.lowdragmc.lowdraglib2.gui.ui.elements.Button;
import com.lowdragmc.lowdraglib2.gui.ui.data.TextWrap;
import com.lowdragmc.lowdraglib2.gui.ui.elements.Dialog;
import com.lowdragmc.lowdraglib2.gui.ui.elements.Label;
import com.lowdragmc.lowdraglib2.gui.ui.event.UIEventListener;
import com.lowdragmc.lowdraglib2.gui.ui.event.UIEvents;
import com.lowdragmc.lowdraglib2.gui.ui.utils.UIElementProvider;
import com.lowdragmc.lowdraglib2.gui.util.DrawerHelper;
import com.lowdragmc.lowdraglib2.gui.util.TreeBuilder;
import com.lowdragmc.photon.client.fx.timeline.AudioAssetImporter;
import com.lowdragmc.photon.client.fx.timeline.AudioClip;
import com.lowdragmc.photon.client.fx.timeline.AudioConverter;
import com.lowdragmc.photon.client.fx.timeline.AudioTrack;
import com.lowdragmc.photon.client.fx.timeline.Clip;
import com.lowdragmc.photon.client.fx.timeline.SoundLengthCache;
import com.lowdragmc.photon.client.fx.timeline.Track;
import com.lowdragmc.photon.client.gameobject.emitter.data.number.Constant;
import com.lowdragmc.photon.client.gameobject.emitter.data.number.NumberFunctionConfig;
import com.lowdragmc.photon.client.gameobject.emitter.data.number.RandomConstant;
import com.lowdragmc.photon.client.gameobject.emitter.data.number.curve.Curve;
import com.lowdragmc.photon.client.gameobject.emitter.data.number.curve.CurveConfig;
import com.lowdragmc.photon.client.gameobject.emitter.data.number.curve.RandomCurve;
import com.lowdragmc.photon.client.gameobject.emitter.data.number.configurator.NumberFunctionConfigurator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import javax.annotation.Nullable;
import java.util.List;
import java.io.File;

/**
 * Editor for {@code audio} tracks: an optional bound-target header (position source for 3D playback; the
 * effect itself when none is bound) + a lane of {@link AudioClip}s. Each clip picks a {@code SoundEvent} and
 * plays it for the clip's span; the inspector exposes sound / volume / pitch / category / 3D + range / loop,
 * and the clip draws loop sub-divisions so the user sees how many times the sound repeats. The track's own
 * inspector adds the sound played when the effect is removed ({@link AudioTrack#onRemove()}).
 */
@OnlyIn(Dist.CLIENT)
public class AudioTrackEditor extends ClipTrackEditor {

    @Override
    public ColorPattern chipColor() {
        return ColorPattern.ORANGE;
    }

    @Override
    public ColorPattern clipFillColor() {
        return ColorPattern.T_ORANGE;
    }

    @Override
    public UIElement buildHeaderContent(TimelineContext ctx, Track track, TrackUIState state) {
        var header = new UIElement().layout(layout -> {
            layout.flex(1);
            layout.heightPercent(100);
            layout.flexDirection(dev.vfyjxf.taffy.style.FlexDirection.ROW);
            layout.gapAll(2);
        });
        header.addChild(buildTargetSlot(ctx, track, true));
        // One click from the track itself imports a sound and creates a clip at the playhead; users
        // no longer need to create an empty clip first and discover the import button in the inspector.
        // mp3/wav/mp4/… are converted to Ogg Vorbis automatically on import.
        header.addChild(new Button().setText("\u266A+").setOnClick(event -> {
            var mui = event.currentElement.getModularUI();
            if (mui != null) importSoundAsClip(ctx, track, mui.ui.rootElement);
        }).layout(layout -> layout.width(34).heightPercent(100))
                .style(style -> style.tooltips("photon.gui.editor.timeline.audio.import_audio")));
        return header;
    }

    private static void importSoundAsClip(TimelineContext ctx, Track track, UIElement host) {
        Dialog.showFileDialog("photon.gui.editor.timeline.audio.import_audio",
                new File(System.getProperty("user.home")), true,
                Dialog.suffixFilter(AudioConverter.supportedSuffixes()), file -> {
                    if (file == null || !file.isFile()) return;
                    AudioAssetImporter.importSoundAsync(file).whenComplete((sound, importFailure) ->
                            Minecraft.getInstance().execute(() -> {
                                if (importFailure != null) {
                                    com.lowdragmc.photon.Photon.LOGGER.error(
                                            "Could not import Photon audio {}", file, importFailure);
                                    reportImportFailure(importFailure);
                                    return;
                                }
                                Minecraft.getInstance().reloadResourcePacks().whenComplete((ignored, failure) -> {
                                    if (failure != null) {
                                        com.lowdragmc.photon.Photon.LOGGER.error(
                                                "Failed to register imported Photon audio", failure);
                                        return;
                                    }
                                    // the clip is as long as the sound. Its length is read off-thread the first time it
                                    // is asked for, and the reload that just registered the sound forgot every length:
                                    // asking once right here always answered 0, and every imported clip took the
                                    // default length instead of the sound's. Wait for the measurement (a few ms).
                                    SoundLengthCache.ticksWhenKnown(sound)
                                            .completeOnTimeout(0.0, 10, java.util.concurrent.TimeUnit.SECONDS)
                                            .thenAccept(ticks -> Minecraft.getInstance().execute(() -> {
                                                double duration = ticks > 0 ? Math.ceil(ticks) : ctx.defaultClipDuration(track.targetId());
                                                var clip = new AudioClip(Math.max(0, ctx.currentTimeTicks()), Math.max(1, duration), 1.0f)
                                                        .sound(sound);
                                                ctx.addClip(track, clip);
                                                ctx.refreshPreview();
                                            }));
                                });
                            }));
                }).show(host);
    }

    /** Tells the user why their file could not be imported instead of only logging it. */
    private static void reportImportFailure(Throwable failure) {
        var player = Minecraft.getInstance().player;
        if (player == null) return;
        var cause = failure;
        while (cause.getCause() != null && (cause instanceof java.util.concurrent.CompletionException
                || cause instanceof java.util.concurrent.ExecutionException)) {
            cause = cause.getCause();
        }
        var reason = cause.getMessage() == null ? cause.toString() : cause.getMessage();
        player.displayClientMessage(Component.translatable(
                "photon.gui.editor.timeline.audio.import_failed", reason), false);
    }

    @Override
    protected void onLaneDoubleClick(TimelineContext ctx, Track track, float x, float y) {
        ctx.addClip(track, new AudioClip(Math.max(0, Math.round(ctx.xToTick(x))),
                ctx.defaultClipDuration(track.targetId()), 1.0f));
    }

    @Override
    protected void onLaneRightClick(TimelineContext ctx, Track track, float x, float y) {
        var startTick = Math.max(0, Math.round(ctx.xToTick(x)));
        var menu = TreeBuilder.Menu.start();
        menu.leaf("photon.gui.editor.timeline.add_clip",
                () -> ctx.addClip(track, new AudioClip(startTick, ctx.defaultClipDuration(track.targetId()), 1.0f)));
        ctx.openMenu(x, y, menu);
    }

    @Nullable
    @Override
    protected String clipLabel(TimelineContext ctx, Track track, Clip clip) {
        return clip instanceof AudioClip audio ? audio.sound().getPath() : null;
    }

    @Override
    protected void drawClipDecoration(GuiGraphics graphics, TimelineContext ctx, Track track, Clip clip,
                                      float x, float y, float w, float h, float pt) {
        if (!(clip instanceof AudioClip audio)) {
            return;
        }
        if (!audio.loop()) return;
        // one sub-division per loop, spaced by the auto-detected sound length (the clip length = rounds)
        var loop = SoundLengthCache.getTicks(audio.sound());
        if (loop <= 0) return;
        var step = (float) (loop * ctx.scale());
        if (step < 2) return; // avoid drawing a solid block when the loop is tiny at this zoom
        for (float lx = x + step; lx < x + w - 0.5f; lx += step) {
            DrawerHelper.drawSolidRect(graphics, lx - 0.5f, y + 1, 1, h - 2, ColorPattern.T_WHITE.color);
        }
    }

    /** The track inspector's own rows, above mute/lock: what plays when the effect is removed. */
    @Override
    protected void buildHeaderConfigurator(ConfiguratorGroup group, TimelineContext ctx, Track track) {
        if (!(track instanceof AudioTrack audioTrack)) return;
        // "nothing" / "play a sound", the sound's settings unfolding under the latter: the same rows as a clip,
        // minus loop (a one-shot), with the clip preview button to hear it without removing anything
        group.addConfigurator(new ConfiguratorSelectorConfigurator<>("photon.gui.editor.timeline.audio.on_remove",
                audioTrack::onRemoveEnabled, v -> { audioTrack.onRemoveEnabled(v); ctx.refreshPreview(); },
                audioTrack.onRemoveEnabled(), true, List.of(false, true),
                enabled -> enabled ? "photon.gui.editor.timeline.audio.on_remove.sound"
                        : "photon.gui.editor.timeline.audio.on_remove.none",
                (enabled, sub) -> {
                    if (enabled) buildAudioConfigurator(sub, ctx, audioTrack.onRemove(), false);
                }).setTips("photon.gui.editor.timeline.audio.on_remove.tip"));
    }

    @Override
    protected void buildClipConfigurator(ConfiguratorGroup group, TimelineContext ctx, Track track, Clip clip) {
        if (!(clip instanceof AudioClip audio)) return;
        buildAudioConfigurator(group, ctx, audio, true);
    }

    /**
     * The rows of one sound's settings: for a clip on the lane, and for the track's "on remove" sound
     * ({@code withLoop} false: it plays once, a loop would never end).
     */
    private static void buildAudioConfigurator(ConfiguratorGroup group, TimelineContext ctx, AudioClip audio,
                                               boolean withLoop) {
        var defaultSound = resolveSound(audio.sound());
        group.addConfigurator(new RegistrySearchComponent<>("photon.gui.editor.timeline.audio.sound",
                () -> resolveSound(audio.sound()),
                v -> {
                    var key = BuiltInRegistries.SOUND_EVENT.getKey(v);
                    if (key != null) audio.sound(key);
                    // the clip label + loop sub-divisions are live-bound, so no rebuild is needed here
                    ctx.refreshPreview();
                }, defaultSound, true, BuiltInRegistries.SOUND_EVENT,
                UIElementProvider.text(sound -> {
                    var key = BuiltInRegistries.SOUND_EVENT.getKey(sound);
                    return key == null ? Component.translatable("photon.gui.editor.timeline.audio.unknown_sound") : Component.literal(key.toString());
                })));
        Button importedSoundButton = new Button();
        importedSoundButton.setText(Component.literal(audio.sound().toString()));
        importedSoundButton.layout(layout -> layout.flex(1));
        var oggConfigurator = new Configurator("photon.gui.editor.timeline.audio.ogg")
                .addInlineChild(importedSoundButton)
                .addInlineChild(new Button().setText("photon.gui.editor.timeline.audio.import_audio", true)
                        .setOnClick(event -> {
                            var mui = event.currentElement.getModularUI();
                            if (mui == null) return;
                            Dialog.showFileDialog("photon.gui.editor.timeline.audio.import_audio",
                                    new File(System.getProperty("user.home")), true,
                                    Dialog.suffixFilter(AudioConverter.supportedSuffixes()), file -> {
                                        if (file == null || !file.isFile()) return;
                                        importSound(ctx, audio, importedSoundButton, file);
                                    }).show(mui.ui.rootElement);
                        }).layout(layout -> layout.flex(1)));
        group.addConfigurator(oggConfigurator);
        addStereoWarning(group, ctx, audio, importedSoundButton);
        // a preview button: play the sound once (non-positional) so the user can hear it
        group.addConfigurator(new Configurator("photon.gui.editor.timeline.audio.preview").addInlineChild(
                new Button().setText("photon.gui.editor.timeline.audio.play", true)
                        .setOnClick(e -> previewSound(audio))
                        .layout(layout -> layout.flex(1).height(14))));
        group.addConfigurator(new NumberFunctionConfigurator("photon.gui.editor.timeline.audio.volume",
                audio::volume, fn -> { audio.volume(fn); ctx.refreshPreview(); }, true, VOLUME_CONFIG));
        group.addConfigurator(new NumberFunctionConfigurator("photon.gui.editor.timeline.audio.pitch",
                audio::pitch, fn -> { audio.pitch(fn); ctx.refreshPreview(); }, true, PITCH_CONFIG));
        group.addConfigurator(new SelectorConfigurator<>("photon.gui.editor.timeline.audio.category",
                audio::category, v -> { audio.category(v); ctx.refreshPreview(); }, audio.category(), true,
                List.of(SoundSource.values()), SoundSource::getName));
        group.addConfigurator(new BooleanConfigurator("photon.gui.editor.timeline.audio.attenuation",
                audio::attenuation, v -> { audio.attenuation(v); ctx.refreshPreview(); }, audio.attenuation(), true)
                .setTips("photon.gui.editor.timeline.audio.attenuation.tip"));
        group.addConfigurator(new NumberConfigurator("photon.gui.editor.timeline.audio.range",
                () -> (double) audio.range(), v -> { audio.range(v.floatValue()); ctx.refreshPreview(); },
                (double) audio.range(), true).setRange(AudioClip.MIN_RANGE, AudioClip.MAX_RANGE)
                .setTips("photon.gui.editor.timeline.audio.range.tip"));
        if (withLoop) {
            group.addConfigurator(new BooleanConfigurator("photon.gui.editor.timeline.audio.loop",
                    audio::loop, v -> { audio.loop(v); ctx.refreshPreview(); }, audio.loop(), true));
        }
    }

    /**
     * Imports {@code file} (converted to mono Ogg as needed), points the clip at it and reloads resources so the
     * new sound event exists; the imported-sound button shows the id once the reload is through.
     */
    private static void importSound(TimelineContext ctx, AudioClip audio, Button importedSoundButton, File file) {
        importSound(ctx, audio, importedSoundButton, file, null);
    }

    /** {@code cleanup} is an optional temporary source kept until its background conversion has finished. */
    private static void importSound(TimelineContext ctx, AudioClip audio, Button importedSoundButton, File file,
                                    @Nullable File cleanup) {
        AudioAssetImporter.importSoundAsync(file).whenComplete((sound, importFailure) -> {
            if (cleanup != null) {
                try {
                    java.nio.file.Files.deleteIfExists(cleanup.toPath());
                    java.nio.file.Files.deleteIfExists(cleanup.getParentFile().toPath());
                } catch (Exception failure) {
                    com.lowdragmc.photon.Photon.LOGGER.warn("Could not remove temporary Photon audio {}", cleanup, failure);
                }
            }
            Minecraft.getInstance().execute(() -> {
                if (importFailure != null) {
                    com.lowdragmc.photon.Photon.LOGGER.error("Could not import Photon audio {}", file, importFailure);
                    reportImportFailure(importFailure);
                    return;
                }
                audio.sound(sound);
                ctx.refreshPreview();
                Minecraft.getInstance().reloadResourcePacks().whenComplete((ignored, failure) ->
                        Minecraft.getInstance().execute(() -> {
                            if (failure != null) {
                                com.lowdragmc.photon.Photon.LOGGER.error("Failed to load imported Photon audio", failure);
                                reportImportFailure(failure);
                            } else {
                                importedSoundButton.setText(Component.literal(sound.toString()));
                                ctx.refreshPreview();
                            }
                        }));
            });
        });
    }

    /**
     * A row, shown only while the clip is 3D and its sound file is stereo, saying that the game plays a stereo
     * sound everywhere at the same volume (OpenAL only positions mono sources) with a button that re-imports the
     * sound as mono. Sounds imported before this build were kept stereo, so most authors hit this once per clip.
     */
    private static void addStereoWarning(ConfiguratorGroup group, TimelineContext ctx, AudioClip audio,
                                         Button importedSoundButton) {
        var row = new Configurator("photon.gui.editor.timeline.audio.stereo");
        row.inlineContainer.addChild(new Button().setText("photon.gui.editor.timeline.audio.stereo.fix", true)
                .setOnClick(e -> makeMono(ctx, audio, importedSoundButton))
                .layout(layout -> layout.flex(1).height(14)));
        var reason = new Label().setText("photon.gui.editor.timeline.audio.stereo.reason");
        reason.textStyle(style -> style.textWrap(TextWrap.WRAP).adaptiveHeight(true));
        row.addChild(reason);
        row.setDisplay(false);
        group.addConfigurator(row);
        var listener = new UIEventListener[1];
        listener[0] = e -> {
            if (row.getParent() == null) { // the inspector was rebuilt away: stop polling
                group.removeEventListener(UIEvents.TICK, listener[0]);
                return;
            }
            var stereo = audio.attenuation() && SoundLengthCache.getChannels(audio.sound()) > 1;
            if (row.isDisplayed() != stereo) {
                row.setDisplay(stereo);
            }
        };
        group.addEventListener(UIEvents.TICK, listener[0]);
    }

    /** Re-imports the clip's current sound file as a mono workspace sound (see {@link #addStereoWarning}). */
    private static void makeMono(TimelineContext ctx, AudioClip audio, Button importedSoundButton) {
        var mc = Minecraft.getInstance();
        File copy = null;
        boolean handedToImporter = false;
        try {
            var weighed = mc.getSoundManager().getSoundEvent(audio.sound());
            var sound = weighed == null ? null : weighed.getSound(net.minecraft.util.RandomSource.create());
            if (sound == null || sound.getType() != net.minecraft.client.resources.sounds.Sound.Type.FILE) {
                throw new java.io.IOException("The sound " + audio.sound() + " has no file to convert");
            }
            var path = sound.getPath().getPath(); // sounds/<name>.ogg
            var name = path.substring(path.lastIndexOf('/') + 1);
            // the import keeps the file's base name: the same name again replaces the stereo workspace file,
            // a vanilla / other mod sound becomes a workspace copy
            var folder = java.nio.file.Files.createTempDirectory("photon-mono");
            copy = folder.resolve(name.endsWith(".ogg") ? name : name + ".ogg").toFile();
            try (var input = mc.getResourceManager().open(sound.getPath())) {
                java.nio.file.Files.copy(input, copy.toPath());
            }
            SoundLengthCache.clear();
            handedToImporter = true;
            importSound(ctx, audio, importedSoundButton, copy, copy);
        } catch (Exception exception) {
            com.lowdragmc.photon.Photon.LOGGER.error("Could not fold {} down to mono", audio.sound(), exception);
            reportImportFailure(exception);
        } finally {
            if (copy != null && !handedToImporter) {
                copy.delete();
                copy.getParentFile().delete();
            }
        }
    }

    /** Play the clip's sound once, non-positional, honoring its category/volume/pitch, for previewing.
     *  The envelopes are sampled at the clip's start — a one-shot preview cannot follow a curve. */
    private static void previewSound(AudioClip audio) {
        var event = BuiltInRegistries.SOUND_EVENT.get(audio.sound());
        if (event == null && Minecraft.getInstance().getSoundManager().getSoundEvent(audio.sound()) != null) {
            event = SoundEvent.createVariableRangeEvent(audio.sound());
        }
        if (event == null) return;
        Minecraft.getInstance().getSoundManager().play(new SimpleSoundInstance(
                audio.sound(), audio.category(), Math.max(0.0001f, audio.volumeAt(0)), audio.pitchAt(0),
                SoundInstance.createUnseededRandom(), false, 0, SoundInstance.Attenuation.NONE, 0, 0, 0, true));
    }

    // real @NumberFunctionConfig instances for the editor rows (same reflection trick as
    // PostProcessTrackEditor): volume is 0..1, pitch is the range the sound engine accepts
    @SuppressWarnings("unused")
    private static final class ConfigHolders {
        @NumberFunctionConfig(types = {Constant.class, RandomConstant.class, Curve.class, RandomCurve.class},
                defaultValue = 1, curveConfig = @CurveConfig(bound = {0, 1}))
        private float volume;
        @NumberFunctionConfig(types = {Constant.class, RandomConstant.class, Curve.class, RandomCurve.class},
                defaultValue = 1, curveConfig = @CurveConfig(bound = {0.5f, 2}))
        private float pitch;
    }

    private static final NumberFunctionConfig VOLUME_CONFIG = readConfig("volume");
    private static final NumberFunctionConfig PITCH_CONFIG = readConfig("pitch");

    private static NumberFunctionConfig readConfig(String field) {
        try {
            return ConfigHolders.class.getDeclaredField(field).getAnnotation(NumberFunctionConfig.class);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException(e);
        }
    }

    /** Resolve a stored sound id to its SoundEvent, falling back to a always-present vanilla sound. */
    private static SoundEvent resolveSound(net.minecraft.resources.ResourceLocation id) {
        var sound = BuiltInRegistries.SOUND_EVENT.get(id);
        return sound != null ? sound : SoundEvents.UI_BUTTON_CLICK.value();
    }
}
