package io.github.hanhy06.emote.playback;

import io.github.hanhy06.emote.EmoteMod;
import io.github.hanhy06.emote.api.PlaybackPlacement;
import io.github.hanhy06.emote.api.PlaybackStopReason;
import io.github.hanhy06.emote.config.Config;
import io.github.hanhy06.emote.config.ConfigListener;
import io.github.hanhy06.emote.content.PreparedAnimation;
import io.github.hanhy06.emote.content.PreparedEmote;
import io.github.hanhy06.emote.network.VirtualDisplaySender;
import io.github.hanhy06.emote.playback.molang.MolangQuerySource;
import io.github.hanhy06.emote.playback.stress.PlaybackStressTest;
import io.github.hanhy06.emote.skin.model.PlayerSkinRegion;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Manages playback sessions, frame calculation and deferred session cleanup.
 *
 * <p>Call this engine on the server thread. {@link #beginTick()} prepares frame inputs and submits
 * calculation to a dedicated worker. {@link #tick()} waits for that calculation, applies its results
 * and dispatches events on the server thread.
 */
public final class PlaybackEngine implements ConfigListener {
    private final Map<UUID, PlaybackSession> activePlaybacks = new HashMap<>();
    private final List<PlaybackSession> closingPlaybacks = new ArrayList<>();
    private final CallbackRegistry callbackRegistry = new CallbackRegistry();
    private final VirtualDisplayTracker displays = new VirtualDisplayTracker();
    private int activeDisplayEntities;
    private int activeMarkerDisplays;
    private int maxActiveDisplayEntities = Config.DEFAULT_MAX_ACTIVE_DISPLAY_ENTITIES;
    private boolean countMarkerDisplays = Config.DEFAULT_COUNT_MARKER_DISPLAYS;
    private PlaybackStressTest stressTest;
    private ExecutorService playbackExecutor;
    private List<PlaybackSession> framePlaybacks = List.of();
    private @Nullable Future<?> frameTask;
    private Lifecycle stateListener = Lifecycle.NONE;
    private boolean stopping;

    public CallbackRegistry callbackRegistry() {
        return this.callbackRegistry;
    }

    public void startWorker(MinecraftServer server) {
        VirtualDisplaySender.INSTANCE.start(server);
        this.stopping = false;
        this.playbackExecutor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("Emote playback worker").factory());
        this.stressTest = new PlaybackStressTest(this.displays);
    }

    /**
     * Finishes pending work and cleanup before shutting down the worker.
     * Call {@link #stopAll(PlaybackStopReason)} first to queue cleanup for active sessions.
     */
    public void stopWorker() {
        this.stopping = true;
        try {
            try {
                awaitFrames();
            } catch (RuntimeException exception) {
                EmoteMod.LOGGER.warn("Failed to finish emote frames during shutdown", exception);
            }
            for (PlaybackSession session : this.framePlaybacks) {
                session.discardFrame();
            }
            this.framePlaybacks = List.of();
            this.stressTest.stop();
            this.stressTest.discardFrames();
            finishClosings();
            sendDisplayPackets();
        } finally {
            this.playbackExecutor.close();
            VirtualDisplaySender.INSTANCE.stop();
        }
    }

    public void setStateListener(Lifecycle listener) {
        this.stateListener = Objects.requireNonNull(listener, "listener");
    }

    @Override
    public void onConfigReload(Config config) {
        this.maxActiveDisplayEntities = config.maxActiveDisplayEntities();
        this.countMarkerDisplays = config.countMarkerDisplays();
    }

    /**
     * Registers a pending session. Its first frame is processed by the tick cycle.
     * A replacement is stopped only after the new scene and callbacks are ready.
     *
     * @param replacedSession the active session to replace, or {@code null} to start independently
     * @return the registered session, or the reason playback could not start
     */
    public StartResult start(Request request, @Nullable PlaybackSession replacedSession) {
        if (this.stopping) {
            return new StartResult.Failure(FailureReason.START_REJECTED, "The server is stopping.");
        }

        PreparedEmote emote = request.emote();
        if (replacedSession != null && !contains(replacedSession)) {
            return new StartResult.Failure(FailureReason.START_REJECTED, "The playback being replaced is no longer active.");
        }

        int projected = countedDisplayEntityCount() + countedDisplays(emote.displayEntityCount(), request.markerPlayback());
        if (replacedSession != null) {
            projected -= countedDisplays(replacedSession.scene().displayEntityCount(), replacedSession.markerPlayback());
        }
        if (this.maxActiveDisplayEntities > 0 && projected > this.maxActiveDisplayEntities) {
            return new StartResult.Failure(FailureReason.DISPLAY_LIMIT, "Too many emotes are active right now. Try again shortly.");
        }

        PlaybackScene scene = null;
        PlaybackSession session = null;
        try {
            EmotePlayback playback = new EmotePlayback(emote, request.queries());
            List<CallbackRegistry.Binding> bindings = this.callbackRegistry.resolve(emote.callbacks());
            Map<PreparedAnimation, List<CallbackRegistry.Binding>> animationBindings = new HashMap<>();
            for (PreparedAnimation animation : playback.selectedAnimations()) {
                animationBindings.put(animation, this.callbackRegistry.resolve(animation.callbacks()));
            }

            scene = PlaybackScene.create(request.level(), request.root(), emote, this.displays);
            playback.bindEvents(new EventCommandExecutor(request.level(), request.commandSource(), scene));
            if (request.skin() != null) {
                scene.setSkins(request.skin());
            }

            session = new PlaybackSession(
                    this,
                    UUID.randomUUID(),
                    request.level().dimension(),
                    scene,
                    playback,
                    request.actors(),
                    request.placementMode(),
                    request.lifecycle(),
                    request.markerPlayback()
            );
            session.bindCallbacks(bindings, animationBindings);
            if (replacedSession != null) {
                stop(replacedSession, PlaybackStopReason.REPLACED);
            }
            register(session);
            return new StartResult.Success(session);
        } catch (RuntimeException exception) {
            EmoteMod.LOGGER.warn("Failed to register emote {}", emote.id(), exception);
            if (session != null && contains(session)) {
                stop(session, PlaybackStopReason.ERROR);
            } else if (scene != null) {
                scene.close();
            }
            return new StartResult.Failure(FailureReason.START_REJECTED, "Something went wrong while starting the emote.");
        }
    }

    private void register(PlaybackSession session) {
        if (this.activePlaybacks.putIfAbsent(session.sessionId(), session) != null) {
            throw new IllegalStateException("Playback session is already registered: " + session.sessionId());
        }
        int displays = session.scene().displayEntityCount();
        this.activeDisplayEntities += displays;
        if (session.markerPlayback()) {
            this.activeMarkerDisplays += displays;
        }
        session.registered(this.stateListener);
    }

    public @Nullable PlaybackSession findSession(UUID sessionId) {
        return this.activePlaybacks.get(sessionId);
    }

    public boolean contains(PlaybackSession session) {
        return findSession(session.sessionId()) == session;
    }

    /**
     * Prepares frame inputs at the start of the server tick and submits calculation to the worker.
     *
     * @throws IllegalStateException if the previous tick has not finished
     */
    public void beginTick() {
        if (this.frameTask != null || !this.framePlaybacks.isEmpty()) {
            throw new IllegalStateException("Previous emote tick has not finished");
        }

        List<PlaybackSession> frames = new ArrayList<>();
        boolean hasStressFrames = this.stressTest.prepareTick();
        for (PlaybackSession session : List.copyOf(this.activePlaybacks.values())) {
            if (!contains(session)) {
                continue;
            }
            if (session.prepareFrame(EmoteMod.SERVER.getTickCount(), EmoteMod.SERVER.overworld().getGameTime())) {
                frames.add(session);
            }
        }
        this.framePlaybacks = List.copyOf(frames);
        if (!frames.isEmpty() || hasStressFrames) {
            try {
                this.frameTask = this.playbackExecutor.submit(() -> {
                    for (PlaybackSession session : frames) {
                        session.calculateFrame();
                    }
                    this.stressTest.calculateFrames();
                });
            } catch (RuntimeException exception) {
                for (PlaybackSession session : frames) {
                    session.failFrame(exception);
                }
                this.stressTest.failFrames(exception);
            }
        }
    }

    private void awaitFrames() {
        Future<?> task = this.frameTask;
        if (task == null) {
            return;
        }
        this.frameTask = null;
        awaitWorker(task);
    }

    private static void awaitWorker(Future<?> task) {
        // Finish the worker task before cleanup, even if interrupted; restore the interrupt flag below.
        boolean interrupted = Thread.interrupted();
        try {
            while (true) {
                try {
                    task.get();
                    break;
                } catch (InterruptedException exception) {
                    interrupted = true;
                } catch (ExecutionException exception) {
                    throw new IllegalStateException("Emote worker task failed", exception.getCause());
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (interrupted) {
            throw new IllegalStateException("Interrupted while waiting for the emote worker");
        }
    }

    /**
     * Waits for calculation at the end of the server tick, then applies all frames before dispatching events.
     * Completes queued closures before and after event dispatch, then sends display packets.
     */
    public void tick() {
        long endTickStartedNanos = System.nanoTime();
        try {
            awaitFrames();
        } catch (RuntimeException exception) {
            for (PlaybackSession session : this.framePlaybacks) {
                session.failFrame(exception);
            }
            this.stressTest.failFrames(exception);
        }
        for (PlaybackSession session : this.framePlaybacks) {
            session.applyFrame();
        }
        this.stressTest.applyFrames();
        finishClosings();
        for (PlaybackSession session : this.framePlaybacks) {
            session.dispatchFrame();
        }
        this.framePlaybacks = List.of();
        finishClosings();
        this.stressTest.tick(endTickStartedNanos);
        sendDisplayPackets();
    }

    private void sendDisplayPackets() {
        Runnable packets = this.displays.capture();
        // Submit before the next server tick can send a chunk or dimension change on the same connection.
        if (packets != null) {
            awaitWorker(this.playbackExecutor.submit(packets));
        }
    }

    public void displayViewerChangedWorld(ServerPlayer viewer) {
        this.displays.viewerChangedWorld(viewer.connection);
    }

    /**
     * Removes a session from the active set and notifies closing immediately.
     * Callbacks and scene cleanup are deferred until pending frame calculation finishes.
     *
     * @return the session whose closing began, or {@code null} if it could not be stopped
     */
    public @Nullable PlaybackSession stop(PlaybackSession session, PlaybackStopReason reason) {
        if (!contains(session) || !session.beginClose(reason)) {
            return null;
        }
        this.activePlaybacks.remove(session.sessionId());
        int displays = session.scene().displayEntityCount();
        this.activeDisplayEntities -= displays;
        if (session.markerPlayback()) {
            this.activeMarkerDisplays -= displays;
        }
        this.closingPlaybacks.add(session);
        session.notifyClosing();
        return session;
    }

    private void finishClosings() {
        while (!this.closingPlaybacks.isEmpty()) {
            List<PlaybackSession> closing = List.copyOf(this.closingPlaybacks);
            this.closingPlaybacks.clear();
            for (PlaybackSession session : closing) {
                session.finishClose();
            }
        }
    }

    public void stopAll(PlaybackStopReason reason) {
        this.stressTest.stop();
        for (PlaybackSession session : List.copyOf(this.activePlaybacks.values())) {
            stop(session, reason);
        }
    }

    public void stopById(String id) {
        stopById(id, PlaybackStopReason.EMOTE_REMOVED);
    }

    public void stopById(String id, PlaybackStopReason reason) {
        this.stressTest.stopById(id);
        for (PlaybackSession session : List.copyOf(this.activePlaybacks.values())) {
            if (session.emoteId().equals(id)) {
                stop(session, reason);
            }
        }
    }

    /**
     * Returns the display count used for admission checks, including stress-test displays.
     * Marker displays are included only when enabled by configuration.
     */
    public int countedDisplayEntityCount() {
        int nonMarkerDisplays = this.activeDisplayEntities - this.activeMarkerDisplays;
        return this.stressTest.displayEntityCount() + nonMarkerDisplays + countedDisplays(this.activeMarkerDisplays, true);
    }

    private int countedDisplays(int displays, boolean markerPlayback) {
        return markerPlayback && !this.countMarkerDisplays ? 0 : displays;
    }

    public int activeSessionCount() {
        return this.activePlaybacks.size();
    }

    public PlaybackStressTest stressTest() {
        return this.stressTest;
    }

    /**
     * Receives session lifecycle notifications on the server thread and supplies actor placement.
     */
    public interface Lifecycle {
        Lifecycle NONE = new Lifecycle() {};

        default void onRegistered(PlaybackSession session) {
        }

        default void onStarted(PlaybackSession session) {
        }

        /**
         * Returns a stop reason before frame preparation, or {@code null} to continue.
         */
        default @Nullable PlaybackStopReason beforeTick(PlaybackSession session) {
            return null;
        }

        /**
         * Returns the root transform for actor-following playback, or {@code null} if unavailable.
         */
        default @Nullable RootTransform resolveActorPlacement(PlaybackSession session) {
            return null;
        }

        default float rotationDeadzone(PlaybackSession session) {
            return session.playback().rotationDeadzone();
        }

        default void onFrameApplied(PlaybackSession session) {
        }

        default void onClosing(PlaybackSession session) {
        }

        /**
         * Called during deferred cleanup, after close callbacks and before the scene is removed.
         */
        default void onStopped(PlaybackSession session, PlaybackStopReason reason) {
        }
    }

    public record Request(
            ServerLevel level,
            RootTransform root,
            PreparedEmote emote,
            Map<String, Entity> actors,
            MolangQuerySource queries,
            @Nullable CommandSourceStack commandSource,
            @Nullable Map<String, Map<PlayerSkinRegion, String>> skin,
            Lifecycle lifecycle,
            PlaybackPlacement.Mode placementMode,
            boolean markerPlayback
    ) {
        public Request {
            Objects.requireNonNull(level, "level");
            Objects.requireNonNull(root, "root");
            Objects.requireNonNull(emote, "emote");
            actors = Map.copyOf(actors);
            Objects.requireNonNull(queries, "queries");
            Objects.requireNonNull(lifecycle, "lifecycle");
            Objects.requireNonNull(placementMode, "placementMode");
        }
    }

    public sealed interface StartResult {
        record Success(PlaybackSession session) implements StartResult {}

        record Failure(FailureReason reason, String message) implements StartResult {}
    }

    public enum FailureReason {
        DISPLAY_LIMIT,
        START_REJECTED
    }
}
