package io.github.hanhy06.emote.api;

import io.github.hanhy06.emote.api.animation.EmoteAnimation;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Describes an emote available through the public API.
 *
 * @param durationTicks null when the duration cannot be determined as a fixed number of ticks
 * @param cooldownTicks cooldown duration in game ticks
 */
public record EmoteInfo(
        Identifier id,
        Kind kind,
        boolean standalone,
        EmoteMetadata metadata,
        EmotePlayerBehavior playerBehavior,
        @Nullable Integer durationTicks,
        int cooldownTicks,
        EmoteAnimation.PlaybackMode playbackMode
) {
    public enum Kind { ANIMATION, SEQUENCE }

    public EmoteInfo {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(playerBehavior, "playerBehavior");
        Objects.requireNonNull(playbackMode, "playbackMode");
    }

    public String name() {
        return this.metadata.name();
    }

    public String description() {
        return this.metadata.description();
    }
}
