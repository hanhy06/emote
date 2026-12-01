package io.github.hanhy06.emote.api;

import net.minecraft.resources.Identifier;

/**
 * Handle for one runtime emote or named callback registration.
 * Removing an emote requires the server thread and stops its sessions, including invalidated dependent Sequences.
 * Removing callbacks prevents future bindings while existing sessions retain theirs.
 */
public interface Registration {
    Identifier getId();

    /** Whether this specific registration is still installed under its identifier. */
    boolean isRegistered();

    /** Removes this registration once; returns false if it has already been removed or invalidated. */
    boolean unregister();
}
