package io.github.hanhy06.emote.api;

import java.util.Objects;

/** Player-facing behavior and interruption rules for an emote. */
public record EmotePlayerBehavior(boolean hidden, boolean autoThirdPerson, StopConditions stopConditions) {
    public EmotePlayerBehavior {
        Objects.requireNonNull(stopConditions, "stopConditions");
    }

    public static EmotePlayerBehavior createDefault() {
        return new EmotePlayerBehavior(true, true, StopConditions.createDefault());
    }

    /**
     * Conditions that can interrupt player-bound playback.
     *
     * @param movementDistance horizontal distance threshold in blocks; zero disables movement interruption,
     *                         and playback stops only when the distance exceeds a positive threshold
     */
    public record StopConditions(
            double movementDistance,
            boolean jump,
            boolean submerge,
            boolean ride,
            boolean damage,
            boolean attack,
            boolean gameModeChange
    ) {
        public StopConditions {
            if (!Double.isFinite(movementDistance) || movementDistance < 0.0D) {
                throw new IllegalArgumentException("movement distance must be a finite non-negative number");
            }
        }

        public static StopConditions createDefault() {
            return new StopConditions(0.1D, true, true, true, true, true, true);
        }
    }
}
