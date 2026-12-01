package io.github.hanhy06.emote.api;

/**
 * Server-thread lifecycle notifications, including actorless sessions; listener runtime exceptions are logged.
 * Stop is delivered to the listeners that received start, even if their registrations have since been removed.
 */
public interface EmotePlaybackListener {
    /** Called after the first frame is applied, before the session's lifecycle callbacks. */
    default void onStarted(Playback playback) {
    }

    /** Called during closing after lifecycle callbacks; display cleanup completes after this notification. */
    default void onStopped(Playback playback, PlaybackStopReason reason) {
    }
}
