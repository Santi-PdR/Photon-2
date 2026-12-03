package com.lowdragmc.photon.client.fx.timeline;

import com.lowdragmc.photon.client.fx.FXRuntime;
import com.lowdragmc.photon.client.fx.IEffectExecutor;
import com.lowdragmc.photon.client.gameobject.FXObject;
import com.lowdragmc.photon.client.postfx.runtime.PostFXTargetPool;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import org.joml.Vector3f;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Master-clock driver for a {@link Timeline}. Advanced once per tick from the always-on root object
 * (see {@code FXRuntime}), so it runs identically in the editor (deterministically replayed by
 * {@code SceneView.simulateTo}) and in-world.
 * <p>
 * It does not emit or remove objects — every object is emitted once by {@code FXRuntime.emit}. Each
 * tick the player resolves, per controlled object, two flags via {@link TimelineState}:
 * <ul>
 *   <li>{@code selfActive} (ticking) and {@code selfTimelineVisible} (rendering), set on the object;
 *       both are hierarchical so descendants inherit them.</li>
 *   <li>control-track clips additionally {@code reset()} the object (age 0, fresh) and reseed it at
 *       each clip start.</li>
 * </ul>
 * Objects not referenced by any track are left untouched (default active + visible).
 */
public class TimelinePlayer {
    protected final FXRuntime runtime;
    private final Timeline timeline;
    /** Per-object previously-active control clip, used to detect restart (enter/switch) transitions. */
    private final Map<UUID, Clip> lastControlClip = new HashMap<>();
    /**
     * Objects that left a draining control clip and still have something to show. They keep ticking (see
     * {@link TimelineState#resolve(boolean, boolean, boolean, boolean, boolean)}) until what they emitted is gone, so
     * an effect ends instead of disappearing. Ported from Photon 26.3.
     */
    private final Set<UUID> draining = new HashSet<>();
    /** Objects controlled on the previous evaluation, to revert ones that stop being controlled. */
    private final Set<UUID> lastControlled = new HashSet<>();
    /** Objects speed-controlled on the previous evaluation, to revert ones that stop (back to speed 1). */
    private final Set<UUID> lastSpeedControlled = new HashSet<>();
    /** Animated property keys per object on the previous evaluation, for {@link #animates}. */
    private final Map<UUID, Set<String>> lastAnimated = new HashMap<>();
    @Nullable
    protected IEffectExecutor effect;
    /**
     * The master clock, in fractional ticks ({@link FXRuntime#setRate}); rebuilt by {@link #begin}.
     * <p>
     * A timeline without sections gets a clock with none, which is the plain {@code time += rate} this class always
     * did. With sections, the same clock decides what happens at a seam (repeat, jump, end) — ported from 26.3.
     */
    private SectionClock clock = new SectionClock(List.of(), 0, null, true);
    /** Whether the clock follows sections (repeats, jumps, requests); the editor turns it off for replays. */
    private boolean followSections = true;
    @Nullable
    private SectionClock.JumpListener clockListener;
    @Nullable
    private SectionControl sectionControl;
    /** Content end of the current playback, snapshotted from {@link Timeline#getDuration()} in
     *  {@link #begin} (in-world data never changes mid-play; the editor re-begins on every replay). */
    private double duration = 0;
    /** Set by {@link #stop()} (FX destroyed): the timeline is finished regardless of the clock. */
    private boolean stopped = false;
    /** Time of the most recent {@link #evaluate}, so {@link #frame} can interpolate within the tick. */
    private double lastEvalTime = 0;
    /** Playback-time delta for the current game tick, used to interpolate frames at the same rate. */
    private float frameRate = 1f;
    /** When recording (editor only), the per-frame re-apply is frozen so gizmo/inspector edits to the
     *  target persist between ticks instead of being stomped by the sampled pose. */
    private boolean recording = false;
    /** Whether signal tracks fire. Default true (in-world); the editor gates it to live playback only. */
    private boolean dispatchSignals = true;
    private boolean executorAllowsEvents = true;
    /** Highest tick already dispatched signals for, so a forward window never re-fires (reset on begin). */
    private double lastSignalTick = -1;
    /** Per-audio-track currently-playing sound instance and the clip that spawned it. */
    private final Map<AudioTrack, TimelineSoundInstance> audioInstances = new HashMap<>();
    private final Map<AudioTrack, AudioClip> audioClips = new HashMap<>();
    /** Whether audio tracks play. Default true (in-world); the editor gates it to live playback only. */
    private boolean audioEnabled = true;
    /** Editor preview: force non-positional audio so 3D/attenuated clips are still audible in the editor
     *  (the preview listener isn't at the clip's world position). Stays false in-world for real 3D. */
    private boolean editorPreview = false;
    /** Last frame whose post-process clips were submitted by this timeline. */
    private long postProcessFrame = Long.MIN_VALUE;

    public TimelinePlayer(FXRuntime runtime, Timeline timeline) {
        this.runtime = runtime;
        this.timeline = timeline;
    }

    public boolean isEmpty() {
        return timeline.isEmpty();
    }

    public FXRuntime runtime() {
        return runtime;
    }

    public double localTime() {
        return clock.time();
    }

    /** Sections of this timeline, driven from outside (commands, the editor preview). */
    public SectionControl sections() {
        if (sectionControl == null) sectionControl = new SectionControl(this);
        return sectionControl;
    }

    SectionClock clock() {
        return clock;
    }

    /** The section the clock is in right now; null before the first, after the end, or with no sections. */
    @Nullable
    public String currentSection() {
        return clock.current();
    }

    /** The editor follows sections only during live playback, so replays and seeks stay in time order. */
    public void setFollowSections(boolean followSections) {
        this.followSections = followSections;
        clock.follow(followSections());
    }

    public boolean isFollowSections() {
        return followSections();
    }

    /** Nested timelines follow the outer playback: the editor turns this off for replays. */
    protected boolean followSections() {
        return followSections;
    }

    /** Hears the clock wrap or jump; the editor uses it to keep its preview clock on timeline time. */
    public void setClockListener(@Nullable SectionClock.JumpListener clockListener) {
        this.clockListener = clockListener;
        if (clock != null) clock.jumpListener(clockListener);
    }

    /** Called from {@code FXRuntime.emit} after all objects are emitted; resets the clock. */
    public void begin(IEffectExecutor effect) {
        begin(effect, null);
    }

    /** {@link #begin(IEffectExecutor)} from the start of {@code startSection} (null or unknown: from 0). */
    public void begin(IEffectExecutor effect, @Nullable String startSection) {
        this.effect = effect;
        this.postProcessFrame = Long.MIN_VALUE;
        this.executorAllowsEvents = effect.allowTimelineEvents();
        this.duration = timeline.getDuration();
        this.clock = new SectionClock(timeline.sections(), duration, timeline.releaseSection(),
                timeline.releaseNow());
        if (!clock.skipped().isEmpty()) {
            warnOnce("sections " + clock.skipped()
                    + " are empty (sharing a start, or starting at or after the content end) and are left out");
        }
        clock.jumpListener(clockListener);
        clock.follow(followSections());
        clock.begin(startSection);
        this.stopped = false;
        this.lastSignalTick = -1;
        this.warned.clear();
        this.lastControlClip.clear();
        this.draining.clear();
        this.lastControlled.clear();
        this.lastSpeedControlled.clear();
        this.lastAnimated.clear();
        stopAllAudio();
        // apply the starting state before any object ticks (avoids a one-tick artifact)
        evaluate(clock.time(), true);
    }

    /** Advance the master clock by one tick. */
    public void tick() {
        tick(1f);
    }

    /**
     * Advance the master clock by one tick of playback, scaled by the runtime's rate — 0 freezes
     * the timeline where it is, 2 moves it two ticks per game tick ({@link FXRuntime#setRate}).
     *
     * <p>The evaluation happens at the time <i>before</i> the step, as the unscaled version did, so
     * content exactly at {@code 0} is applied before anything ticks and content at the duration is
     * evaluated before {@link #isFinished()} turns true.
     */
    public void tick(float rate) {
        if (stopped) return;
        frameRate = FXObject.sanitizeTimeScale(rate);
        clock.follow(followSections());
        // a jump requested from outside takes effect now, before anything is evaluated
        clock.applyPendingJump();
        // after running into an end, every evaluation is "nothing on": what was on stops, or drains
        var ending = clock.endPending();
        evaluate(clock.time(), !ending && !clock.ended());
        if (ending) clock.markEnded();
        if (stopped) return;
        // Every seam passed on the way is handled inside step: a repeating section wraps to its own start, a
        // "then: end" stops the clock. Without sections this is the plain time += rate.
        var before = clock.time();
        clock.step(frameRate);
        // Evaluate the exact end once when a tick crosses it. Otherwise rates above 1, or a fractional duration, can
        // finish the playback without ever applying its final state. (A seam that wrapped or ended already did.)
        if (!isStartDelayed() && before <= duration && clock.time() > duration
                && !clock.endPending() && !clock.ended()) {
            evaluate(duration);
        }
        if (clock.capped()) {
            warnOnce("a tick crossed too many section seams and was cut short: a section is very short for the playback rate");
        }
    }

    /**
     * Whether this playback has no future content: the timeline is empty, {@link #stop()} was called,
     * or the master clock passed the content end. Boundary: {@link #tick()} evaluates at {@code localTime}
     * <i>then</i> increments, so content exactly at the duration (e.g. a signal at t=D, fired in the
     * window {@code (last, D]}) is evaluated before this turns true.
     * <p>
     * Objects keep-alive on this (see {@code FXRuntime}): while unfinished, timeline objects must stay
     * in the particle engine for future clips to reactivate/restart them.
     */
    public boolean isFinished() {
        return isEmpty() || stopped || clock.ended() || clock.time() > duration;
    }

    /** Whether {@link #stop()} was called: the playback is over regardless of where the clock is. */
    public boolean isStopped() {
        return stopped;
    }

    /** One message per distinct problem per playback: a clock that complains every tick is worse than silence. */
    private final Set<String> warned = new HashSet<>();

    private void warnOnce(String message) {
        if (warned.add(message)) {
            com.lowdragmc.photon.Photon.LOGGER.warn("photon timeline: {}", message);
        }
    }

    /** The content end (ticks) snapshotted for the current playback; see {@link Timeline#getDuration()}. */
    public double getDuration() {
        return duration;
    }

    /** Finish this playback for good (FX destroyed): silences audio and makes {@link #isFinished()} true. */
    public void stop() {
        stopped = true;
        stopAllAudio();
    }

    /**
     * The effect is being stopped, without force: play the timeline's release section out instead of cutting at
     * once. False when there is none (the caller then stops the timeline as usual). Ported from 26.3.
     */
    public boolean beginWindDown() {
        return !stopped && !isFinished() && clock.beginWindDown();
    }

    /**
     * Per-frame pass (driven from the always-on root's frame update): re-applies the animation tracks at
     * the current fractional master time ({@code lastEvalTime + partialTicks}) so transform animation is
     * smooth between ticks instead of stepping 20×/s. {@code partialTicks} is 0 while paused (the editor
     * gates it), so the pose stays put when stopped.
     */
    public void frame(float partialTicks) {
        if (stopped || clock.ended()) return;
        if (recording()) return; // keep the user's live edits to the recording target
        // a seam that wraps or jumps must not be interpolated through: the frames between two ticks would sample
        // the time the clock never passes, so they stop just short of it
        applyAnimations(Math.min(lastEvalTime + partialTicks * frameRate, clock.frameCap()));
    }

    /** Submit timeline post effects once per rendered frame, before the scene's particle passes. */
    public void preparePostProcess(float partialTicks) {
        if (stopped || effect == null || runtime.root instanceof FXObject root && root.getDelay() > 0) return;
        long frame = PostFXTargetPool.currentFrame();
        if (postProcessFrame == frame) return;
        postProcessFrame = frame;
        applyPostProcess(Math.min(lastEvalTime + partialTicks * frameRate, clock.frameCap()));
    }

    /** Submit every active post-process clip's effect (weighted by its fade envelope) to the
     *  execution context's sink for THIS frame. */
    private void applyPostProcess(double time) {
        if (effect == null) return;
        for (var track : timeline.leafTracks(false)) {
            if (track.mute() || !(track instanceof PostProcessTrack)) continue;
            if (!(track.clipAt(time) instanceof PostProcessClip clip)) continue;
            var path = clip.effectPath();
            if (path == null) continue;
            var local = clip.localTime(time);
            float weight = clip.weightAt(local);
            if (weight <= 0) continue;
            effect.postEffectSink().submit(path, clip.sampleParams(local), weight);
        }
    }

    /** Editor-only: freeze the per-frame re-apply so record mode can capture live target edits. */
    public void setRecording(boolean recording) {
        this.recording = recording;
    }

    /** Editor gate: only dispatch signals during live forward playback (not scrub/preview replays). */
    public void setSignalDispatch(boolean dispatchSignals) {
        this.dispatchSignals = dispatchSignals;
    }

    /** Editor gate: only play audio during live forward playback. Turning it off stops all sounds now. */
    public void setAudioDispatch(boolean audioEnabled) {
        if (this.audioEnabled == audioEnabled) return;
        this.audioEnabled = audioEnabled;
        if (!audioEnabled) {
            stopAllAudio();
            runtime.stopInstanceAudio();
        }
    }

    /** Editor-only: force non-positional playback so 3D clips are still audible in the preview. */
    public void setEditorPreview(boolean editorPreview) {
        this.editorPreview = editorPreview;
    }

    private void evaluate(double time) {
        evaluate(time, true);
    }

    /**
     * @param live false for the evaluation that runs at an end (or past it): the timeline has no future content, so
     *             what was showing stops or drains instead of being gated as if something else were coming
     */
    private void evaluate(double time, boolean live) {
        lastEvalTime = time;
        // a wrap or a jump restarts what has finished, once, right after the seam that caused it
        var jumped = clock.consumeJumped();
        var leaves = timeline.leafTracks(false);
        var controlled = controlledObjectIds(leaves);
        // revert objects that are no longer controlled (e.g. their track/clip was deleted)
        for (var id : lastControlled) {
            if (!controlled.contains(id) && runtime.objects.get(id) instanceof FXObject object) {
                release(object);
                lastControlClip.remove(id);
            }
        }
        lastControlled.clear();
        lastControlled.addAll(controlled);

        for (var id : controlled) {
            if (!(runtime.objects.get(id) instanceof FXObject object)) {
                continue;
            }
            boolean hasActivator = false;
            boolean activatorActive = false;
            boolean hasControl = false;
            Clip controlClip = null;
            for (var track : leaves) {
                if (track.mute()) {
                    continue;
                }
                if (track instanceof ActivatorTrack activator) {
                    if (id.equals(activator.targetId())) {
                        hasActivator = true;
                        // not live (the timeline ran into an end): nothing can come on
                        if (live && activator.clipAt(time) != null) {
                            activatorActive = true;
                        }
                    }
                } else if (track instanceof ControlTrack control) {
                    for (var clip : control.clips()) {
                        if (id.equals(clip.targetId())) {
                            hasControl = true;
                            break;
                        }
                    }
                    if (live && controlClip == null) {
                        controlClip = control.clipForObjectAt(id, time);
                    }
                }
            }

            // control restart: reset + reseed when entering (or switching to) a control clip.
            // Nothing new starts under something winding down: a clip coming on there is as if it were not there.
            var previous = lastControlClip.get(id);
            if (controlClip != null && controlClip != previous && object.hasWindingDownAncestor()) {
                controlClip = null;
            }
            if (controlClip != previous) {
                if (controlClip != null) {
                    draining.remove(id);
                    restart(object, controlClip);
                } else if (previous != null && previous.exitMode() == Clip.ExitMode.DRAIN) {
                    // the clip ended and asked to drain: stop new work, let what is on screen finish
                    windDown(object);
                    draining.add(id);
                }
                lastControlClip.put(id, controlClip);
            } else if (jumped && controlClip != null && !object.hasWindingDownAncestor()
                    && (controlClip.seamMode() == Clip.SeamMode.RESTART || !object.isPlaying())) {
                // on across a wrap or jump: restart what has finished, carry on with what still plays
                restart(object, controlClip);
            }
            if (controlClip == null && draining.contains(id) && !stillShowing(object)) {
                draining.remove(id);
            }

            // not live (the timeline ran into an end): nothing new is gated on, and what ended its clip drains
            var state = live
                    ? TimelineState.resolve(hasActivator, activatorActive, hasControl, controlClip != null,
                            draining.contains(id))
                    : TimelineState.resolve(hasActivator, activatorActive, hasControl, false, true);
            gate(object, state.tick(), state.render());
        }

        if (live) {
            applyAnimations(time);
            applySpeed(leaves, time);
        }
        dispatchSignals(leaves, time, live);
        // a listener may have destroyed the effect: nothing after this may start anything
        if (stopped) return;
        if (!live || isStartDelayed()) {
            stopAllAudio();
            return;
        }
        applyAudio(leaves, time);
        // an FX instance this evaluation activated starts its own timeline before anything under it ticks
        if (effect != null) {
            runtime.beginActiveInstances(effect);
        }
    }

    /**
     * Drive audio-track clips: start a looping {@link TimelineSoundInstance} on clip enter/switch, stop
     * it on exit, and push live volume/pitch (and a moving target's position) while a clip stays active.
     * Gated to live playback by {@link #setAudioDispatch}; a clip shorter than its sound is cut off at
     * the clip end, a longer clip loops (the sound engine handles the looping).
     */
    private void applyAudio(List<Track> leaves, double time) {
        if (!audioDispatch()) {
            stopAllAudio();
            return;
        }
        var soundManager = Minecraft.getInstance().getSoundManager();
        var seen = new HashSet<AudioTrack>();
        for (var track : leaves) {
            if (track.mute() || !(track instanceof AudioTrack audioTrack)) {
                continue;
            }
            seen.add(audioTrack);
            var clip = audioTrack.clipAt(time) instanceof AudioClip ac ? ac : null;
            var previous = audioClips.get(audioTrack);
            var instance = audioInstances.get(audioTrack);
            // Retry sound resolution if the first lookup happened during a resource reload.
            // Otherwise this selected clip would stay silent after that initial miss.
            if (clip != previous || clip != null && instance == null) {
                if (instance != null) {
                    instance.requestStop();
                    audioInstances.remove(audioTrack);
                }
                audioClips.put(audioTrack, clip);
                if (clip != null) {
                    var soundEvent = resolveSound(soundManager, clip);
                    if (soundEvent != null) {
                        var supplier = attenuatedSupplier(audioTrack, clip);
                        // volume/pitch are envelopes over the clip — sample them at clip-local time
                        var local = time - clip.start();
                        var newInstance = new TimelineSoundInstance(soundEvent, clip.category(),
                                clip.volumeAt(local), clip.pitchAt(local), clip.loop(), supplier != null, supplier,
                                clip.range());
                        soundManager.queueTickingSound(newInstance);
                        audioInstances.put(audioTrack, newInstance);
                    }
                }
            } else if (instance != null && clip != null) {
                var local = time - clip.start();
                instance.update(clip.volumeAt(local), clip.pitchAt(local), attenuatedSupplier(audioTrack, clip),
                        clip.range());
            }
        }
        // stop instances whose track was removed / muted since last evaluation
        if (audioInstances.size() > seen.size()) {
            for (var track : new ArrayList<>(audioInstances.keySet())) {
                if (!seen.contains(track)) {
                    var instance = audioInstances.remove(track);
                    if (instance != null) instance.requestStop();
                    audioClips.remove(track);
                }
            }
        }
    }

    private boolean isStartDelayed() {
        return runtime.root instanceof FXObject root && root.getDelay() > 0;
    }

    /**
     * The sound event a clip plays, or null when the sound manager has no such sound (nothing registered it: an
     * unknown id, or an imported sound whose resource pack is not loaded yet). A sound that is known to the sound
     * manager but has no registered event (an imported sound) plays through an ad-hoc event, like the editor's
     * preview button does.
     */
    @Nullable
    private static net.minecraft.sounds.SoundEvent resolveSound(net.minecraft.client.sounds.SoundManager soundManager,
                                                                 AudioClip clip) {
        if (clip.sound() == null || soundManager.getSoundEvent(clip.sound()) == null) {
            return null;
        }
        var soundEvent = BuiltInRegistries.SOUND_EVENT.get(clip.sound());
        return soundEvent != null ? soundEvent : net.minecraft.sounds.SoundEvent.createVariableRangeEvent(clip.sound());
    }

    /**
     * The effect is being removed ({@code FXRuntime.destroy}): start each audio track's "on remove" sound, once, where
     * its clips play (the bound target, or the effect's root). It is a one-shot the sound engine ends by itself, kept
     * out of {@link #audioInstances} on purpose: the removal goes on to {@link #stop} this player, which would cut it.
     *
     * @return how many sounds were started
     */
    public int playRemovalSounds() {
        if (!audioDispatch()) {
            return 0;
        }
        var soundManager = Minecraft.getInstance().getSoundManager();
        int started = 0;
        for (var track : timeline.leafTracks(false)) {
            if (track.mute() || !(track instanceof AudioTrack audioTrack) || !audioTrack.onRemoveEnabled()) {
                continue;
            }
            var clip = audioTrack.onRemove();
            var soundEvent = resolveSound(soundManager, clip);
            if (soundEvent == null) {
                continue;
            }
            var supplier = attenuatedSupplier(audioTrack, clip);
            soundManager.queueTickingSound(new TimelineSoundInstance(soundEvent, clip.category(), clip.volumeAt(0),
                    clip.pitchAt(0), false, supplier != null, supplier, clip.range()));
            started++;
        }
        return started;
    }

    /**
     * A world-position source for positional (3D) playback, or null when the clip is not 3D or in editor
     * preview (forced non-positional so it stays audible). A null supplier makes the sound play
     * non-positional at the listener.
     */
    @Nullable
    private Supplier<Vector3f> attenuatedSupplier(AudioTrack track, AudioClip clip) {
        if (editorPreview() || !clip.attenuation()) {
            return null;
        }
        return soundPosition(runtime, track.targetId());
    }

    /**
     * Where a 3D sound of {@code runtime} plays from: the object {@code targetId} names, or the runtime's root — where
     * the effect is (the entity or block it was started on, moving with it) — when the track has no target or names
     * an object that is gone. A track used to need a bound target for its 3D flag to do anything, which is not what
     * the flag reads like; the root is what nearly every effect means by "here".
     */
    public static Supplier<Vector3f> soundPosition(FXRuntime runtime, @Nullable UUID targetId) {
        return () -> {
            var object = targetId == null ? null : runtime.objects.get(targetId);
            if (object == null) {
                object = runtime.root;
            }
            return object == null ? null : object.transform().position();
        };
    }

    /** Stop and forget every playing audio instance (on reset / pause / dispose). */
    public void stopAllAudio() {
        for (var instance : audioInstances.values()) {
            instance.requestStop();
        }
        audioInstances.clear();
        audioClips.clear();
    }

    /**
     * Drive speed-track targets' {@code selfTimeScale} (children inherit via hierarchical
     * {@code timeScale()}). Runs before the objects' own {@code tick()} consume the scale; objects that
     * stop being speed-controlled (track removed/muted/rebound) revert to 1.
     */
    private void applySpeed(java.util.List<Track> leaves, double time) {
        var controlled = new HashSet<UUID>();
        for (var track : leaves) {
            if (track.mute() || !(track instanceof SpeedTrack speed)) continue;
            var id = speed.targetId();
            if (id != null && drivesSpeedOf(id) && runtime.objects.get(id) instanceof FXObject target) {
                speed(target, speed.sampleSpeed(time));
                controlled.add(id);
            }
        }
        for (var id : lastSpeedControlled) {
            if (!controlled.contains(id) && drivesSpeedOf(id) && runtime.objects.get(id) instanceof FXObject target) {
                speed(target, 1f);
            }
        }
        lastSpeedControlled.clear();
        lastSpeedControlled.addAll(controlled);
    }

    /**
     * Fire every signal whose tick falls in the forward window {@code (lastSignalTick, time]}. Gated to
     * live playback by {@link #setSignalDispatch}; the monotonic window + {@link #begin} reset prevent
     * any double-fire (the {@code evaluate(0)} repeat, or a replay seek).
     */
    private void dispatchSignals(java.util.List<Track> leaves, double time, boolean live) {
        // The windows closed at a seam are the tail of the pass that just ended. Without them, a signal sitting after
        // the last evaluated tick of a repeating section would never fire, because the clock wrapped past it.
        // Drained even when signals are off (the editor), so they cannot pile up.
        var windows = clock.takeWindows();
        if (!signalDispatch()) {
            clock.signalFrom(time);
            return;
        }
        for (var window : windows) {
            fireSignals(leaves, window.from(), window.to(), window.inclusive());
        }
        if (!live || time <= clock.signalFrom()) return;
        fireSignals(leaves, clock.signalFrom(), time, true);
        clock.signalFrom(time);
        lastSignalTick = time;
    }

    /** Fire every signal in {@code (from, to]} — or {@code (from, to)} when the window excludes its end. */
    private void fireSignals(java.util.List<Track> leaves, double from, double to, boolean inclusive) {
        for (var track : leaves) {
            if (track.mute() || !(track instanceof SignalTrack signalTrack)) continue;
            var channel = signalTrack.displayName();
            for (var signal : signalTrack.signals()) {
                if (stopped) return;
                var t = signal.time();
                if (t > from && (inclusive ? t <= to : t < to)) {
                    if (effect != null) effect.onTimelineSignal(channel, signal.name(), signal.data(), t);
                    PhotonSignals.fire(effect, channel, signal.name(), signal.data(), t);
                }
            }
        }
    }

    /**
     * Drive animation-track targets' local transforms. Runs after the active/control resolution (so a
     * control restart's reset pose is overwritten by the animation for the same tick). Animation does
     * not gate active/visible, so it is a separate pass from {@link #controlledObjectIds(List)} ()}.
     */
    private void applyAnimations(double time) {
        // only FX instances' players ask; cleared in place, as the same objects are animated frame after frame
        var tracked = runtime.hasInstances();
        if (tracked) lastAnimated.values().forEach(Set::clear);
        for (var track : timeline.leafTracks(false)) {
            // SpeedTrack is an AnimationTrack subclass but drives timeScale (see applySpeed), not transform
            if (track.mute() || !(track instanceof AnimationTrack animation) || track instanceof SpeedTrack) {
                continue;
            }
            var id = animation.targetId();
            if (id != null && runtime.objects.get(id) instanceof FXObject target) {
                for (var property : animation.properties()) {
                    var key = property.type().key();
                    if (drivesProperty(id, key)) {
                        property.apply(target, time);
                        if (tracked) lastAnimated.computeIfAbsent(id, k -> new HashSet<>()).add(key);
                    }
                }
            }
        }
    }

    /**
     * Stop new work in {@code object}'s subtree and let what is already on screen finish. The gate keeps the object
     * ticking, so its particles age out and its emitters close their cycle; when nothing shows any more it is left
     * alone like any other released object.
     */
    protected void windDown(FXObject object) {
        object.windDown();
    }

    /**
     * Whether a drained object still has something worth ticking for. A leaf emitter is done when it holds no
     * particles; a parent is done when nothing under it shows. Cheap, and only consulted for draining objects.
     */
    protected boolean stillShowing(FXObject object) {
        return object.hasVisibleRemnants();
    }

    /**
     * Restart {@code object} for a control clip: the whole subtree from age 0, so a clip bound to a parent
     * (e.g. an empty) also restarts its children. An FX instance in it starts its timeline again from 0 once active.
     */
    protected void restart(FXObject object, Clip clip) {
        var seed = effect != null && clip.randomSeed() ? effect.getRandomSource().nextLong() : clip.seed();
        resetSubtree(object, seed);
    }

    protected void resetSubtree(FXObject object, long seed) {
        object.reset();
        if (effect != null) {
            object.setRandomSeed(seed);
        }
        for (var child : object.transform().children()) {
            if (child.sceneObject() instanceof FXObject childObject) {
                resetSubtree(childObject, seed);
            }
        }
    }

    /** Union of all objects referenced by activator track targets and control clip targets. */
    protected Set<UUID> controlledObjectIds(List<Track> leaves) {
        var ids = new HashSet<UUID>();
        for (var track : leaves) {
            if (track.mute()) {
                continue;
            }
            if (track instanceof ActivatorTrack activator) {
                if (activator.targetId() != null) {
                    ids.add(activator.targetId());
                }
            } else if (track instanceof ControlTrack control) {
                for (var clip : control.clips()) {
                    if (clip.targetId() != null) {
                        ids.add(clip.targetId());
                    }
                }
            }
        }
        return ids;
    }

    // ---- what this player writes; a nested player overrides these ----

    protected void gate(FXObject object, boolean tick, boolean render) {
        object.setSelfActive(tick);
        object.setSelfTimelineVisible(render);
    }

    /** An object this player stopped gating goes back to active and visible. */
    protected void release(FXObject object) {
        gate(object, true, true);
    }

    protected void speed(FXObject object, float speed) {
        object.setSelfTimeScale(speed);
    }

    protected boolean drivesSpeedOf(UUID id) {
        return true;
    }

    protected boolean drivesProperty(UUID id, String key) {
        return true;
    }

    protected boolean signalDispatch() {
        return executorAllowsEvents && dispatchSignals;
    }

    protected boolean audioDispatch() {
        return executorAllowsEvents && audioEnabled;
    }

    protected boolean editorPreview() {
        return editorPreview;
    }

    protected boolean recording() {
        return recording;
    }

    // ---- what this player drove on its last evaluation, so a nested player can give way ----

    public boolean gates(UUID id) {
        return lastControlled.contains(id);
    }

    public boolean speeds(UUID id) {
        return lastSpeedControlled.contains(id);
    }

    public boolean animates(UUID id, String key) {
        var keys = lastAnimated.get(id);
        return keys != null && keys.contains(key);
    }
}



