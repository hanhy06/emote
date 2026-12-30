package io.github.hanhy06.emote.playback;

import com.mojang.math.Transformation;
import io.github.hanhy06.emote.api.PlaybackCursor;
import io.github.hanhy06.emote.api.PlaybackStopReason;
import io.github.hanhy06.emote.api.PlaybackTimeline;
import io.github.hanhy06.emote.api.animation.EmoteAnimation;
import io.github.hanhy06.emote.api.sequence.EmoteSequence;
import io.github.hanhy06.emote.content.PreparedAnimation;
import io.github.hanhy06.emote.content.PreparedEmote;
import io.github.hanhy06.emote.content.PreparedSequence;
import io.github.hanhy06.emote.content.PreparedSequence.AnimationChoice;
import io.github.hanhy06.emote.content.PreparedSequence.AnimationStep;
import io.github.hanhy06.emote.content.PreparedSequence.Choice;
import io.github.hanhy06.emote.content.PreparedSequence.ControlChoice;
import io.github.hanhy06.emote.content.PreparedSequence.Step;
import io.github.hanhy06.emote.content.PreparedSequence.WaitStep;
import io.github.hanhy06.emote.molang.MolangEngine;
import io.github.hanhy06.emote.playback.molang.MolangQuerySource;
import io.github.hanhy06.emote.util.WeightedChoiceSelector;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * Advances an animation or sequence and collects pose changes and events into a frame.
 * Timeline ticks include delays and transitions; animation ticks follow the active clip's clock.
 */
public final class EmotePlayback {
    private static final int MAX_LOOP_BOUNDARIES_PER_FRAME = 128;

    private final EmoteAnimation model;
    private final PreparedEmote emote;
    private final List<SelectedStep> selectedSteps;
    private final List<PlaybackTimeline.Segment> sequenceSegments;
    private final MolangQuerySource querySource;
    private final MolangEngine.Session molangSession;
    private final AnimationEvaluator evaluator;
    private final AppliedState appliedState;
    private final Map<Integer, Integer> segmentLengths = new HashMap<>();
    private final Map<Integer, Integer> segmentStarts = new HashMap<>();

    private @Nullable PlaybackTimeline cachedTimeline;
    private @Nullable Integer cachedLoopDelay;
    private PoseTarget target;
    private @Nullable Frame preparingFrame;
    private @Nullable Frame pendingFrame;
    private @Nullable PoseView notificationView;
    private @Nullable PoseView appliedPose;
    private @Nullable EmoteAnimation eventAnimation;
    private @Nullable PoseView eventPose;
    private int animationTick;
    private int timelineTick;
    private int animationStartTick;
    private @Nullable Integer animationEndTick;
    private long lifetimeTicks;
    private long cycleTick;
    private int startDelayTicks;
    private int remainingDelayTicks;
    private int loopDelayTicks;
    private int loopOverflow;
    private int deltaTicks;
    private int frameBoundaries;
    private boolean pendingUpdate;
    private int loopCount;
    private EmotePlayback child;
    private SelectedAnimationStep childSelection;
    private int sequenceSegment;
    private int segmentTick;
    private boolean childCallbacksStarted;
    private boolean sequenceCycle;
    private PlaybackPhase phase = PlaybackPhase.NOT_STARTED;
    private EventExecutor eventExecutor;
    private boolean eventsStarted;
    private boolean animationEventsActive;
    private boolean eventsStopped;
    private LifecycleListener lifecycleListener = new LifecycleListener() {};
    private PlaybackCursor stoppedCursor;
    private Map<String, Supplier<Matrix4fc>> transitionStartTransforms = new HashMap<>();

    public EmotePlayback(PreparedEmote emote) {
        this(emote, MolangQuerySource.EMPTY, RandomGenerator.getDefault());
    }

    public EmotePlayback(PreparedEmote emote, MolangQuerySource querySource) {
        this(emote, querySource, RandomGenerator.getDefault());
    }

    public EmotePlayback(PreparedEmote emote, MolangQuerySource querySource, RandomGenerator random) {
        this(emote, querySource, random, MolangEngine.INSTANCE.createSession(), new AppliedState());
    }

    private EmotePlayback(
            PreparedEmote emote,
            MolangQuerySource querySource,
            RandomGenerator random,
            MolangEngine.Session molangSession,
            AppliedState appliedState
    ) {
        this.emote = Objects.requireNonNull(emote, "emote");
        this.querySource = Objects.requireNonNull(querySource, "querySource");
        this.molangSession = molangSession;
        this.appliedState = appliedState;
        this.model = emote instanceof PreparedAnimation animation ? animation.model() : null;
        this.evaluator = emote instanceof PreparedAnimation animation ? new AnimationEvaluator(animation, querySource) : null;
        this.selectedSteps = emote instanceof PreparedSequence sequence ? List.copyOf(selectSteps(sequence.steps(), random)) : List.of();
        this.sequenceSegments = emote instanceof PreparedSequence ? sequenceSegments(this.selectedSteps) : List.of();
    }

    public PreparedEmote emote() {
        return this.emote;
    }

    public List<PreparedAnimation> selectedAnimations() {
        return this.selectedSteps.stream()
                .filter(SelectedAnimationStep.class::isInstance)
                .map(SelectedAnimationStep.class::cast)
                .map(SelectedAnimationStep::animation)
                .distinct()
                .toList();
    }

    public Frame prepareStart(PoseTarget target) {
        if (this.phase != PlaybackPhase.NOT_STARTED) {
            throw new IllegalStateException("Timeline already started");
        }
        this.target = Objects.requireNonNull(target, "target");
        return prepare(() -> {
            start();
            startEvents();
            return AdvanceResult.CONTINUE;
        });
    }

    public Frame prepareStartSynchronized(PoseTarget target, long serverTick) {
        if (this.emote.playbackMode() != EmoteAnimation.PlaybackMode.SERVER_SYNC) {
            throw new IllegalStateException("Timeline is not server synchronized");
        }
        return prepareStartAtCyclePhase(target, serverTick);
    }

    public Frame prepareStartAtCyclePhase(PoseTarget target, long cycleTick) {
        if (this.phase != PlaybackPhase.NOT_STARTED) {
            throw new IllegalStateException("Timeline already started");
        }
        this.target = Objects.requireNonNull(target, "target");
        return prepare(() -> {
            startAtCyclePhaseUnchecked(cycleTick);
            startEvents();
            return AdvanceResult.CONTINUE;
        });
    }

    public Frame prepareAdvance() {
        return prepareAdvance(1);
    }

    public Frame prepareAdvance(int elapsedTicks) {
        return prepare(() -> advance(elapsedTicks, true));
    }

    public Frame prepareSeekTimeline(int timelineTick) {
        return prepare(() -> {
            seekTimeline(timelineTick);
            return AdvanceResult.CONTINUE;
        });
    }

    public Frame prepareSeekAnimation(int animationTick) {
        return prepare(() -> {
            seekAnimation(animationTick);
            return AdvanceResult.CONTINUE;
        });
    }

    public Frame prepareSeekStep(int stepIndex, int repeatIndex, int animationTick) {
        return prepare(() -> {
            seekStep(stepIndex, repeatIndex, animationTick);
            return AdvanceResult.CONTINUE;
        });
    }

    public Frame prepareStop(PlaybackStopReason reason) {
        return prepare(() -> {
            this.preparingFrame.fixedView = this.eventPose == null ? this.appliedPose : this.eventPose;
            this.stoppedCursor = this.appliedPose == null ? null : this.appliedPose.cursor();
            this.phase = PlaybackPhase.FINISHED;
            this.eventsStopped = true;
            if (this.eventAnimation == null) {
                return AdvanceResult.FINISHED;
            }
            PlaybackCursor cursor = this.eventPose.cursor();
            EmoteAnimation animation = this.eventAnimation;
            this.eventAnimation = null;
            execute(
                    animation.clip().events().stop(),
                    animation.id(),
                    cursor.animationTick() == null ? animation.clip().durationTicks() : cursor.animationTick(),
                    true
            );
            if (this.emote instanceof PreparedSequence) {
                notifyLifecycle(listener -> listener.onClose(reason), true);
            }
            return AdvanceResult.FINISHED;
        });
    }

    /**
     * Allows only one outstanding frame, preventing playback from advancing past unapplied work.
     * Preparation queues scene changes and notifications; it does not execute them.
     */
    private Frame prepare(Supplier<AdvanceResult> preparation) {
        if (this.pendingFrame != null) {
            throw new IllegalStateException("Playback frame has not been applied or discarded");
        }
        Frame frame = new Frame();
        this.preparingFrame = frame;
        frame.playbacks.add(this);
        if (this.child != null) {
            this.child.preparingFrame = frame;
            frame.playbacks.add(this.child);
        }
        this.pendingFrame = frame;
        try {
            frame.result = preparation.get();
            frame.timeline = timeline();
            frame.finalPose = frame.view(frame.timeline);
            frame.skinAnimationId = this.child != null
                    ? this.child.emote.id()
                    : this.emote instanceof PreparedAnimation ? this.emote.id() : null;
            return frame;
        } catch (RuntimeException | Error exception) {
            frame.discard();
            throw exception;
        } finally {
            for (EmotePlayback playback : frame.playbacks) {
                playback.preparingFrame = null;
            }
        }
    }

    private void start() {
        if (this.phase != PlaybackPhase.NOT_STARTED) {
            throw new IllegalStateException("Timeline already started");
        }
        this.phase = PlaybackPhase.RUNNING;
        resetTarget();
        if (this.emote instanceof PreparedSequence) {
            enterSequenceSegment(true);
        } else {
            initializeAnimation();
            this.phase = this.startDelayTicks > 0 ? PlaybackPhase.START_DELAY : PlaybackPhase.RUNNING;
            this.remainingDelayTicks = this.startDelayTicks;
            applyAnimationPose();
        }
    }

    private void initializeAnimation() {
        this.cachedTimeline = null;
        clearState();
        this.evaluator.initialize(0, 0, this.molangSession);
        this.startDelayTicks = this.evaluator.delay(this.model.settings().playback().startDelay(), 0, 0, 0, 0);
        this.timelineTick = 0;
        this.segmentTick = 0;
        this.animationStartTick = this.startDelayTicks;
        this.animationEndTick = this.model.clip().clock() == null
                ? Math.addExact(this.startDelayTicks, this.model.clip().durationTicks())
                : null;
    }

    private void startAtCyclePhaseUnchecked(long cycleTick) {
        if (this.emote instanceof PreparedSequence) {
            throw new IllegalStateException("Cycle phase placement requires an animation");
        }
        var playback = this.model.settings().playback();
        if (this.model.clip().clock() != null || this.model.molang().tick() != null
                || !(playback.startDelay() instanceof EmoteAnimation.ConstantValue)
                || !(playback.loopDelay() instanceof EmoteAnimation.ConstantValue delay)
                || this.model.clip().tracks().stream()
                        .flatMap(track -> track.driver().keys().stream())
                        .anyMatch(key -> key.post() instanceof EmoteAnimation.MolangNbtValue)) {
            throw new IllegalStateException("Cycle phase placement requires a reconstructible clock and fixed delays");
        }
        resetTarget();
        initializeAnimation();
        this.cycleTick = Math.max(0, cycleTick);
        this.loopDelayTicks = (int) delay.value();
        placeAtCycleTick(this.cycleTick);
        applyAnimationPose();
    }

    private void placeAtCycleTick(long elapsed) {
        var playback = this.model.settings().playback();
        int durationTicks = this.model.clip().durationTicks();
        int loopStartTick = playback.loopStartTick();
        this.loopCount = 0;
        this.animationTick = 0;
        this.remainingDelayTicks = 0;
        this.phase = PlaybackPhase.RUNNING;
        if (elapsed < this.startDelayTicks) {
            this.phase = PlaybackPhase.START_DELAY;
            this.remainingDelayTicks = Math.toIntExact(this.startDelayTicks - elapsed);
        } else {
            elapsed -= this.startDelayTicks;
            if (playback.mode() == EmoteAnimation.PlaybackMode.ONCE || playback.mode() == EmoteAnimation.PlaybackMode.HOLD) {
                this.animationTick = (int) Math.min(elapsed, durationTicks);
                if (elapsed >= durationTicks) {
                    this.phase = playback.mode() == EmoteAnimation.PlaybackMode.HOLD ? PlaybackPhase.HOLDING : PlaybackPhase.FINISHED;
                }
            } else {
                long firstCycle = (long) durationTicks + this.loopDelayTicks;
                long cycleLength = (long) durationTicks - loopStartTick + this.loopDelayTicks;
                long cycleOffsetTicks = elapsed;
                if (elapsed >= firstCycle) {
                    long cycles = (elapsed - firstCycle) / cycleLength;
                    this.loopCount = Math.toIntExact(1 + cycles);
                    cycleOffsetTicks = elapsed - firstCycle - cycles * cycleLength;
                    this.animationTick = loopStartTick;
                }
                int activeLength = durationTicks - this.animationTick;
                this.animationTick += (int) Math.min(cycleOffsetTicks, activeLength);
                if (cycleOffsetTicks >= activeLength && this.loopDelayTicks > 0) {
                    this.phase = PlaybackPhase.LOOP_DELAY;
                    this.remainingDelayTicks = Math.toIntExact(cycleLength - cycleOffsetTicks);
                    if (this.loopCount == 0) {
                        this.remainingDelayTicks = Math.toIntExact(firstCycle - cycleOffsetTicks);
                    }
                }
            }
        }
        this.animationStartTick = this.startDelayTicks + (this.loopCount == 0 ? 0 : loopStartTick);
        this.animationEndTick = Math.addExact(this.startDelayTicks, durationTicks);
        this.segmentTick = switch (this.phase) {
            case START_DELAY -> this.startDelayTicks - this.remainingDelayTicks;
            case LOOP_DELAY -> this.loopDelayTicks - this.remainingDelayTicks;
            case HOLDING -> Math.toIntExact(elapsed - durationTicks);
            default -> this.animationTick - (this.loopCount == 0 ? 0 : loopStartTick);
        };
        this.timelineTick = Math.addExact(switch (this.phase) {
            case START_DELAY -> 0;
            case LOOP_DELAY, HOLDING -> this.animationEndTick;
            default -> this.animationStartTick;
        }, this.segmentTick);
    }

    public void bindEvents(EventExecutor eventExecutor) {
        if (this.eventExecutor != null) {
            throw new IllegalStateException("Animation events are already bound");
        }
        this.eventExecutor = Objects.requireNonNull(eventExecutor, "eventExecutor");
        if (this.child != null && this.child.eventExecutor == null) {
            this.child.bindEvents(eventExecutor);
        }
    }

    public void bindLifecycleListener(LifecycleListener listener) {
        this.lifecycleListener = Objects.requireNonNull(listener, "listener");
    }

    private void startEvents() {
        if (this.eventsStarted) {
            throw new IllegalStateException("Events already started");
        }
        this.eventsStarted = true;
        if (this.emote instanceof PreparedSequence) {
            startChildEvents(true);
            return;
        }
        if (this.phase != PlaybackPhase.START_DELAY) {
            activateAnimationEvents(this.animationTick == 0);
        }
    }

    private void activateAnimationEvents(boolean startAtZero) {
        if (!this.eventsStarted || this.animationEventsActive || this.eventsStopped) {
            return;
        }
        this.animationEventsActive = true;
        recordEventPose();
        execute(this.model.clip().events().start(), this.model.id(), this.animationTick, false);
        if (startAtZero && !this.eventsStopped) {
            execute(timelineEventsAt(0));
        }
    }

    private AdvanceResult advance(int elapsedTicks, boolean continueAfterLoopBoundary) {
        if (elapsedTicks < 0) {
            throw new IllegalArgumentException("Elapsed ticks must be non-negative");
        }
        if (this.emote instanceof PreparedSequence) {
            return advanceSequence(elapsedTicks);
        }
        if (this.phase == PlaybackPhase.NOT_STARTED) {
            throw new IllegalStateException("Timeline has not started");
        }
        if (this.phase == PlaybackPhase.FINISHED || this.eventsStopped) {
            return AdvanceResult.FINISHED;
        }
        if (this.phase == PlaybackPhase.LOOP_BOUNDARY) {
            throw new IllegalStateException("Loop boundary must be continued before advancing");
        }
        if (elapsedTicks == 0) {
            return AdvanceResult.CONTINUE;
        }
        this.lifetimeTicks += elapsedTicks;
        this.deltaTicks = elapsedTicks;
        this.frameBoundaries = 0;
        int previousAnimationTick = this.animationTick;
        int previousLoop = this.loopCount;
        PlaybackPhase previousPhase = this.phase;
        if (this.model.settings().playback().mode() == EmoteAnimation.PlaybackMode.SERVER_SYNC) {
            this.cycleTick += elapsedTicks;
            placeAtCycleTick(this.cycleTick);
            if (this.loopCount - previousLoop > MAX_LOOP_BOUNDARIES_PER_FRAME) {
                throw new IllegalStateException("Server clock crossed too many loop boundaries in one frame");
            }
            if (this.phase == PlaybackPhase.RUNNING || previousPhase != this.phase || this.loopCount != previousLoop) {
                this.evaluator.prepareFrame(this.animationTick, this.loopCount, elapsedTicks, this.lifetimeTicks);
                return advanceAnimationPose(
                        elapsedTicks, false, previousAnimationTick, previousLoop, previousPhase,
                        this.loopCount != previousLoop ? AdvanceResult.RESTARTED : AdvanceResult.CONTINUE
                );
            }
            executeAnimationFrame(previousAnimationTick, previousLoop, previousPhase);
            if (this.eventsStopped) {
                return AdvanceResult.FINISHED;
            }
            return this.loopCount != previousLoop ? AdvanceResult.RESTARTED : AdvanceResult.CONTINUE;
        }
        if (this.phase == PlaybackPhase.HOLDING) {
            this.segmentTick += elapsedTicks;
            this.timelineTick += elapsedTicks;
            return AdvanceResult.CONTINUE;
        }
        if (this.phase == PlaybackPhase.START_DELAY || this.phase == PlaybackPhase.LOOP_DELAY) {
            int delta = Math.min(elapsedTicks, this.remainingDelayTicks);
            this.segmentTick += delta;
            this.timelineTick += delta;
            this.remainingDelayTicks -= elapsedTicks;
            if (this.remainingDelayTicks > 0) {
                return AdvanceResult.CONTINUE;
            }
            boolean restart = this.phase == PlaybackPhase.LOOP_DELAY;
            if (restart) {
                this.loopCount = Math.incrementExact(this.loopCount);
            }
            this.animationTick = restart ? this.model.settings().playback().loopStartTick() : 0;
            this.animationStartTick = Math.addExact(this.startDelayTicks, this.animationTick);
            this.timelineTick = this.animationStartTick;
            this.segmentTick = 0;
            this.animationEndTick = this.model.clip().clock() == null
                    ? Math.addExact(this.startDelayTicks, this.model.clip().durationTicks())
                    : null;
            this.phase = PlaybackPhase.RUNNING;
            this.remainingDelayTicks = 0;
            this.evaluator.prepareFrame(this.animationTick, this.loopCount, 0, this.lifetimeTicks);
            return advanceAnimationPose(
                    0, false, previousAnimationTick, previousLoop, previousPhase,
                    restart ? AdvanceResult.RESTARTED : AdvanceResult.CONTINUE
            );
        }
        this.segmentTick += elapsedTicks;
        this.timelineTick += elapsedTicks;
        int next = this.evaluator.nextAnimationTick(this.animationTick, this.loopCount, elapsedTicks, this.lifetimeTicks);
        AdvanceResult result = resolveAnimationTick(next, continueAfterLoopBoundary);
        this.pendingUpdate = this.phase == PlaybackPhase.LOOP_BOUNDARY && !this.sequenceCycle;
        return advanceAnimationPose(elapsedTicks, !this.pendingUpdate, previousAnimationTick, previousLoop, previousPhase, result);
    }

    private AdvanceResult advanceAnimationPose(
            int deltaTicks,
            boolean update,
            int previousAnimationTick,
            int previousLoop,
            PlaybackPhase previousPhase,
            AdvanceResult result
    ) {
        this.evaluator.sampleFrame(this.animationTick, this.loopCount, deltaTicks, this.lifetimeTicks, update, true);
        this.evaluator.finishFrame();
        preparePose(this.evaluator, null, 0, deltaTicks == 0 ? 0 : 1, true);
        executeAnimationFrame(previousAnimationTick, previousLoop, previousPhase);
        return result;
    }

    private void preparePose(
            AnimationEvaluator evaluator,
            @Nullable Map<String, Supplier<Matrix4fc>> transitionStart,
            float progress,
            int interpolationTicks,
            boolean apply
    ) {
        Frame frame = Objects.requireNonNull(this.preparingFrame, "No frame is being prepared");
        PoseStep step = new PoseStep(evaluator, evaluator.capturePose(), transitionStart, progress);
        frame.poses.add(step);
        if (!apply) {
            return;
        }
        for (int index = 0; index < evaluator.nodeCount(); index++) {
            int nodeIndex = index;
            frame.nodeMatrices.put(evaluator.nodeId(index), () -> step.pose.matrices[nodeIndex]);
        }
        frame.applications.add(() -> applyEvaluator(step, interpolationTicks));
    }

    private AdvanceResult resolveAnimationTick(int next, boolean continueAfterLoopBoundary) {
        int durationTicks = this.model.clip().durationTicks();
        var playback = this.model.settings().playback();
        while (next >= durationTicks) {
            this.animationTick = durationTicks;
            if (this.model.clip().clock() == null) {
                this.segmentTick -= next - durationTicks;
                this.timelineTick -= next - durationTicks;
            }
            this.animationEndTick = this.timelineTick;
            if (playback.mode() == EmoteAnimation.PlaybackMode.ONCE) {
                this.phase = PlaybackPhase.FINISHED;
                return AdvanceResult.FINISHED;
            }
            if (playback.mode() == EmoteAnimation.PlaybackMode.HOLD) {
                this.phase = PlaybackPhase.HOLDING;
                this.segmentTick = 0;
                return AdvanceResult.CONTINUE;
            }
            if (++this.frameBoundaries > MAX_LOOP_BOUNDARIES_PER_FRAME) {
                throw new IllegalStateException("Clock crossed more than " + MAX_LOOP_BOUNDARIES_PER_FRAME + " loop boundaries in one frame");
            }
            this.loopDelayTicks = this.evaluator.delay(playback.loopDelay(), durationTicks, this.loopCount, this.deltaTicks, this.lifetimeTicks);
            this.loopOverflow = next - durationTicks;
            this.phase = PlaybackPhase.LOOP_BOUNDARY;
            if (!continueAfterLoopBoundary) {
                return AdvanceResult.LOOP_BOUNDARY;
            }
            if (this.loopDelayTicks > 0) {
                this.remainingDelayTicks = this.loopDelayTicks;
                this.loopOverflow = 0;
                this.phase = PlaybackPhase.LOOP_DELAY;
                this.segmentTick = 0;
                return AdvanceResult.CONTINUE;
            }
            this.loopCount = Math.incrementExact(this.loopCount);
            this.phase = PlaybackPhase.RUNNING;
            this.animationStartTick = Math.addExact(this.startDelayTicks, playback.loopStartTick());
            this.segmentTick = this.model.clip().clock() == null ? this.loopOverflow : 0;
            this.timelineTick = Math.addExact(this.animationStartTick, this.segmentTick);
            this.animationEndTick = this.model.clip().clock() == null ? Math.addExact(this.startDelayTicks, durationTicks) : null;
            next = playback.loopStartTick() + this.loopOverflow;
        }
        this.animationTick = next;
        return this.frameBoundaries > 0 ? AdvanceResult.RESTARTED : AdvanceResult.CONTINUE;
    }

    private void applyAnimationPose() {
        this.evaluator.sampleFrame(this.animationTick, this.loopCount, 0, this.lifetimeTicks, false, true);
        this.evaluator.finishFrame();
        preparePose(this.evaluator, null, 0, 0, true);
    }

    private void executeAnimationFrame(int previousAnimationTick, int previousLoop, PlaybackPhase previousPhase) {
        if (!this.eventsStarted || this.eventsStopped || this.phase == PlaybackPhase.START_DELAY) {
            return;
        }
        int animationTick = this.animationTick;
        int loop = this.loopCount;
        PlaybackPhase phase = this.phase;
        if (!this.animationEventsActive) {
            activateAnimationEvents(previousPhase == PlaybackPhase.START_DELAY);
            previousAnimationTick = 0;
        }
        if (this.eventsStopped) {
            return;
        }
        recordEventPose();
        int durationTicks = this.model.clip().durationTicks();
        int loopStartTick = this.model.settings().playback().loopStartTick();
        if (previousPhase == PlaybackPhase.LOOP_DELAY || previousPhase == PlaybackPhase.LOOP_BOUNDARY) {
            if (previousLoop == loop) {
                return;
            }
            notifyLifecycle(LifecycleListener::onLoop, false);
            if (this.eventsStopped) {
                return;
            }
            execute(timelineEventsAt(loopStartTick));
            previousLoop++;
            previousAnimationTick = loopStartTick;
        }
        while (previousLoop < loop && !this.eventsStopped) {
            execute(timelineEvents(previousAnimationTick, durationTicks));
            if (this.eventsStopped) {
                return;
            }
            execute(this.model.clip().events().loop(), this.model.id(), durationTicks, false);
            if (this.eventsStopped) {
                return;
            }
            notifyLifecycle(LifecycleListener::onLoop, false);
            if (this.eventsStopped) {
                return;
            }
            execute(timelineEventsAt(loopStartTick));
            previousLoop++;
            previousAnimationTick = loopStartTick;
        }
        if (this.eventsStopped) {
            return;
        }
        execute(timelineEvents(previousAnimationTick, animationTick));
        if (phase == PlaybackPhase.LOOP_BOUNDARY || phase == PlaybackPhase.LOOP_DELAY) {
            execute(this.model.clip().events().loop(), this.model.id(), durationTicks, false);
        }
    }

    private SelectedAnimationStep selectedAnimation(PlaybackTimeline.Segment segment) {
        return this.selectedSteps.stream()
                .filter(SelectedAnimationStep.class::isInstance)
                .map(SelectedAnimationStep.class::cast)
                .filter(step -> Objects.equals(step.stepIndex(), segment.stepIndex())
                        && Objects.equals(step.repeatIndex(), segment.repeatIndex()))
                .findFirst()
                .orElseThrow();
    }

    private @Nullable SelectedAnimationStep previousAnimation(int segmentIndex) {
        for (int index = segmentIndex - 1; index >= 0; index--) {
            var segment = this.sequenceSegments.get(index);
            if (segment.phase() == PlaybackTimeline.Phase.EMPTY) {
                return null;
            }
            if (segment.phase() == PlaybackTimeline.Phase.ANIMATION) {
                return selectedAnimation(segment);
            }
        }
        return null;
    }

    private void prepareChild(SelectedAnimationStep selected) {
        if (this.child != null && this.childSelection == selected) {
            return;
        }
        this.childSelection = selected;
        this.child = new EmotePlayback(selected.animation(), this.querySource, RandomGenerator.getDefault(), this.molangSession, this.appliedState);
        this.child.target = this.target;
        this.child.preparingFrame = this.preparingFrame;
        this.preparingFrame.playbacks.add(this.child);
        this.child.sequenceCycle = true;
        this.child.initializeAnimation();
        this.child.timelineTick = this.child.animationStartTick;
        if (selected.animation().model().settings().playback().loopDelay() instanceof EmoteAnimation.ConstantValue delay) {
            this.child.loopDelayTicks = (int) delay.value();
        }
        this.child.evaluator.sampleFrame(0, 0, 0, 0, false, false);
        this.child.preparePose(this.child.evaluator, null, 0, 0, false);
        this.child.phase = PlaybackPhase.RUNNING;
        for (var segment : this.sequenceSegments) {
            if (!Objects.equals(segment.stepIndex(), selected.stepIndex()) || !Objects.equals(segment.repeatIndex(), selected.repeatIndex())) {
                continue;
            }
            if (segment.phase() == PlaybackTimeline.Phase.START_DELAY) {
                setSegmentLength(segment.segmentIndex(), this.child.startDelayTicks);
            }
        }
        if (this.eventExecutor != null) {
            this.child.bindEvents(this.eventExecutor);
        }
    }

    private void enterSequenceSegment(boolean replayZero) {
        var templates = this.sequenceSegments;
        while (this.sequenceSegment < templates.size() && !this.eventsStopped) {
            var segment = templates.get(this.sequenceSegment);
            if (this.cachedTimeline != null && !Objects.equals(this.cachedTimeline.segments().get(this.sequenceSegment).startTick(), this.timelineTick)) {
                this.cachedTimeline = null;
            }
            this.segmentStarts.put(this.sequenceSegment, this.timelineTick);
            this.segmentTick = 0;
            if (segment.phase() == PlaybackTimeline.Phase.EMPTY) {
                this.child = null;
                this.childSelection = null;
                this.emote.nodes().keySet().forEach(id -> applyVisibility(id, false));
                return;
            }
            if (segment.phase() == PlaybackTimeline.Phase.WAIT) {
                if (this.child == null) {
                    this.emote.nodes().keySet().forEach(id -> applyVisibility(id, false));
                }
                return;
            }
            var selected = selectedAnimation(segment);
            prepareChild(selected);
            if (segment.phase() == PlaybackTimeline.Phase.TRANSITION) {
                this.transitionStartTransforms = new HashMap<>();
                for (String id : this.child.emote.nodeOrder()) {
                    Supplier<Matrix4fc> start = this.preparingFrame.nodeMatrices.get(id);
                    Matrix4fc fallback = new Matrix4f(this.emote.defaultMatrix(id));
                    this.transitionStartTransforms.put(id, start == null ? () -> fallback : start);
                }
                applyTransition(0);
                return;
            }
            if (segment.phase() == PlaybackTimeline.Phase.START_DELAY || segment.phase() == PlaybackTimeline.Phase.ANIMATION) {
                resetTarget();
                this.child.phase = segment.phase() == PlaybackTimeline.Phase.START_DELAY
                        ? PlaybackPhase.START_DELAY
                        : PlaybackPhase.RUNNING;
                this.child.evaluator.prepareFrame(this.child.animationTick, 0, 0, this.child.lifetimeTicks);
                this.child.applyAnimationPose();
                hideUnusedNodes();
                if (segment.phase() == PlaybackTimeline.Phase.ANIMATION) {
                    startChildEvents(replayZero);
                    return;
                }
            }
            if (segment.phase() == PlaybackTimeline.Phase.LOOP_DELAY) {
                setSegmentLength(this.sequenceSegment, this.child.loopDelayTicks);
            }
            Integer length = sequenceSegmentDurationTicks(this.sequenceSegment);
            if (length == null) {
                throw new IllegalStateException("Sequence delay has not been sampled");
            }
            if (length > 0) {
                return;
            }
            this.sequenceSegment++;
        }
        if (!this.eventsStopped) {
            this.phase = PlaybackPhase.FINISHED;
        }
    }

    private void setSegmentLength(int index, int ticks) {
        if (!Objects.equals(sequenceSegmentDurationTicks(index), ticks)) {
            this.segmentLengths.put(index, ticks);
            this.cachedTimeline = null;
        }
    }

    private @Nullable Integer sequenceSegmentDurationTicks(int index) {
        return this.segmentLengths.getOrDefault(index, this.sequenceSegments.get(index).endTick());
    }

    private void startChildEvents(boolean replayZero) {
        if (!this.eventsStarted || this.eventsStopped || this.child == null || this.child.phase != PlaybackPhase.RUNNING
                || this.sequenceSegments.get(this.sequenceSegment).phase() != PlaybackTimeline.Phase.ANIMATION) {
            return;
        }
        if (!this.child.eventsStarted) {
            this.child.eventsStarted = true;
            this.child.activateAnimationEvents(replayZero && this.child.animationTick == 0);
        }
        if (!this.eventsStopped && !this.childCallbacksStarted) {
            this.childCallbacksStarted = true;
            PreparedAnimation animation = (PreparedAnimation) this.child.emote;
            notifyLifecycle(listener -> listener.onStart(animation), false);
        }
    }

    private void closeChild(PlaybackStopReason reason) {
        if (this.child == null) {
            return;
        }
        try {
            this.child.stop(reason);
        } finally {
            Frame frame = this.preparingFrame;
            frame.notifications.add(new Notification(frame.view(), () -> frame.owner.eventAnimation = null, true));
            if (this.childCallbacksStarted) {
                this.childCallbacksStarted = false;
                notifyLifecycle(listener -> listener.onClose(reason), true);
            }
        }
    }

    private AdvanceResult advanceSequence(int elapsedTicks) {
        if (this.phase == PlaybackPhase.NOT_STARTED) {
            throw new IllegalStateException("Timeline has not started");
        }
        if (isFinished()) {
            return AdvanceResult.FINISHED;
        }
        int budget = elapsedTicks;
        int boundaries = 0;
        while (budget > 0 && !isFinished()) {
            if (++boundaries > MAX_LOOP_BOUNDARIES_PER_FRAME) {
                throw new IllegalStateException("Sequence crossed too many phases in one frame");
            }
            var segment = this.sequenceSegments.get(this.sequenceSegment);
            if (segment.phase() == PlaybackTimeline.Phase.EMPTY) {
                this.segmentTick += budget;
                this.timelineTick += budget;
                this.lifetimeTicks += budget;
                break;
            }
            if (segment.phase() == PlaybackTimeline.Phase.ANIMATION) {
                int delta = this.child.model.clip().clock() == null
                        ? Math.clamp(this.child.model.clip().durationTicks() - this.child.animationTick, 0, budget)
                        : budget;
                this.timelineTick += delta;
                this.lifetimeTicks += delta;
                this.segmentTick += delta;
                budget -= delta;
                AdvanceResult result;
                if (delta == 0) {
                    PlaybackPhase previousPhase = this.child.phase;
                    result = this.child.resolveAnimationTick(this.child.animationTick, false);
                    this.child.executeAnimationFrame(this.child.animationTick, this.child.loopCount, previousPhase);
                } else {
                    result = this.child.advance(delta, false);
                }
                if (!finishSequenceAnimation(segment, result)) {
                    return isFinished() ? AdvanceResult.FINISHED : AdvanceResult.CONTINUE;
                }
            } else {
                int length = Objects.requireNonNull(sequenceSegmentDurationTicks(this.sequenceSegment));
                int delta = Math.clamp(length - this.segmentTick, 0, budget);
                this.segmentTick += delta;
                this.timelineTick += delta;
                this.lifetimeTicks += delta;
                budget -= delta;
                if (this.child != null) {
                    this.child.lifetimeTicks += delta;
                }
                if (segment.phase() == PlaybackTimeline.Phase.TRANSITION) {
                    applyTransition((double) this.segmentTick / length);
                }
                if (this.segmentTick < length) {
                    break;
                }
            }
            this.sequenceSegment++;
            enterSequenceSegment(true);
        }
        return isFinished() ? AdvanceResult.FINISHED : AdvanceResult.CONTINUE;
    }

    private boolean finishSequenceAnimation(PlaybackTimeline.Segment segment, AdvanceResult result) {
        if (this.eventsStopped) {
            return false;
        }
        int animationTick = this.child.animationTick;
        notifyLifecycle(listener -> listener.onTick(animationTick), false);
        if (result != AdvanceResult.FINISHED && result != AdvanceResult.LOOP_BOUNDARY) {
            return false;
        }
        setSegmentLength(this.sequenceSegment, this.segmentTick);
        var selected = selectedAnimation(segment);
        if (selected.loopDelayAfter() && this.child.model.settings().playback().mode() == EmoteAnimation.PlaybackMode.LOOP
                && this.sequenceSegment + 1 < this.sequenceSegments.size()
                && this.sequenceSegments.get(this.sequenceSegment + 1).phase() == PlaybackTimeline.Phase.LOOP_DELAY) {
            setSegmentLength(this.sequenceSegment + 1, this.child.loopDelayTicks);
        }
        closeChild(PlaybackStopReason.FINISHED);
        return !this.eventsStopped;
    }

    private void hideUnusedNodes() {
        for (String id : this.emote.nodes().keySet()) {
            if (!this.child.model.nodes().containsKey(id)) {
                applyVisibility(id, false);
            }
        }
    }

    private void applyTransition(double progress) {
        preparePose(this.child.evaluator, this.transitionStartTransforms, (float) progress, 0, true);
        hideUnusedNodes();
    }

    public int timelineTick() {
        return this.notificationView == null ? this.timelineTick : this.notificationView.timelineTick;
    }

    public boolean canSeek() {
        return this.phase != PlaybackPhase.NOT_STARTED && !this.eventsStopped
                && this.emote.playbackMode() != EmoteAnimation.PlaybackMode.SERVER_SYNC;
    }

    public boolean canSeekTimeline(int timelineTick) {
        if (timelineTick < 0) {
            throw new IllegalArgumentException("Timeline tick must be non-negative");
        }
        var segment = this.emote instanceof PreparedSequence ? locateSequence(timelineTick) : locateAnimation(timelineTick);
        if (segment.phase() == PlaybackTimeline.Phase.ANIMATION) {
            animationTickAtTimeline(segment, timelineTick);
        }
        return canSeek();
    }

    private void seekTimeline(int timelineTick) {
        if (!canSeekTimeline(timelineTick)) {
            return;
        }
        if (this.emote instanceof PreparedSequence) {
            seekSequence(locateSequence(timelineTick), timelineTick, null);
            return;
        }
        var segment = locateAnimation(timelineTick);
        resetTarget();
        clearState();
        this.timelineTick = timelineTick;
        this.segmentTick = timelineTick - Objects.requireNonNull(segment.startTick());
        this.phase = switch (segment.phase()) {
            case START_DELAY -> PlaybackPhase.START_DELAY;
            case LOOP_DELAY -> PlaybackPhase.LOOP_DELAY;
            case HOLD -> PlaybackPhase.HOLDING;
            default -> PlaybackPhase.RUNNING;
        };
        this.animationTick = switch (segment.phase()) {
            case START_DELAY -> 0;
            case LOOP_DELAY, HOLD -> this.model.clip().durationTicks();
            default -> animationTickAtTimeline(segment, timelineTick);
        };
        if (this.phase == PlaybackPhase.START_DELAY) {
            this.loopCount = 0;
            this.animationStartTick = this.startDelayTicks;
        this.animationEndTick = this.model.clip().clock() == null
                ? Math.addExact(this.startDelayTicks, this.model.clip().durationTicks())
                : null;
            this.remainingDelayTicks = this.startDelayTicks - this.segmentTick;
        } else if (this.phase == PlaybackPhase.LOOP_DELAY) {
            this.loopDelayTicks = Objects.requireNonNull(segment.endTick()) - Objects.requireNonNull(segment.startTick());
            this.remainingDelayTicks = segment.endTick() - timelineTick;
        }
        this.evaluator.prepareFrame(this.animationTick, this.loopCount, 0, this.lifetimeTicks);
        applyAnimationPose();
        if (this.phase != PlaybackPhase.START_DELAY) {
            activateAnimationEvents(false);
        }
    }

    private PlaybackTimeline.Segment locateAnimation(int timelineTick) {
        var segments = timeline().segments();
        for (var segment : segments) {
            if (segment.startTick() == null || timelineTick < segment.startTick()) {
                continue;
            }
            if (segment.endTick() != null && (timelineTick > segment.endTick()
                    || timelineTick == segment.endTick()
                    && (segment != segments.getLast() || segment.phase() != PlaybackTimeline.Phase.ANIMATION))) {
                continue;
            }
            if (segment.phase() != PlaybackTimeline.Phase.START_DELAY && this.model.clip().clock() != null) {
                throw new IllegalArgumentException("A dynamic clock requires animation seek");
            }
            if (segment.endTick() == null && segment.phase() != PlaybackTimeline.Phase.HOLD) {
                continue;
            }
            return segment;
        }
        throw new IllegalArgumentException("Animation location is outside the known timeline");
    }

    private int animationTickAtTimeline(PlaybackTimeline.Segment segment, int timelineTick) {
        int duration = this.emote instanceof PreparedSequence
                ? selectedAnimation(segment).animation().model().clip().durationTicks()
                : this.model.clip().durationTicks();
        int animationTick = duration - (Objects.requireNonNull(segment.endTick()) - timelineTick);
        if (animationTick < 0 || animationTick > duration) {
            throw new IllegalArgumentException("Timeline tick maps outside the animation");
        }
        return animationTick;
    }

    public boolean canSeekAnimation(int animationTick) {
        EmotePlayback animation = this.emote instanceof PreparedSequence ? this.child : this;
        if (animationTick < 0 || (animation != null && animationTick > animation.model.clip().durationTicks())) {
            throw new IllegalArgumentException("Tick is outside the animation");
        }
        return canSeek() && cursor().phase() == PlaybackTimeline.Phase.ANIMATION;
    }

    private void seekAnimation(int animationTick) {
        if (!canSeekAnimation(animationTick)) {
            return;
        }
        if (!(this.emote instanceof PreparedSequence)) {
            seekAnimationPose(animationTick);
            return;
        }
        this.child.seekAnimationPose(animationTick);
        this.cachedTimeline = null;
        if (this.child.model.clip().clock() == null) {
            setSegmentLength(this.sequenceSegment, this.segmentTick + this.child.model.clip().durationTicks() - animationTick);
        } else {
            this.segmentLengths.remove(this.sequenceSegment);
        }
        this.segmentStarts.keySet().removeIf(index -> index > this.sequenceSegment);
        this.segmentLengths.keySet().removeIf(index -> index > this.sequenceSegment);
        hideUnusedNodes();
    }

    private void seekAnimationPose(int animationTick) {
        resetTarget();
        clearState();
        this.animationTick = animationTick;
        this.phase = PlaybackPhase.RUNNING;
        this.animationEndTick = this.model.clip().clock() == null
                ? Math.addExact(this.timelineTick, this.model.clip().durationTicks() - animationTick)
                : null;
        this.evaluator.prepareFrame(animationTick, this.loopCount, 0, this.lifetimeTicks);
        applyAnimationPose();
        activateAnimationEvents(false);
    }

    public int animationDurationTicks(PlaybackCursor cursor) {
        return this.emote instanceof PreparedSequence
                ? selectedAnimation(this.sequenceSegments.get(cursor.segmentIndex())).animation().model().clip().durationTicks()
                : this.model.clip().durationTicks();
    }

    public EmoteAnimation.PlaybackMode playbackMode() {
        return this.emote.playbackMode();
    }

    @Nullable PoseView appliedPose() {
        return this.appliedPose;
    }

    public @Nullable PoseView notificationPose() {
        return this.notificationView;
    }

    public int stepSegment(int stepIndex, int repeatIndex, int animationTick) {
        if (stepIndex < 0 || repeatIndex < 0 || animationTick < 0) {
            throw new IllegalArgumentException("Step, repeat and tick must not be negative");
        }
        for (var segment : this.sequenceSegments) {
            if (!Objects.equals(segment.stepIndex(), stepIndex) || !Objects.equals(segment.repeatIndex(), repeatIndex)) {
                continue;
            }
            if (segment.phase() == PlaybackTimeline.Phase.EMPTY) {
                if (animationTick != 0) {
                    throw new IllegalArgumentException("An empty step has no animation time");
                }
                return segment.segmentIndex();
            }
            if (segment.phase() != PlaybackTimeline.Phase.ANIMATION) {
                continue;
            }
            if (animationTick > selectedAnimation(segment).animation().model().clip().durationTicks()) {
                throw new IllegalArgumentException("Tick is outside the animation");
            }
            return segment.segmentIndex();
        }
        throw new IllegalArgumentException("No animation or empty step at the specified sequence step and repeat");
    }

    private void seekStep(int stepIndex, int repeatIndex, int animationTick) {
        int index = stepSegment(stepIndex, repeatIndex, animationTick);
        if (!canSeek()) {
            return;
        }
        var segment = timeline().segments().get(index);
        boolean dynamicClock = segment.phase() == PlaybackTimeline.Phase.ANIMATION
                && selectedAnimation(segment).animation().model().clip().clock() != null;
        int location = segment.phase() == PlaybackTimeline.Phase.EMPTY || dynamicClock || segment.startTick() == null
                ? this.timelineTick
                : segment.startTick() + animationTick;
        seekSequence(segment, location, animationTick);
    }

    private PlaybackTimeline.Segment locateSequence(int timelineTick) {
        var segments = timeline().segments();
        for (var segment : segments) {
            if (segment.startTick() == null || timelineTick < segment.startTick()) {
                continue;
            }
            if (segment.endTick() == null || timelineTick >= segment.endTick()) {
                continue;
            }
            if (segment.phase() == PlaybackTimeline.Phase.ANIMATION
                    && selectedAnimation(segment).animation().model().clip().clock() != null) {
                throw new IllegalArgumentException("A dynamic clock requires animation time or step seek");
            }
            if (segment.phase() == PlaybackTimeline.Phase.WAIT || segment.phase() == PlaybackTimeline.Phase.TRANSITION
                    || segment.phase() == PlaybackTimeline.Phase.LOOP_DELAY) {
                var source = previousAnimation(segment.segmentIndex());
                if (source != null && (this.child == null || this.childSelection != source)) {
                    var model = source.animation().model();
                    if (model.molang().tick() != null || model.clip().clock() != null
                            || segment.phase() == PlaybackTimeline.Phase.LOOP_DELAY
                            && model.settings().playback().loopDelay() instanceof EmoteAnimation.MolangValue) {
                        throw new IllegalArgumentException("Cannot reconstruct previous animation state for this sequence gap");
                    }
                }
            }
            return segment;
        }
        throw new IllegalArgumentException("Sequence location is outside the known timeline");
    }

    private void seekSequence(PlaybackTimeline.Segment segment, int location, @Nullable Integer animationTick) {
        int destination = segment.segmentIndex();
        boolean sameExecution = this.child != null && !this.child.eventsStopped
                && segment.animationId() != null && this.childSelection == selectedAnimation(segment);
        if (sameExecution && destination == this.sequenceSegment && segment.phase() == PlaybackTimeline.Phase.TRANSITION) {
            this.segmentTick = location - Objects.requireNonNull(segment.startTick());
            this.timelineTick = location;
            applyTransition((double) this.segmentTick / Objects.requireNonNull(sequenceSegmentDurationTicks(destination)));
            return;
        }
        if (!sameExecution) {
            closeChild(PlaybackStopReason.REPLACED);
        }
        if (this.eventsStopped) {
            return;
        }
        int local = animationTick != null ? animationTick : location - Objects.requireNonNull(segment.startTick());
        boolean dynamicClock = segment.phase() == PlaybackTimeline.Phase.ANIMATION
                && selectedAnimation(segment).animation().model().clip().clock() != null;
        int elapsed = local;
        if (dynamicClock) {
            elapsed = sameExecution ? this.segmentTick : 0;
        }
        if (destination > this.sequenceSegment && this.sequenceSegments.get(this.sequenceSegment).phase() == PlaybackTimeline.Phase.EMPTY) {
            setSegmentLength(this.sequenceSegment, this.segmentTick);
        }
        this.cachedTimeline = null;
        this.segmentStarts.keySet().removeIf(index -> index >= destination);
        this.segmentLengths.keySet().removeIf(index -> index >= destination);
        if (!sameExecution && segment.phase() != PlaybackTimeline.Phase.EMPTY && segment.phase() != PlaybackTimeline.Phase.ANIMATION
                && segment.phase() != PlaybackTimeline.Phase.START_DELAY) {
            var source = previousAnimation(destination);
            if (source != null) {
                if (this.child == null || this.childSelection != source) {
                    if (source.animation().model().molang().tick() != null || source.animation().model().clip().clock() != null) {
                        throw new IllegalArgumentException("Cannot reconstruct previous animation state for this sequence gap");
                    }
                    prepareChild(source);
                }
                resetTarget();
                this.child.clearState();
                this.child.animationTick = source.animation().model().clip().durationTicks();
                this.child.evaluator.prepareFrame(this.child.animationTick, 0, 0, this.child.lifetimeTicks);
                this.child.applyAnimationPose();
                hideUnusedNodes();
            } else {
                this.child = null;
                this.childSelection = null;
                this.preparingFrame.applications.add(this.appliedState::clear);
                this.emote.nodes().keySet().forEach(id -> applyVisibility(id, false));
            }
        }
        if (!sameExecution && (segment.phase() == PlaybackTimeline.Phase.ANIMATION || segment.phase() == PlaybackTimeline.Phase.START_DELAY
                || segment.phase() == PlaybackTimeline.Phase.TRANSITION)) {
            this.child = null;
        }
        this.sequenceSegment = destination;
        this.timelineTick = location - elapsed;
        this.phase = PlaybackPhase.RUNNING;
        if (segment.phase() == PlaybackTimeline.Phase.ANIMATION) {
            var selected = selectedAnimation(segment);
            int clipTick = animationTick != null ? animationTick : animationTickAtTimeline(segment, location);
            if (!sameExecution) {
                prepareChild(selected);
            }
            this.segmentStarts.put(destination, this.timelineTick);
            if (animationTick == null) {
                setSegmentLength(destination, segment.endTick() - segment.startTick());
            }
            this.segmentTick = elapsed;
            this.timelineTick = location;
            this.child.phase = PlaybackPhase.RUNNING;
            this.child.segmentTick = elapsed;
            this.child.timelineTick = Math.addExact(this.child.animationStartTick, elapsed);
            this.child.seekAnimationPose(clipTick);
            hideUnusedNodes();
            startChildEvents(false);
        } else {
            enterSequenceSegment(false);
            this.segmentTick = local;
            this.timelineTick = location;
            if (segment.phase() == PlaybackTimeline.Phase.TRANSITION) {
                applyTransition((double) local / Objects.requireNonNull(sequenceSegmentDurationTicks(destination)));
            }
        }
    }

    public boolean isFinished() {
        return this.phase == PlaybackPhase.FINISHED || this.eventsStopped;
    }

    public PlaybackTimeline timeline() {
        if (!(this.emote instanceof PreparedSequence)) {
            return animationTimeline();
        }
        if (this.cachedTimeline != null) {
            return this.cachedTimeline;
        }
        Integer offset = 0;
        List<PlaybackTimeline.Segment> segments = new ArrayList<>(this.sequenceSegments.size());
        for (var segment : this.sequenceSegments) {
            offset = this.segmentStarts.getOrDefault(segment.segmentIndex(), offset);
            Integer length = sequenceSegmentDurationTicks(segment.segmentIndex());
            Integer end = offset == null || length == null ? null : Math.addExact(offset, length);
            segments.add(new PlaybackTimeline.Segment(
                    segment.segmentIndex(),
                    segment.stepIndex(),
                    segment.repeatIndex(),
                    segment.phase(),
                    offset,
                    end,
                    segment.animationId()
            ));
            offset = end;
        }
        this.cachedTimeline = new PlaybackTimeline(Identifier.parse(this.emote.id()), offset, EmoteAnimation.PlaybackMode.ONCE, 0, segments);
        return this.cachedTimeline;
    }

    public PlaybackCursor cursor() {
        return cursor(null);
    }

    private PlaybackCursor cursor(@Nullable PlaybackTimeline timeline) {
        if (this.notificationView != null) {
            return this.notificationView.cursor;
        }
        if (this.stoppedCursor != null) {
            return this.stoppedCursor;
        }
        if (this.emote instanceof PreparedSequence) {
            var selected = this.sequenceSegments.get(Math.min(this.sequenceSegment, this.sequenceSegments.size() - 1));
            return new PlaybackCursor(
                    selected.segmentIndex(),
                    selected.stepIndex(),
                    selected.repeatIndex(),
                    selected.phase(),
                    this.segmentTick,
                    selected.animationId(),
                    selected.phase() == PlaybackTimeline.Phase.ANIMATION ? this.child.animationTick : null
            );
        }
        PlaybackTimeline.Phase phase = switch (this.phase) {
            case START_DELAY -> PlaybackTimeline.Phase.START_DELAY;
            case LOOP_DELAY -> PlaybackTimeline.Phase.LOOP_DELAY;
            case HOLDING -> PlaybackTimeline.Phase.HOLD;
            default -> PlaybackTimeline.Phase.ANIMATION;
        };
        var segments = (timeline == null ? timeline() : timeline).segments();
        var selected = segments.stream().filter(segment -> segment.phase() == phase).findFirst().orElseThrow();
        return new PlaybackCursor(
                selected.segmentIndex(),
                null,
                null,
                phase,
                this.segmentTick,
                selected.animationId(),
                phase == PlaybackTimeline.Phase.ANIMATION ? this.animationTick : null
        );
    }

    public float rotationDeadzone() {
        return this.child == null ? this.emote.rotationDeadzone() : this.child.model.settings().rotationDeadzone();
    }

    private void stop(PlaybackStopReason reason) {
        if (this.stoppedCursor == null) {
            this.stoppedCursor = cursor();
        }
        this.phase = PlaybackPhase.FINISHED;
        if (!this.eventsStarted || this.eventsStopped) {
            return;
        }
        this.eventsStopped = true;
        if (!(this.emote instanceof PreparedSequence)) {
            if (!this.animationEventsActive) {
                return;
            }
            execute(
                this.model.clip().events().stop(),
                this.model.id(),
                this.animationTick,
                true
            );
            return;
        }
        closeChild(reason);
    }

    private void clearState() {
        this.transitionStartTransforms = new HashMap<>();
        this.animationTick = 0;
        this.remainingDelayTicks = 0;
        this.loopOverflow = 0;
        this.pendingUpdate = false;
    }

    private void resetTarget() {
        Frame frame = Objects.requireNonNull(this.preparingFrame);
        frame.applications.add(() -> {
            this.target.resetAll();
            this.appliedState.clear();
        });
        frame.nodeMatrices.clear();
        for (String id : frame.owner.emote.nodeOrder()) {
            Matrix4fc matrix = new Matrix4f(frame.owner.emote.defaultMatrix(id));
            frame.nodeMatrices.put(id, () -> matrix);
        }
    }

    // A sequence and its children apply to one target, even across animation changes.
    private static final class AppliedState {
        private final Map<String, Matrix4f> transforms = new HashMap<>();
        private final Map<String, Boolean> visibility = new HashMap<>();
        private final Map<String, Map<String, Boolean>> attachmentVisibility = new HashMap<>();
        private final Map<String, Map<String, CompoundTag>> nbt = new HashMap<>();
        private final Map<String, Map<String, Set<String>>> nbtRemoved = new HashMap<>();

        private void clear() {
            this.transforms.clear();
            this.visibility.clear();
            this.attachmentVisibility.clear();
            this.nbt.clear();
            this.nbtRemoved.clear();
        }
    }

    private void notifyLifecycle(Consumer<LifecycleListener> notification, boolean closing) {
        Frame frame = Objects.requireNonNull(this.preparingFrame);
        LifecycleListener listener = this.lifecycleListener;
        frame.notifications.add(new Notification(frame.view(), () -> notification.accept(listener), closing));
    }

    private void recordEventPose() {
        Frame frame = this.preparingFrame;
        PoseView pose = frame.view();
        frame.notifications.add(new Notification(pose, () -> {
            frame.owner.eventAnimation = this.model;
            frame.owner.eventPose = pose;
        }, false));
    }

    private void applyEvaluator(PoseStep step, int interpolationDurationTicks) {
        for (int index = 0; index < step.evaluator.nodeCount(); index++) {
            String nodeId = step.evaluator.nodeId(index);
            Map<String, Boolean> previous = this.appliedState.attachmentVisibility.computeIfAbsent(nodeId, ignored -> new HashMap<>());
            if (!step.pose.visibility[index]) {
                applyVisibility(nodeId, false);
            }
            if (step.pose.attachmentVisibility.get(index).containsValue(false)) {
                step.pose.attachmentVisibility.get(index).forEach((attachmentId, visible) -> {
                    if (!visible && !Boolean.FALSE.equals(previous.put(attachmentId, false))) {
                        this.target.setVisible(nodeId, attachmentId, false);
                    }
                });
            }
            applyTransform(nodeId, step.pose.matrices[index], step.pose.transformations[index], interpolationDurationTicks);
            applyVisibility(nodeId, step.pose.visibility[index]);
            step.pose.attachmentVisibility.get(index).forEach((attachmentId, visible) -> {
                if (!Boolean.valueOf(visible).equals(previous.put(attachmentId, visible))) {
                    this.target.setVisible(nodeId, attachmentId, visible);
                }
            });
            if (step.transitionStart != null) {
                continue;
            }
            for (var attachment : step.pose.nbt.getOrDefault(nodeId, Map.of()).entrySet()) {
                applyNbt(nodeId, attachment.getKey(), attachment.getValue(), step.pose.nbtRemoved.get(nodeId).get(attachment.getKey()));
            }
        }
    }

    private void applyTransform(
            String nodeId,
            Matrix4fc matrix,
            Transformation transformation,
            int interpolationDurationTicks
    ) {
        Matrix4f applied = this.appliedState.transforms.get(nodeId);
        if (applied != null && matrix.equals(applied)) {
            return;
        }
        if (applied == null) {
            this.appliedState.transforms.put(nodeId, new Matrix4f(matrix));
        } else {
            applied.set(matrix);
        }
        this.target.applyTransform(nodeId, transformation, interpolationDurationTicks);
    }

    private void applyVisibility(String nodeId, boolean visible) {
        if (this.preparingFrame != null) {
            this.preparingFrame.applications.add(() -> applyVisibility(nodeId, visible));
            return;
        }
        if (Boolean.valueOf(visible).equals(this.appliedState.visibility.put(nodeId, visible))) {
            return;
        }
        this.target.setVisible(nodeId, visible);
    }

    private void applyNbt(String nodeId, String attachmentId, CompoundTag nbt, Set<String> remove) {
        Map<String, CompoundTag> previous = this.appliedState.nbt.computeIfAbsent(nodeId, ignored -> new HashMap<>());
        Map<String, Set<String>> previousRemoved = this.appliedState.nbtRemoved.computeIfAbsent(nodeId, ignored -> new HashMap<>());
        if (nbt.equals(previous.get(attachmentId)) && remove.equals(previousRemoved.get(attachmentId))) {
            return;
        }
        previous.put(attachmentId, nbt.copy());
        previousRemoved.put(attachmentId, Set.copyOf(remove));
        this.target.applyNbt(nodeId, attachmentId, nbt, remove);
    }

    private void execute(
            List<EmoteAnimation.Event> events,
            Identifier animationId,
            int animationTick,
            boolean stopEvent
    ) {
        execute(events.stream()
                .map(event -> new EmotePlayback.EventOccurrence(
                        event, animationId, animationTick, stopEvent, this.preparingFrame.view()
                ))
                .toList());
    }

    private void execute(List<EmotePlayback.EventOccurrence> events) {
        if (this.eventExecutor == null) {
            return;
        }
        for (EmotePlayback.EventOccurrence event : events) {
            if (this.eventsStopped && !event.stopEvent()) {
                break;
            }
            EventExecutor executor = this.eventExecutor;
            Frame frame = this.preparingFrame;
            frame.notifications.add(new Notification(event.pose(), () -> {
                if (event.stopEvent() && frame.owner.eventAnimation != null
                        && frame.owner.eventAnimation.id().equals(event.animationId())) {
                    frame.owner.eventAnimation = null;
                }
                executor.execute(event);
            }, event.stopEvent()));
        }
    }

    private static List<SelectedStep> selectSteps(List<Step> steps, RandomGenerator random) {
        Objects.requireNonNull(random, "random");
        List<SelectedStep> selectedSteps = new ArrayList<>();
        for (int stepIndex = 0; stepIndex < steps.size(); stepIndex++) {
            Step step = steps.get(stepIndex);
            if (step instanceof WaitStep(int ticks)) {
                selectedSteps.add(new SelectedWaitStep(ticks, stepIndex));
                continue;
            }
            AnimationStep animationStep = (AnimationStep) step;
            List<SelectedAnimationStep> selectedAnimations = new ArrayList<>();
            int animationChoiceCount = (int) animationStep.choices().stream().filter(AnimationChoice.class::isInstance).count();
            int previousAnimationIndex = -1;
            for (int repeatIndex = 0; repeatIndex < animationStep.repeat(); repeatIndex++) {
                int excludedIndex = animationChoiceCount > 1 ? previousAnimationIndex : -1;
                int selectedIndex = WeightedChoiceSelector.selectIndex(random, animationStep.choices(), Choice::chance, excludedIndex);
                Choice selected = animationStep.choices().get(selectedIndex);
                if (selected instanceof AnimationChoice animation) {
                    selectedAnimations.add(new SelectedAnimationStep(
                            animation.animation(),
                            false,
                            animationStep.transitionTicks(),
                            stepIndex,
                            repeatIndex
                    ));
                    previousAnimationIndex = selectedIndex;
                } else if (((ControlChoice) selected).control() == EmoteSequence.Control.BREAK) {
                    break;
                } else if (((ControlChoice) selected).control() == EmoteSequence.Control.EMPTY) {
                    appendSelectedAnimations(selectedSteps, selectedAnimations);
                    selectedAnimations.clear();
                    selectedSteps.add(new SelectedEmptyStep(stepIndex, repeatIndex));
                }
            }
            appendSelectedAnimations(selectedSteps, selectedAnimations);
        }
        return selectedSteps;
    }

    private static void appendSelectedAnimations(
            List<SelectedStep> selectedSteps,
            List<SelectedAnimationStep> animations
    ) {
        for (int index = 0; index < animations.size(); index++) {
            SelectedAnimationStep selected = animations.get(index);
            selectedSteps.add(new SelectedAnimationStep(
                    selected.animation(),
                    index + 1 < animations.size(),
                    selected.transitionTicks(),
                    selected.stepIndex(),
                    selected.repeatIndex()
            ));
        }
    }

    private static List<PlaybackTimeline.Segment> sequenceSegments(List<SelectedStep> steps) {
        List<PlaybackTimeline.Segment> segments = new ArrayList<>();
        boolean previousPose = false;
        for (var step : steps) {
            if (step instanceof SelectedEmptyStep empty) {
                segments.add(new PlaybackTimeline.Segment(
                        segments.size(),
                        empty.stepIndex(),
                        empty.repeatIndex(),
                        PlaybackTimeline.Phase.EMPTY,
                        0,
                        null,
                        null
                ));
                previousPose = false;
                continue;
            }
            if (step instanceof SelectedWaitStep wait) {
                segments.add(new PlaybackTimeline.Segment(
                        segments.size(),
                        wait.stepIndex(),
                        null,
                        PlaybackTimeline.Phase.WAIT,
                        0,
                        wait.ticks(),
                        null
                ));
                continue;
            }
            var selected = (SelectedAnimationStep) step;
            var animation = selected.animation();
            var playback = animation.model().settings().playback();
            if (previousPose && selected.transitionTicks() > 0) {
                addSequenceSegment(segments, selected, PlaybackTimeline.Phase.TRANSITION, selected.transitionTicks());
            }
            Integer startDelayTicks = playback.startDelay() instanceof EmoteAnimation.ConstantValue constant ? (int) constant.value() : null;
            if (startDelayTicks == null || startDelayTicks > 0) {
                addSequenceSegment(segments, selected, PlaybackTimeline.Phase.START_DELAY, startDelayTicks);
            }
            addSequenceSegment(
                    segments, selected, PlaybackTimeline.Phase.ANIMATION,
                    animation.model().clip().clock() == null ? animation.model().clip().durationTicks() : null
            );
            if (selected.loopDelayAfter() && playback.mode() == EmoteAnimation.PlaybackMode.LOOP) {
                Integer delay = playback.loopDelay() instanceof EmoteAnimation.ConstantValue constant ? (int) constant.value() : null;
                if (delay == null || delay > 0) {
                    addSequenceSegment(segments, selected, PlaybackTimeline.Phase.LOOP_DELAY, delay);
                }
            }
            previousPose = true;
        }
        if (segments.isEmpty()) {
            segments.add(new PlaybackTimeline.Segment(0, null, null, PlaybackTimeline.Phase.WAIT, 0, 1, null));
        }
        return List.copyOf(segments);
    }

    private static void addSequenceSegment(
            List<PlaybackTimeline.Segment> segments,
            SelectedAnimationStep selected,
            PlaybackTimeline.Phase phase,
            @Nullable Integer length
    ) {
        segments.add(new PlaybackTimeline.Segment(
                segments.size(),
                selected.stepIndex(),
                selected.repeatIndex(),
                phase,
                0,
                length,
                phase == PlaybackTimeline.Phase.ANIMATION || phase == PlaybackTimeline.Phase.TRANSITION
                        ? selected.animation().model().id()
                        : null
        ));
    }

    private PlaybackTimeline animationTimeline() {
        var playback = this.model.settings().playback();
        var mode = playback.mode();
        boolean loops = mode == EmoteAnimation.PlaybackMode.LOOP || mode == EmoteAnimation.PlaybackMode.SERVER_SYNC;
        Integer loopDelay = null;
        if (this.phase == PlaybackPhase.LOOP_DELAY) {
            loopDelay = this.loopDelayTicks;
        } else if (playback.loopDelay() instanceof EmoteAnimation.ConstantValue constant) {
            loopDelay = (int) constant.value();
        }
        if (this.cachedTimeline != null && Objects.equals(this.cachedLoopDelay, loopDelay)) {
            var animation = this.cachedTimeline.segments().get(this.startDelayTicks > 0 ? 1 : 0);
            if (animation.startTick() == this.animationStartTick && Objects.equals(animation.endTick(), this.animationEndTick)) {
                return this.cachedTimeline;
            }
        }
        this.cachedLoopDelay = loopDelay;
        List<PlaybackTimeline.Segment> segments = new ArrayList<>(3);
        if (this.startDelayTicks > 0) {
            segments.add(new PlaybackTimeline.Segment(0, null, null, PlaybackTimeline.Phase.START_DELAY, 0, this.startDelayTicks, null));
        }
        Integer end = this.animationEndTick;
        segments.add(new PlaybackTimeline.Segment(
                segments.size(),
                null,
                null,
                PlaybackTimeline.Phase.ANIMATION,
                this.animationStartTick,
                end,
                this.model.id()
        ));
        if (loops && (loopDelay == null || loopDelay > 0)) {
            segments.add(new PlaybackTimeline.Segment(
                    segments.size(),
                    null,
                    null,
                    PlaybackTimeline.Phase.LOOP_DELAY,
                    end,
                    end == null || loopDelay == null ? null : end + loopDelay,
                    null
            ));
        } else if (mode == EmoteAnimation.PlaybackMode.HOLD) {
            segments.add(new PlaybackTimeline.Segment(
                    segments.size(),
                    null,
                    null,
                    PlaybackTimeline.Phase.HOLD,
                    end,
                    null,
                    this.model.id()
            ));
        }
        this.cachedTimeline = new PlaybackTimeline(
                this.model.id(),
                mode == EmoteAnimation.PlaybackMode.ONCE ? end : null,
                mode,
                loops ? Math.addExact(this.startDelayTicks, playback.loopStartTick()) : 0,
                segments
        );
        return this.cachedTimeline;
    }

    private List<EventOccurrence> timelineEvents(int previousAnimationTick, int animationTick) {
        if (previousAnimationTick == animationTick) {
            return List.of();
        }
        boolean forward = animationTick > previousAnimationTick;
        Comparator<EmoteAnimation.TimelineEvent> order = Comparator.comparingDouble(EmoteAnimation.TimelineEvent::tick);
        return this.model.clip().events().timeline().stream()
                .filter(event -> forward
                        ? event.tick() > previousAnimationTick && event.tick() <= animationTick
                                && event.direction() != EmoteAnimation.Direction.BACKWARD
                        : event.tick() >= animationTick && event.tick() < previousAnimationTick
                                && event.direction() != EmoteAnimation.Direction.FORWARD)
                .sorted(forward ? order : order.reversed())
                .map(event -> new EventOccurrence(event.event(), this.model.id(), event.tick(), false, this.preparingFrame.view()))
                .toList();
    }

    private List<EventOccurrence> timelineEventsAt(int animationTick) {
        return this.model.clip().events().timeline().stream()
                .filter(event -> event.tick() == animationTick && event.direction() != EmoteAnimation.Direction.BACKWARD)
                .map(event -> new EventOccurrence(event.event(), this.model.id(), event.tick(), false, this.preparingFrame.view()))
                .toList();
    }

    /**
     * Separates worker-side calculation from server-side application and event dispatch.
     * Apply or discard a frame before preparing the next one; dispatch events only after applying it.
     */
    public final class Frame {
        private final EmotePlayback owner = EmotePlayback.this;
        private final Matrix4fc root = new Matrix4f(target.frameRoot().rotationMatrix());
        private final RootTransform placement;
        private final float orientationYaw = target.frameOrientationYaw();
        private final List<PoseStep> poses = new ArrayList<>();
        private final List<Runnable> applications = new ArrayList<>();
        private final List<Notification> notifications = new ArrayList<>();
        private final Set<EmotePlayback> playbacks = new HashSet<>();
        private final Map<String, Supplier<Matrix4fc>> nodeMatrices = new HashMap<>();
        private volatile FrameState state = FrameState.PREPARED;
        private AdvanceResult result;
        private PoseView finalPose;
        private @Nullable PoseView fixedView;
        private PlaybackTimeline timeline;
        private @Nullable String skinAnimationId;
        private boolean eventsCancelled;

        private Frame() {
            RootTransform placement = target.frameRoot();
            this.placement = new RootTransform(placement.position(), placement.yaw(), placement.rotationMatrix());
            for (String id : emote.nodeOrder()) {
                Matrix4fc applied = appliedState.transforms.get(id);
                Matrix4fc matrix = new Matrix4f(applied == null ? emote.defaultMatrix(id) : applied);
                this.nodeMatrices.put(id, () -> matrix);
            }
        }

        private PoseView view() {
            return view(null);
        }

        private PoseView view(@Nullable PlaybackTimeline timeline) {
            if (this.fixedView != null) {
                return this.fixedView;
            }
            PlaybackTimeline resolved = timeline == null ? owner.timeline() : timeline;
            return new PoseView(owner.timelineTick, owner.cursor(resolved), resolved, root, placement, orientationYaw, nodeMatrices);
        }

        public AdvanceResult result() {
            return this.result;
        }

        public PoseView pose() {
            return this.finalPose;
        }

        public PlaybackTimeline timeline() {
            return this.timeline;
        }

        public @Nullable String skinAnimationId() {
            return this.skinAnimationId;
        }

        public void cancelEvents() {
            this.eventsCancelled = true;
        }

        /**
         * Composes sampled poses on the worker without changing the scene.
         */
        public void calculate() {
            if (this.state != FrameState.PREPARED) {
                throw new IllegalStateException("Frame is not ready for calculation");
            }
            this.state = FrameState.CALCULATING;
            try {
                for (PoseStep step : this.poses) {
                    Map<String, Matrix4f> starts = null;
                    if (step.transitionStart != null) {
                        starts = new HashMap<>();
                        for (var entry : step.transitionStart.entrySet()) {
                            starts.put(entry.getKey(), new Matrix4f(entry.getValue().get()));
                        }
                    }
                    step.evaluator.calculatePose(step.pose, this.root, starts, step.progress);
                }
                this.state = FrameState.CALCULATED;
            } catch (RuntimeException | Error exception) {
                this.state = FrameState.FAILED;
                throw exception;
            }
        }

        /**
         * Commits queued scene changes and the applied pose on the server thread.
         * Frames with no sampled poses may be applied without calculation.
         */
        public void apply() {
            if (this.state != FrameState.CALCULATED && !(this.state == FrameState.PREPARED && this.poses.isEmpty())) {
                throw new IllegalStateException("Frame has not been calculated");
            }
            try {
                for (Runnable application : this.applications) {
                    application.run();
                }
                // Stop events may refer to an earlier pose than the last scene update.
                if (!owner.eventsStopped) {
                    owner.appliedPose = this.finalPose;
                }
                this.state = FrameState.APPLIED;
                if (owner.pendingFrame == this) {
                    owner.pendingFrame = null;
                }
            } catch (RuntimeException | Error exception) {
                this.state = FrameState.FAILED;
                throw exception;
            }
        }

        /**
         * Dispatches events on the server thread, exposing each notification's captured pose to callbacks.
         * Restores the previous notification view when dispatch finishes or throws.
         */
        public void dispatchEvents() {
            if (this.state != FrameState.APPLIED) {
                throw new IllegalStateException("Frame has not been applied");
            }
            this.state = FrameState.DISPATCHED;
            PoseView previous = owner.notificationView;
            try {
                for (Notification notification : this.notifications) {
                    if (this.eventsCancelled) {
                        break;
                    }
                    if (owner.eventsStopped && !notification.closing) {
                        continue;
                    }
                    owner.notificationView = notification.view;
                    notification.action.run();
                }
                if (!this.eventsCancelled && owner.eventAnimation != null) {
                    owner.eventPose = this.finalPose;
                }
            } finally {
                owner.notificationView = previous;
            }
        }

        public boolean isApplied() {
            return this.state == FrameState.APPLIED || this.state == FrameState.DISPATCHED;
        }

        public void discard() {
            if (this.state == FrameState.CALCULATING) {
                throw new IllegalStateException("Calculation must finish before discarding its inputs");
            }
            if (isApplied()) {
                throw new IllegalStateException("Applied frame cannot be discarded");
            }
            this.state = FrameState.DISCARDED;
            if (owner.pendingFrame == this) {
                owner.pendingFrame = null;
            }
        }
    }

    public static final class PoseView {
        private final int timelineTick;
        private final PlaybackCursor cursor;
        private final PlaybackTimeline timeline;
        private final Matrix4fc root;
        private final RootTransform placement;
        private final float orientationYaw;
        private final Map<String, Supplier<Matrix4fc>> nodeMatrices;

        private PoseView(
                int timelineTick,
                PlaybackCursor cursor,
                PlaybackTimeline timeline,
                Matrix4fc root,
                RootTransform placement,
                float orientationYaw,
                Map<String, Supplier<Matrix4fc>> nodeMatrices
        ) {
            this.timelineTick = timelineTick;
            this.cursor = cursor;
            this.timeline = timeline;
            this.root = root;
            this.placement = placement;
            this.orientationYaw = orientationYaw;
            this.nodeMatrices = Map.copyOf(nodeMatrices);
        }

        public Matrix4fc nodeMatrix(String id) {
            Supplier<Matrix4fc> matrix = this.nodeMatrices.get(id);
            if (matrix == null) {
                throw new IllegalArgumentException("Unknown node: " + id);
            }
            return new Matrix4f(this.root).mul(matrix.get());
        }

        public RootTransform root() {
            return this.placement;
        }

        public float orientationYaw() {
            return this.orientationYaw;
        }

        public int timelineTick() {
            return this.timelineTick;
        }

        public PlaybackCursor cursor() {
            return this.cursor;
        }

        public PlaybackTimeline timeline() {
            return this.timeline;
        }
    }

    private record PoseStep(
            AnimationEvaluator evaluator,
            AnimationEvaluator.Pose pose,
            @Nullable Map<String, Supplier<Matrix4fc>> transitionStart,
            float progress
    ) {
        private PoseStep {
            if (transitionStart != null) {
                transitionStart = Map.copyOf(transitionStart);
            }
        }
    }

    private record Notification(PoseView view, Runnable action, boolean closing) {}

    private enum FrameState {
        PREPARED,
        CALCULATING,
        CALCULATED,
        APPLIED,
        DISPATCHED,
        DISCARDED,
        FAILED
    }

    public enum AdvanceResult {
        CONTINUE,
        LOOP_BOUNDARY,
        RESTARTED,
        FINISHED
    }

    private enum PlaybackPhase {
        NOT_STARTED,
        START_DELAY,
        RUNNING,
        LOOP_BOUNDARY,
        LOOP_DELAY,
        HOLDING,
        FINISHED
    }

    @FunctionalInterface
    public interface EventExecutor {
        void execute(EmotePlayback.EventOccurrence event);
    }

    public interface LifecycleListener {
        default void onStart(PreparedAnimation animation) {
        }

        default void onTick(int animationTick) {
        }

        default void onLoop() {
        }

        default void onClose(PlaybackStopReason reason) {
        }
    }

    public interface PoseTarget {
        Matrix4fc rootMatrix();
        default RootTransform root() {
            return new RootTransform(Vec3.ZERO, 0, new Matrix4f(rootMatrix()));
        }

        default float orientationYaw() {
            return root().yaw();
        }

        default RootTransform frameRoot() {
            return root();
        }

        default float frameOrientationYaw() {
            return orientationYaw();
        }

        void applyTransform(String nodeId, Transformation transformation, int interpolationDurationTicks);

        void setVisible(String nodeId, boolean visible);

        void setVisible(String nodeId, String attachmentId, boolean visible);

        void applyNbt(String nodeId, String attachmentId, CompoundTag nbt, Set<String> remove);

        void resetAll();
    }

    public record EventOccurrence(
            EmoteAnimation.Event event,
            Identifier animationId,
            int animationTick,
            boolean stopEvent,
            PoseView pose
    ) {
        public EventOccurrence {
            Objects.requireNonNull(event, "event");
            Objects.requireNonNull(animationId, "animationId");
            Objects.requireNonNull(pose, "pose");
        }
    }

    private sealed interface SelectedStep permits SelectedAnimationStep, SelectedWaitStep, SelectedEmptyStep {
    }

    private record SelectedAnimationStep(
            PreparedAnimation animation,
            boolean loopDelayAfter,
            int transitionTicks,
            int stepIndex,
            int repeatIndex
    ) implements SelectedStep {
        private SelectedAnimationStep {
            Objects.requireNonNull(animation, "animation");
            if (transitionTicks < 0) {
                throw new IllegalArgumentException("sequence transition must not be negative");
            }
        }
    }

    private record SelectedWaitStep(int ticks, int stepIndex) implements SelectedStep {
        private SelectedWaitStep {
            if (ticks < 1) {
                throw new IllegalArgumentException("sequence wait must be at least 1 tick");
            }
        }
    }

    private record SelectedEmptyStep(int stepIndex, int repeatIndex) implements SelectedStep {}
}
