package io.github.hanhy06.emote.api;

import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * Point-in-time playback status for API consumers.
 *
 * @param playerUuid null when the playback has no player actor
 * @param elapsedTicks ticks elapsed since this playback session started
 * @param timelineTick current timeline tick, null before the first playback pose is available
 * @param cursor current segment cursor, null before the first playback pose is available
 */
public record PlaybackInfo(
        UUID sessionId,
        @Nullable UUID playerUuid,
        Identifier emoteId,
        PlaybackState state,
        long elapsedTicks,
        @Nullable Integer timelineTick,
        @Nullable PlaybackCursor cursor,
        PlaybackPlacement placement
) {
    public PlaybackInfo {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(emoteId, "emoteId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(placement, "placement");
    }
}
