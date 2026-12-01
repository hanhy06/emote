package io.github.hanhy06.emote.api;

/**
 * Removal handle for one listener registration.
 * Playback listeners already notified of a session's start still receive its stop notification after removal.
 */
public interface ListenerRegistration {
    /** Removes the listener once; returns false on subsequent calls. */
    boolean unregister();
}
