package io.github.hanhy06.emote.playback.stress;

import java.util.function.LongSupplier;

final class StressTestTiming {
    // Earlier phases own overlapping wall time; parallel work is never added twice.
    enum Phase { SETUP, CLEANUP, EMOTE, SERVER_IDLE }
    enum ThreadRole { MAIN, WORKER }

    private final LongSupplier clock;
    private final int[] activePhaseCounts = new int[Phase.values().length];
    private final long[] phaseDurationsNanos = new long[Phase.values().length];
    private final int[] activeThreadCounts = new int[ThreadRole.values().length];
    private final long[] threadDurationsNanos = new long[ThreadRole.values().length];
    private long lastUpdateNanos;
    private boolean finished;

    StressTestTiming() { this(System::nanoTime); }

    StressTestTiming(LongSupplier clock) {
        this.clock = clock;
        this.lastUpdateNanos = clock.getAsLong();
    }

    synchronized void begin(Phase phase) {
        if (this.finished) return;
        update(this.clock.getAsLong());
        this.activePhaseCounts[phase.ordinal()]++;
    }

    synchronized void end(Phase phase) {
        if (this.finished) return;
        update(this.clock.getAsLong());
        this.activePhaseCounts[phase.ordinal()]--;
    }

    synchronized void begin(ThreadRole thread) {
        if (this.finished) return;
        update(this.clock.getAsLong());
        this.activePhaseCounts[Phase.EMOTE.ordinal()]++;
        this.activeThreadCounts[thread.ordinal()]++;
    }

    synchronized void end(ThreadRole thread) {
        if (this.finished) return;
        update(this.clock.getAsLong());
        this.activePhaseCounts[Phase.EMOTE.ordinal()]--;
        this.activeThreadCounts[thread.ordinal()]--;
    }

    synchronized long nanos(ThreadRole thread) {
        if (!this.finished) update(this.clock.getAsLong());
        return this.threadDurationsNanos[thread.ordinal()];
    }

    synchronized long[] finish() {
        if (!this.finished) {
            update(this.clock.getAsLong());
            this.finished = true;
        }
        return this.phaseDurationsNanos.clone();
    }

    private void update(long nowNanos) {
        int phaseIndex = Phase.SERVER_IDLE.ordinal();
        for (int candidatePhaseIndex = 0; candidatePhaseIndex < phaseIndex; candidatePhaseIndex++) {
            if (this.activePhaseCounts[candidatePhaseIndex] > 0) {
                phaseIndex = candidatePhaseIndex;
                break;
            }
        }
        this.phaseDurationsNanos[phaseIndex] += nowNanos - this.lastUpdateNanos;
        for (int threadIndex = 0; threadIndex < this.activeThreadCounts.length; threadIndex++) {
            if (this.activeThreadCounts[threadIndex] > 0) {
                this.threadDurationsNanos[threadIndex] += nowNanos - this.lastUpdateNanos;
            }
        }
        this.lastUpdateNanos = nowNanos;
    }
}
