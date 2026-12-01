package io.github.hanhy06.emote.api;

import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Identifies the current segment and local tick within a playback timeline.
 * @param segmentIndex zero-based index into the timeline's segments
 * @param stepIndex zero-based sequence step index, or null for a standalone animation
 * @param repeatIndex zero-based repetition within an Animation step, or null when not applicable
 * @param segmentTick ticks elapsed in the current timeline segment, independent of any animation clock
 * @param animationTick clip tick, or null outside the {@link PlaybackTimeline.Phase#ANIMATION} phase
 */
public record PlaybackCursor(int segmentIndex, @Nullable Integer stepIndex, @Nullable Integer repeatIndex,
                               PlaybackTimeline.Phase phase, int segmentTick,
                               @Nullable Identifier animationId, @Nullable Integer animationTick) {
    public PlaybackCursor {
        Objects.requireNonNull(phase, "phase");
    }
}
