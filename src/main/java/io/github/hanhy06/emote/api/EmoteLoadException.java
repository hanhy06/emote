package io.github.hanhy06.emote.api;

import java.nio.file.Path;
import java.util.Objects;

/** Reports a content loading failure and its source field path, such as {@code $.nodes.root}. */
public class EmoteLoadException extends Exception {
    private final Path sourcePath;
    private final String fieldPath;

    public EmoteLoadException(Path sourcePath, String fieldPath, String message) {
        super(message);
        this.sourcePath = Objects.requireNonNull(sourcePath, "sourcePath");
        this.fieldPath = Objects.requireNonNull(fieldPath, "fieldPath");
    }

    public EmoteLoadException(Path sourcePath, String fieldPath, String message, Throwable cause) {
        super(message, cause);
        this.sourcePath = Objects.requireNonNull(sourcePath, "sourcePath");
        this.fieldPath = Objects.requireNonNull(fieldPath, "fieldPath");
    }

    public String fieldPath() {
        return this.fieldPath;
    }

    @Override
    public String getMessage() {
        return this.sourcePath + " at " + this.fieldPath + ": " + super.getMessage();
    }
}
