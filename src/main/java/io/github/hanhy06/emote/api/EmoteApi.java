package io.github.hanhy06.emote.api;

import io.github.hanhy06.emote.api.animation.EmoteAnimation;
import io.github.hanhy06.emote.api.sequence.EmoteSequence;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Entry point for registering emotes and controlling server playback after Emote initializes.
 * Playback control, playback lookup and emote registration/removal require the running server's thread.
 * Catalog lookup and callback/listener registration can also be used during mod initialization.
 */
public abstract class EmoteApi {
    /** Initialized by Emote; use {@link #getInstance()} to reject access before initialization. */
    public static volatile EmoteApi INSTANCE;

    protected EmoteApi() {
        synchronized (EmoteApi.class) {
            if (INSTANCE != null) {
                throw new IllegalStateException("The emote API is already initialized.");
            }
            INSTANCE = this;
        }
    }

    /**
     * @throws IllegalStateException if Emote has not initialized yet
     */
    public static EmoteApi getInstance() {
        EmoteApi currentInstance = INSTANCE;
        if (currentInstance == null) {
            throw new IllegalStateException("The emote API is not initialized.");
        }
        return currentInstance;
    }

    /**
     * Requests player playback following the actor's position and yaw, replacing any current player session on success.
     * API requests bypass standalone, disabled-ID, permission and cooldown policy, but still run cancellable play listeners.
     * Success returns a pending session; its first frame is applied on a server tick and can still fail to start.
     */
    public abstract PlayResult play(ServerPlayer player, Identifier emoteId);

    /** Requests the same player playback with an explicit root placement; player behavior and stop conditions still apply. */
    public abstract PlayResult play(ServerPlayer player, Identifier emoteId, PlaybackPlacement placement);

    /**
     * Requests actorless playback at a world position and yaw in degrees, without firing a player play-request event.
     * Requires ready default skins and no player-sourced commands; success returns a pending session.
     */
    public abstract PlayResult play(ServerLevel world, Identifier emoteId, Vec3 position, float yaw);

    /** Begins stopping the player's active session with {@link PlaybackStopReason#MANUAL}; returns whether one was stopped. */
    public abstract boolean stop(ServerPlayer player);

    /**
     * Registers an Animation until removed or the server stops; runtime registrations survive content reloads.
     *
     * @throws EmoteLoadException if the Animation cannot be prepared
     * @throws IllegalArgumentException if the identifier is already registered or loaded from a file
     * @throws IllegalStateException if the runtime registry is full
     */
    public abstract Registration register(EmoteAnimation animation) throws EmoteLoadException;

    /**
     * Registers a Sequence with already available, compatible Animations, for the same lifetime as an Animation registration.
     * A later content change can invalidate and remove the Sequence if its dependencies become unavailable or incompatible.
     *
     * @throws EmoteLoadException if the Sequence or its Animation references cannot be prepared
     * @throws IllegalArgumentException if the identifier is already registered or loaded from a file
     * @throws IllegalStateException if the runtime registry is full
     */
    public abstract Registration register(EmoteSequence sequence) throws EmoteLoadException;

    /** Returns the current catalog entry, or empty when the identifier is unavailable. */
    public abstract Optional<EmoteInfo> get(Identifier emoteId);

    /** Returns an unmodifiable list of current catalog entries, ordered by identifier. */
    public abstract List<EmoteInfo> getAll();

    /** Returns the player's pending or running session, or empty when none is active. */
    public abstract Optional<Playback> getPlayback(ServerPlayer player);

    /** Looks up any pending or running session, including actorless playback; closing sessions are no longer listed. */
    public abstract Optional<Playback> getPlayback(UUID sessionId);

    /**
     * Registers named lifecycle callbacks; duplicate names throw {@link IllegalArgumentException}.
     * Bindings are captured when playback is requested, so unregistering only affects future requests.
     */
    public abstract Registration registerCallbacks(Identifier name, EmoteCallbacks callbacks);

    /** Registers a server-thread listener for player play requests; listeners run in registration order until cancelled. */
    public abstract ListenerRegistration addPlayListener(EmotePlayListener listener);

    /** Registers server-thread start/stop notifications for player and actorless sessions. */
    public abstract ListenerRegistration addPlaybackListener(EmotePlaybackListener listener);
}
