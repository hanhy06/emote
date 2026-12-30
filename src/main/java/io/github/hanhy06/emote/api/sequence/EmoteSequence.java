package io.github.hanhy06.emote.api.sequence;

import io.github.hanhy06.emote.api.EmoteCallback;
import io.github.hanhy06.emote.api.EmoteMetadata;
import io.github.hanhy06.emote.api.EmotePlayerBehavior;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Ordered Animation choices and waits; referenced Animations are resolved and checked when the Sequence is registered.
 * Choices for every repetition are selected when a playback session is created.
 */
public record EmoteSequence(
        Identifier id,
        EmoteMetadata metadata,
        Settings settings,
        List<Step> steps,
        List<EmoteCallback> callbacks
) {
    /** Choice targets that continue, end repetitions of the current step, or clear the pose until playback is moved. */
    public enum Control {
        CONTINUE(Identifier.parse("emote:continue")),
        BREAK(Identifier.parse("emote:break")),
        EMPTY(Identifier.parse("emote:empty"));

        private final Identifier id;

        Control(Identifier id) {
            this.id = id;
        }

        public Identifier id() {
            return this.id;
        }

        public static @Nullable Control fromId(Identifier id) {
            for (Control control : values()) {
                if (control.id.equals(id)) {
                    return control;
                }
            }
            return null;
        }
    }

    public EmoteSequence(Identifier id, EmoteMetadata metadata, Settings settings, List<Step> steps) {
        this(id, metadata, settings, steps, List.of());
    }

    public EmoteSequence {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(settings, "settings");
        steps = List.copyOf(steps);
        callbacks = List.copyOf(callbacks);
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("sequence steps must not be empty");
        }
    }

    /** Direct playback, cooldown in game ticks and player behavior. */
    public record Settings(boolean standalone, int cooldownTicks, EmotePlayerBehavior playerBehavior) {
        public Settings(int cooldownTicks, EmotePlayerBehavior playerBehavior) {
            this(true, cooldownTicks, playerBehavior);
        }

        public Settings {
            if (cooldownTicks < 0) {
                throw new IllegalArgumentException("cooldown must not be negative");
            }
            Objects.requireNonNull(playerBehavior, "playerBehavior");
        }
    }

    public sealed interface Step permits AnimationStep, WaitStep {
    }

    /**
     * Selects a choice for each of {@code repeat} repetitions; transitions between Animation poses use game ticks.
     * Choices must have unique targets and either all zero chances or positive chances totaling 100.
     */
    public record AnimationStep(List<Choice> choices, int repeat, int transitionTicks) implements Step {
        public AnimationStep {
            choices = List.copyOf(choices);
            if (choices.isEmpty()) {
                throw new IllegalArgumentException("sequence choices must not be empty");
            }
            if (choices.stream().map(Choice::targetId).distinct().count() != choices.size()) {
                throw new IllegalArgumentException("sequence choices must not contain duplicate targets");
            }
            boolean weighted = choices.getFirst().chance() > 0;
            if (choices.stream().anyMatch(choice -> (choice.chance() > 0) != weighted)) {
                throw new IllegalArgumentException("sequence choices must use either equal or explicit chances");
            }
            if (weighted && choices.stream().mapToInt(Choice::chance).sum() != 100) {
                throw new IllegalArgumentException("sequence choice chances must total 100");
            }
            if (repeat < 1) {
                throw new IllegalArgumentException("sequence repeat must be at least 1");
            }
            if (transitionTicks < 0) {
                throw new IllegalArgumentException("sequence transition ticks must not be negative");
            }
        }

        public AnimationStep(List<Choice> choices, int repeat) {
            this(choices, repeat, 0);
        }

        public AnimationStep(Identifier targetId, int repeat) {
            this(List.of(new Choice(Objects.requireNonNull(targetId, "targetId"), 0)), repeat, 0);
        }

        public AnimationStep(Identifier targetId, int repeat, int transitionTicks) {
            this(List.of(new Choice(Objects.requireNonNull(targetId, "targetId"), 0)), repeat, transitionTicks);
        }

        public AnimationStep(Collection<Identifier> targetIds, int repeat) {
            this(targetIds.stream().map(targetId -> new Choice(targetId, 0)).toList(), repeat, 0);
        }

        public List<Identifier> targetIds() {
            return this.choices.stream().map(Choice::targetId).toList();
        }
    }

    /** Holds the current pose for a positive number of game ticks. */
    public record WaitStep(int ticks) implements Step {
        public WaitStep {
            if (ticks < 1) {
                throw new IllegalArgumentException("sequence wait must be at least 1 tick");
            }
        }
    }

    /** Targets an Animation or control identifier; zero chance selects equal weighting for the whole step. */
    public record Choice(Identifier targetId, int chance) {
        public Choice {
            Objects.requireNonNull(targetId, "targetId");
            if (chance < 0 || chance > 100) {
                throw new IllegalArgumentException("sequence choice chance must be between 0 and 100");
            }
        }
    }
}
