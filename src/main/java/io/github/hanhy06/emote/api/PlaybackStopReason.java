package io.github.hanhy06.emote.api;

/** Reason a playback session is closing. */
public enum PlaybackStopReason {
    MANUAL,
    REPLACED,
    FINISHED,
    MOVED,
    JUMPED,
    SUBMERGED,
    MOUNTED,
    DAMAGED,
    ATTACKED,
    GAME_MODE_CHANGED,
    DISCONNECTED,
    PLAYER_UNAVAILABLE,
    ENTITY_UNAVAILABLE,
    EMOTE_REMOVED,
    RELOAD,
    SERVER_STOPPING,
    ERROR
}
