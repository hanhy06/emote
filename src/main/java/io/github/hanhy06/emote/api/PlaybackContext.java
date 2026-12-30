package io.github.hanhy06.emote.api;

import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.Optional;

/**
 * Lifecycle callback view with state private to one callback binding and scope.
 * A Sequence and each entered Animation scope have separate contexts; controls still address the whole session.
 * During callback dispatch, pose and timeline access reflect that notification's view.
 */
public interface PlaybackContext extends Playback {
    /** The callback definition's unchanged payload string. */
    String getPayload();

    /** The root emote or Sequence Animation whose callback scope owns this context. */
    Identifier getScopeEmoteId();

    /** Applied playback ticks since this scope began; frozen when the scope closes. */
    long getScopeElapsedTicks();

    /** Empty until this scope closes; a Sequence Animation can close while its containing session remains active. */
    Optional<PlaybackStopReason> getCloseReason();

    /** User state initially null and cleared after this context's close callback returns or throws. */
    @Nullable Object getUserState();

    void setUserState(@Nullable Object state);
}
