package io.github.hanhy06.emote.api;

import io.github.hanhy06.emote.api.animation.EmoteAnimation;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Tick-based outline of the phases in one emote's playback.
 *
 * @param durationTicks null when the end is unknown or playback is indefinite
 * @param loopStartTick first tick of the loop region, including the initial start delay for looping animations;
 *                      zero when playback does not loop
 * @param segments immutable ordered timeline segments
 */
public record PlaybackTimeline(
        Identifier emoteId,
        @Nullable Integer durationTicks,
        EmoteAnimation.PlaybackMode playbackMode,
        int loopStartTick,
        List<Segment> segments
) {
    public PlaybackTimeline {
        Objects.requireNonNull(emoteId, "emoteId");
        Objects.requireNonNull(playbackMode, "playbackMode");
        segments = List.copyOf(segments);
    }

    /** Kind of playback activity represented by a segment. */
    public enum Phase {
        START_DELAY,
        ANIMATION,
        TRANSITION,
        WAIT,
        EMPTY,
        LOOP_DELAY,
        HOLD
    }

    /**
     * A phase and its optional tick bounds in the playback timeline.
     *
     * @param segmentIndex zero-based index in the timeline
     * @param stepIndex zero-based sequence step index, or null for standalone playback
     * @param repeatIndex zero-based sequence repeat index, or null when not applicable
     * @param startTick inclusive start tick, or null when the start is not fixed
     * @param endTick exclusive end boundary, or null when the end is not fixed;
     *                the terminal animation tick may still be seekable
     */
    public record Segment(
            int segmentIndex,
            @Nullable Integer stepIndex,
            @Nullable Integer repeatIndex,
            Phase phase,
            @Nullable Integer startTick,
            @Nullable Integer endTick,
            @Nullable Identifier animationId
    ) {
        public Segment {
            Objects.requireNonNull(phase, "phase");
            if (segmentIndex < 0 || (startTick != null && startTick < 0) || (startTick != null && endTick != null && endTick < startTick)) {
                throw new IllegalArgumentException("Invalid timeline segment range");
            }
        }
    }
}
