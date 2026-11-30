package io.github.hanhy06.emote.api;

/**
 * Server-thread callbacks resolved by name when a session is requested.
 * Each definition has its own {@link PlaybackContext}; Sequence root and Animation segment scopes are separate.
 * State stored in a context is released after its close callback.
 */
public interface EmoteCallbacks {
    /** Called once when this callback scope starts, after the frame is applied. */
    default void onStart(PlaybackContext context) {}

    /** Called as the scope advances after start; inspect the context for elapsed and Animation ticks. */
    default void onTick(PlaybackContext context) {}

    default void onLoop(PlaybackContext context) {}

    /** Called only for a scope whose start callback was entered; the scope's close reason is available in the context. */
    default void onClose(PlaybackContext context) {}
}
