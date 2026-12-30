package io.github.hanhy06.emote.playback;

import io.github.hanhy06.emote.api.PlaybackStopReason;
import net.minecraft.server.level.ServerPlayer;

/**
 * Receives player playback lifecycle notifications.
 * Listeners not reached during start receive cancellation instead of a stop notification.
 */
public interface PlaybackStateListener {
    default void onRegistered(ServerPlayer player, PlaybackSession session, PlayerPlaybackState playerState) {
    }

    void onStarted(ServerPlayer player, PlaybackSession session, PlayerPlaybackState playerState);

    void onStopped(
            ServerPlayer player,
            PlaybackSession session,
            PlayerPlaybackState playerState,
            PlaybackStopReason reason
    );

    default void onCancelled(
            ServerPlayer player,
            PlaybackSession session,
            PlayerPlaybackState playerState,
            PlaybackStopReason reason
    ) {
    }
}
