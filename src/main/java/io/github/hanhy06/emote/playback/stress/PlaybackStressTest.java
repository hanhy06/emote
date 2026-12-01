package io.github.hanhy06.emote.playback.stress;

import io.github.hanhy06.emote.EmoteMod;
import io.github.hanhy06.emote.api.animation.EmoteAnimation;
import io.github.hanhy06.emote.content.PreparedAnimation;
import io.github.hanhy06.emote.playback.EmotePlayback;
import io.github.hanhy06.emote.playback.PlaybackScene;
import io.github.hanhy06.emote.playback.RootTransform;
import io.github.hanhy06.emote.playback.VirtualDisplayTracker;
import io.github.hanhy06.emote.playback.molang.MolangQuerySource;
import io.github.hanhy06.emote.skin.model.PlayerSkinRegion;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;
import java.util.random.RandomGenerator;

import static io.github.hanhy06.emote.playback.stress.StressTestTiming.Phase.*;
import static io.github.hanhy06.emote.playback.stress.StressTestTiming.ThreadRole.MAIN;
import static io.github.hanhy06.emote.playback.stress.StressTestTiming.ThreadRole.WORKER;

public final class PlaybackStressTest {
    public static final int DEFAULT_INSTANCE_COUNT = 50;
    public static final int MAX_INSTANCE_COUNT = 1_000;
    static final int MIN_INITIAL_CYCLE_TICK = 80;
    static final int MAX_INITIAL_CYCLE_TICK = 175;
    private static final long RANDOM_SEED = 0xE607EL;

    private final VirtualDisplayTracker displays;
    private @Nullable Session session;
    private @Nullable Session frameSession;
    private List<StressTestInstance> frameInstances = List.of();

    public PlaybackStressTest(VirtualDisplayTracker displays) {
        this.displays = displays;
    }

    public StartResult start(
        ServerLevel level,
        Vec3 origin,
        float yaw,
        List<PreparedAnimation> animations,
        int durationServerTicks,
        int instanceCount,
        @Nullable Map<String, Map<PlayerSkinRegion, String>> preparedSkin,
        Consumer<PlaybackStressTestReport> completion
    ) {
        if (animations.isEmpty()) {
            throw new IllegalArgumentException("At least one emote is required for a stress test");
        }
        if (instanceCount < 1 || instanceCount > MAX_INSTANCE_COUNT) {
            throw new IllegalArgumentException("Stress-test instance count is out of range: " + instanceCount);
        }
        if (durationServerTicks < 1) {
            throw new IllegalArgumentException("Stress-test duration must be at least one tick");
        }

        Random random = new Random(RANDOM_SEED);
        List<PreparedAnimation> selectedAnimations = createRandomizedSelection(animations, random, instanceCount);
        return startSelection(
            level, origin, yaw, selectedAnimations, durationServerTicks, preparedSkin, completion, random
        );
    }

    public StartResult startByDisplayCount(
        ServerLevel level,
        Vec3 origin,
        float yaw,
        List<PreparedAnimation> animations,
        int durationServerTicks,
        int targetDisplayEntityCount,
        @Nullable Map<String, Map<PlayerSkinRegion, String>> preparedSkin,
        Consumer<PlaybackStressTestReport> completion
    ) {
        if (animations.isEmpty()) {
            throw new IllegalArgumentException("At least one emote is required for a stress test");
        }
        if (targetDisplayEntityCount < 1) {
            throw new IllegalArgumentException("Stress-test display count must be positive");
        }
        Random random = new Random(RANDOM_SEED);
        List<PreparedAnimation> selectedAnimations = createDisplayLimitedSelection(
            animations, random, targetDisplayEntityCount, PreparedAnimation::displayEntityCount
        );
        if (selectedAnimations.isEmpty()) {
            throw new IllegalArgumentException("No registered emote fits within the requested display count: " + targetDisplayEntityCount);
        }
        return startSelection(
            level, origin, yaw, selectedAnimations, durationServerTicks, preparedSkin, completion, random
        );
    }

    private StartResult startSelection(
        ServerLevel level,
        Vec3 origin,
        float yaw,
        List<PreparedAnimation> selectedAnimations,
        int durationServerTicks,
        @Nullable Map<String, Map<PlayerSkinRegion, String>> preparedSkin,
        Consumer<PlaybackStressTestReport> completion,
        Random random
    ) {
        if (durationServerTicks < 1) {
            throw new IllegalArgumentException("Stress-test duration must be at least one tick");
        }

        stop();
        StressTestTiming timing = new StressTestTiming();
        timing.begin(SETUP);
        int startedServerTick = EmoteMod.SERVER.getTickCount();
        long baselineServerTickNanos = EmoteMod.SERVER.getAverageTickTimeNanos();
        int instanceCount = selectedAnimations.size();
        List<StressTestInstance> instances = new ArrayList<>(instanceCount);
        int displayEntityCount = 0;
        try {
            for (int index = 0; index < instanceCount; index++) {
                PreparedAnimation animation = selectedAnimations.get(index);
                PlaybackScene scene = PlaybackScene.create(
                    level, RootTransform.create(gridPosition(origin, index, instanceCount), yaw),
                    animation, this.displays
                );
                EmotePlayback playback = new EmotePlayback(animation, MolangQuerySource.EMPTY, random);
                instances.add(new StressTestInstance(animation, scene, playback, initialCycleTick(random, index)));
                if (preparedSkin != null) scene.setSkins(preparedSkin);
                scene.applyAnimationSkin(animation.id());
                displayEntityCount += scene.displayEntityCount();
            }
        } catch (RuntimeException exception) {
            try {
                instances.forEach(StressTestInstance::close);
            } finally {
                timing.finish();
            }
            throw exception;
        } finally {
            timing.end(SETUP);
        }

        this.session = new Session(
            instances,
            instanceCount,
            displayEntityCount,
            durationServerTicks,
            completion,
            timing,
            startedServerTick,
            baselineServerTickNanos
        );
        return new StartResult(instances.size(), displayEntityCount);
    }

    public @Nullable PlaybackStressTestReport stop() {
        Session current = this.session;
        this.session = null;
        if (current == null) return null;
        current.timing.begin(CLEANUP);
        long[] phaseDurationsNanos;
        try {
            current.instances.forEach(StressTestInstance::close);
        } finally {
            phaseDurationsNanos = current.timing.finish();
        }
        return current.createReport(phaseDurationsNanos);
    }

    public int displayEntityCount() {
        Session current = this.session;
        if (current == null) {
            return 0;
        }
        return current.activeDisplayEntities;
    }

    public void stopById(String id) {
        Session current = this.session;
        if (current == null) {
            return;
        }

        current.instances.removeIf(instance -> {
            if (!instance.animation.id().equals(id)) {
                return false;
            }
            current.closeInstance(instance);
            return true;
        });
    }

    public boolean prepareTick() {
        if (this.frameSession != null) throw new IllegalStateException("Previous stress-test tick has not finished");
        Session current = this.session;
        if (current == null) return false;
        this.frameSession = current;
        List<StressTestInstance> frames = new ArrayList<>();
        current.timing.begin(MAIN);
        try {
            Iterator<StressTestInstance> iterator = current.instances.iterator();
            while (iterator.hasNext()) {
                StressTestInstance instance = iterator.next();
                instance.frame = null;
                instance.frameError = null;
                instance.frameApplied = false;
                try {
                    instance.scene.preparePlacement(instance.scene.root(), 0);
                    if (instance.restart) {
                        instance.playback = new EmotePlayback(instance.animation, MolangQuerySource.EMPTY, RandomGenerator.getDefault());
                        instance.frame = instance.playback.prepareStart(instance.scene);
                        instance.restart = false;
                    } else if (!instance.sceneAdded) {
                        instance.frame = prepareInitialFrame(
                            instance.playback, instance.scene, instance.animation.model(), instance.initialCycleTick
                        );
                    } else {
                        instance.frame = instance.playback.prepareAdvance();
                    }
                    frames.add(instance);
                } catch (RuntimeException exception) {
                    EmoteMod.LOGGER.warn("Failed to prepare stress test emote {}", instance.animation.id(), exception);
                    current.closeInstance(instance);
                    iterator.remove();
                    current.failedInstances++;
                }
            }
            this.frameInstances = List.copyOf(frames);
            return !frames.isEmpty();
        } finally {
            current.timing.end(MAIN);
        }
    }

    public void calculateFrames() {
        Session current = this.frameSession;
        if (current == null) return;
        current.timing.begin(WORKER);
        try {
            for (StressTestInstance instance : this.frameInstances) {
                try {
                    instance.frame.calculate();
                } catch (RuntimeException exception) {
                    instance.frameError = exception;
                }
            }
        } finally {
            current.timing.end(WORKER);
        }
    }

    public void failFrames(RuntimeException exception) {
        for (StressTestInstance instance : this.frameInstances) instance.frameError = exception;
    }

    public void applyFrames() {
        Session current = this.frameSession;
        if (current == null) return;
        current.timing.begin(MAIN);
        try {
            for (StressTestInstance instance : this.frameInstances) {
                if (current != this.session || !instance.active || instance.frameError != null) {
                    instance.frame.discard();
                    if (current == this.session && instance.active && instance.frameError != null) {
                        failInstance(current, instance, instance.frameError);
                    }
                    continue;
                }
                try {
                    instance.scene.applyPlacement();
                    instance.frame.apply();
                    instance.frameApplied = true;
                    if (!instance.sceneAdded) {
                        instance.scene.add();
                        instance.sceneAdded = true;
                    }
                } catch (RuntimeException exception) {
                    if (!instance.frameApplied) instance.frame.discard();
                    failInstance(current, instance, exception);
                }
            }
        } finally {
            current.timing.end(MAIN);
        }
    }

    private void failInstance(Session current, StressTestInstance instance, RuntimeException exception) {
        EmoteMod.LOGGER.warn("Failed to run stress test emote {}", instance.animation.id(), exception);
        current.closeInstance(instance);
        current.instances.remove(instance);
        current.failedInstances++;
    }

    public void discardFrames() {
        for (StressTestInstance instance : this.frameInstances) {
            if (!instance.frameApplied) instance.frame.discard();
        }
        releaseFrames();
    }

    public void tick(long endTickStartNanos) {
        Session current = this.frameSession;
        if (current == null || current != this.session) {
            releaseFrames();
            return;
        }
        current.timing.begin(MAIN);
        try {
            for (StressTestInstance instance : this.frameInstances) {
                if (!instance.active || !instance.frameApplied) continue;
                try {
                    instance.frame.dispatchEvents();
                    instance.restart = instance.frame.result() == EmotePlayback.AdvanceResult.FINISHED;
                } catch (RuntimeException exception) {
                    failInstance(current, instance, exception);
                }
            }
        } finally {
            current.timing.end(MAIN);
            current.recordProcessing();
            releaseFrames();
        }
        if (current != this.session) return;
        current.recordCompletedServerTick(System.nanoTime() - endTickStartNanos);
        current.completedServerTicks++;
        if (current.completedServerTicks >= current.durationServerTicks) {
            PlaybackStressTestReport report = stop();
            if (report != null) current.completion.accept(report);
        }
    }

    private void releaseFrames() {
        for (StressTestInstance instance : this.frameInstances) instance.frame = null;
        this.frameInstances = List.of();
        this.frameSession = null;
    }

    static Vec3 gridPosition(Vec3 origin, int index, int instanceCount) {
        int gridSize = (int) Math.ceil(Math.sqrt(instanceCount));
        int column = index % gridSize;
        int row = index / gridSize;
        double halfSpan = (gridSize - 1) / 2.0D;
        return origin.add(column - halfSpan, 0.0D, row - halfSpan);
    }

    static <T> List<T> createRandomizedSelection(List<T> values, Random random, int instanceCount) {
        if (values.isEmpty()) {
            throw new IllegalArgumentException("Cannot select from an empty list");
        }

        List<T> deck = new ArrayList<>(values);
        List<T> selection = new ArrayList<>(instanceCount);
        while (selection.size() < instanceCount) {
            Collections.shuffle(deck, random);
            int copyCount = Math.min(deck.size(), instanceCount - selection.size());
            selection.addAll(deck.subList(0, copyCount));
        }
        return List.copyOf(selection);
    }

    static <T> List<T> createDisplayLimitedSelection(
        List<T> values,
        Random random,
        int displayLimit,
        ToIntFunction<T> displayCount
    ) {
        if (values.isEmpty()) throw new IllegalArgumentException("Cannot select from an empty list");
        List<T> deck = new ArrayList<>(values);
        List<T> selection = new ArrayList<>();
        int selectedDisplays = 0;
        boolean added;
        do {
            Collections.shuffle(deck, random);
            added = false;
            for (T value : deck) {
                int valueDisplays = displayCount.applyAsInt(value);
                if (valueDisplays <= 0
                    || selection.size() >= MAX_INSTANCE_COUNT
                    || selectedDisplays + (long) valueDisplays > displayLimit) {
                    continue;
                }
                selection.add(value);
                selectedDisplays += valueDisplays;
                added = true;
            }
        } while (added && selection.size() < MAX_INSTANCE_COUNT);
        return List.copyOf(selection);
    }

    static int initialCycleTick(Random random, int index) {
        return switch (index) {
            case 0 -> MIN_INITIAL_CYCLE_TICK;
            case 1 -> MAX_INITIAL_CYCLE_TICK;
            default -> random.nextInt(MIN_INITIAL_CYCLE_TICK, MAX_INITIAL_CYCLE_TICK + 1);
        };
    }

    private EmotePlayback.Frame prepareInitialFrame(
        EmotePlayback playback,
        EmotePlayback.PoseTarget target,
        EmoteAnimation animation,
        int requestedCycleTick
    ) {
        int initialCycleTick = requestedCycleTick;
        if (animation.settings().playback().mode() == EmoteAnimation.PlaybackMode.ONCE
            || animation.settings().playback().mode() == EmoteAnimation.PlaybackMode.HOLD) {
            initialCycleTick = Math.clamp(
                initialCycleTick,
                0,
                Math.max(0, animation.clip().durationTicks() - 1)
            );
        }
        return playback.prepareStartAtCyclePhase(target, initialCycleTick);
    }

    public record StartResult(int instanceCount, int displayEntityCount) {
    }

    private static final class Session {
        private final List<StressTestInstance> instances;
        private final int requestedInstances;
        private final int peakDisplayEntities;
        private final int durationServerTicks;
        private final Consumer<PlaybackStressTestReport> completion;
        private final StressTestTiming timing;
        private final int startedServerTick;
        private final long baselineAverageServerTickNanos;

        private int lastSampledServerTick = Integer.MIN_VALUE;
        private int activeDisplayEntities;
        private int completedServerTicks;
        private int failedInstances;
        private int serverTickSamples;
        private long serverTickNanos;
        private long maximumServerTickNanos;
        private final List<Long> serverTickNanosSamples = new ArrayList<>();
        private int processingSamples;
        private long mainProcessingNanos;
        private long maximumMainProcessingNanos;
        private long workerProcessingNanos;
        private long maximumWorkerProcessingNanos;

        private Session(
            List<StressTestInstance> instances,
            int requestedInstances,
            int peakDisplayEntities,
            int durationServerTicks,
            Consumer<PlaybackStressTestReport> completion,
            StressTestTiming timing,
            int startedServerTick,
            long baselineAverageServerTickNanos
        ) {
            this.instances = instances;
            this.requestedInstances = requestedInstances;
            this.peakDisplayEntities = peakDisplayEntities;
            this.durationServerTicks = durationServerTicks;
            this.completion = completion;
            this.activeDisplayEntities = peakDisplayEntities;
            this.timing = timing;
            this.startedServerTick = startedServerTick;
            this.baselineAverageServerTickNanos = baselineAverageServerTickNanos;
        }

        private void closeInstance(StressTestInstance instance) {
            instance.close();
            this.activeDisplayEntities -= instance.scene.displayEntityCount();
        }

        private void recordProcessing() {
            long mainNanos = this.timing.nanos(MAIN);
            long workerNanos = this.timing.nanos(WORKER);
            this.processingSamples++;
            this.maximumMainProcessingNanos = Math.max(this.maximumMainProcessingNanos, mainNanos - this.mainProcessingNanos);
            this.maximumWorkerProcessingNanos = Math.max(this.maximumWorkerProcessingNanos, workerNanos - this.workerProcessingNanos);
            this.mainProcessingNanos = mainNanos;
            this.workerProcessingNanos = workerNanos;
        }

        private void recordCompletedServerTick(long endTickDurationNanos) {
            int completedServerTick = EmoteMod.SERVER.getTickCount();
            if (completedServerTick < this.startedServerTick || completedServerTick == this.lastSampledServerTick) {
                return;
            }

            long[] tickTimesNanos = EmoteMod.SERVER.getTickTimesNanos();
            long serverTickDurationNanos = tickTimesNanos[Math.floorMod(completedServerTick, tickTimesNanos.length)] + endTickDurationNanos;
            this.lastSampledServerTick = completedServerTick;
            if (serverTickDurationNanos <= 0L) {
                return;
            }
            this.serverTickSamples++;
            this.serverTickNanos += serverTickDurationNanos;
            this.maximumServerTickNanos = Math.max(this.maximumServerTickNanos, serverTickDurationNanos);
            this.serverTickNanosSamples.add(serverTickDurationNanos);
        }

        private PlaybackStressTestReport createReport(long[] phaseDurationsNanos) {
            if (this.timing.nanos(MAIN) > this.mainProcessingNanos || this.timing.nanos(WORKER) > this.workerProcessingNanos) recordProcessing();
            double baselineMspt = nanosToMillis(this.baselineAverageServerTickNanos);
            double averageMspt = this.serverTickSamples == 0
                ? baselineMspt
                : nanosToMillis(this.serverTickNanos) / this.serverTickSamples;
            double maximumMspt = this.serverTickSamples == 0
                ? baselineMspt
                : nanosToMillis(this.maximumServerTickNanos);
            double percentile95Mspt = this.serverTickSamples == 0
                ? baselineMspt
                : nanosToMillis(percentile95(this.serverTickNanosSamples));
            double averageMainProcessingMillis = this.processingSamples == 0
                ? 0.0D
                : nanosToMillis(this.mainProcessingNanos) / this.processingSamples;
            double averageWorkerProcessingMillis = this.processingSamples == 0
                ? 0.0D
                : nanosToMillis(this.workerProcessingNanos) / this.processingSamples;
            return new PlaybackStressTestReport(
                this.requestedInstances,
                this.instances.size(),
                this.peakDisplayEntities,
                this.failedInstances,
                this.completedServerTicks,
                Arrays.stream(phaseDurationsNanos).sum() / 1_000_000_000.0D,
                nanosToMillis(phaseDurationsNanos[SETUP.ordinal()]),
                nanosToMillis(phaseDurationsNanos[CLEANUP.ordinal()]),
                baselineMspt,
                averageMspt,
                percentile95Mspt,
                maximumMspt,
                phaseDurationsNanos[EMOTE.ordinal()] / 1_000_000_000.0D,
                averageMainProcessingMillis,
                nanosToMillis(this.maximumMainProcessingNanos),
                averageWorkerProcessingMillis,
                nanosToMillis(this.maximumWorkerProcessingNanos)
            );
        }

        private static long percentile95(List<Long> samples) {
            if (samples.isEmpty()) {
                return 0L;
            }

            List<Long> sorted = new ArrayList<>(samples);
            sorted.sort(Long::compareTo);
            int percentileIndex = Math.max(0, (int) Math.ceil(sorted.size() * 0.95D) - 1);
            return sorted.get(percentileIndex);
        }

        private static double nanosToMillis(long durationNanos) {
            return durationNanos / 1_000_000.0D;
        }
    }

    private static final class StressTestInstance {
        private final PreparedAnimation animation;
        private final PlaybackScene scene;

        private EmotePlayback playback;
        private final int initialCycleTick;
        private EmotePlayback.@Nullable Frame frame;
        private @Nullable RuntimeException frameError;
        private boolean active = true;
        private boolean sceneAdded;
        private boolean restart;
        private boolean frameApplied;

        private StressTestInstance(PreparedAnimation animation, PlaybackScene scene, EmotePlayback playback, int initialCycleTick) {
            this.animation = animation;
            this.scene = scene;
            this.playback = playback;
            this.initialCycleTick = initialCycleTick;
        }

        private void close() {
            this.active = false;
            if (this.frame != null) this.frame.cancelEvents();
            this.scene.close();
        }
    }
}
