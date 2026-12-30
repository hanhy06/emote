package io.github.hanhy06.emote.api;

import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/** Outcome of a playback request. */
public sealed interface PlayResult {
    /**
     * An accepted request with a pending session; playback can still fail before its first frame is applied.
     */
    record Success(Playback playback) implements PlayResult {
        public Success {
            Objects.requireNonNull(playback, "playback");
        }
    }

    record Failure(Component errorMessage) implements PlayResult {
        public Failure {
            Objects.requireNonNull(errorMessage, "errorMessage");
        }
    }

    static PlayResult failure(String errorMessage) {
        String normalizedMessage = Objects.requireNonNull(errorMessage, "errorMessage").trim();
        if (normalizedMessage.isEmpty()) {
            throw new IllegalArgumentException("errorMessage must not be blank");
        }
        return failure(Component.literal(normalizedMessage));
    }

    static PlayResult failure(Component errorMessage) {
        return new Failure(errorMessage);
    }

    default boolean isSuccess() {
        return this instanceof Success;
    }

    /** Returns the failure message, or null for a successful result. */
    default @Nullable Component errorMessage() {
        return this instanceof Failure failure ? failure.errorMessage() : null;
    }
}
