package io.github.hanhy06.emote.playback.stress;

public record PlaybackStressTestReport(
    int requestedInstances,
    int activeInstances,
    int peakDisplayEntities,
    int failedInstances,
    int completedTicks,
    double elapsedSeconds,
    double creationMillis,
    double cleanupMillis,
    double baselineMspt,
    double averageMspt,
    double percentile95Mspt,
    double maximumMspt,
    double emoteProcessingSeconds,
    double averageMainProcessingMillis,
    double maximumMainProcessingMillis,
    double averageWorkerProcessingMillis,
    double maximumWorkerProcessingMillis
) {
    public long[] durationTenths() {
        double setupSeconds = this.creationMillis / 1_000.0D;
        double cleanupSeconds = this.cleanupMillis / 1_000.0D;
        double serverAndIdleSeconds = Math.max(0.0D, this.elapsedSeconds - setupSeconds - this.emoteProcessingSeconds - cleanupSeconds);
        double[] phaseSeconds = {setupSeconds, this.emoteProcessingSeconds, serverAndIdleSeconds, cleanupSeconds};
        long[] phaseTenths = new long[phaseSeconds.length];
        long totalTenths = Math.round(this.elapsedSeconds * 10.0D);
        long previousBoundaryTenths = 0;
        double cumulativeSeconds = 0.0D;
        for (int phaseIndex = 0; phaseIndex < phaseSeconds.length; phaseIndex++) {
            cumulativeSeconds += phaseSeconds[phaseIndex];
            long cumulativeBoundaryTenths = phaseIndex == phaseSeconds.length - 1
                ? totalTenths
                : Math.clamp(Math.round(cumulativeSeconds * 10.0D), previousBoundaryTenths, totalTenths);
            phaseTenths[phaseIndex] = cumulativeBoundaryTenths - previousBoundaryTenths;
            previousBoundaryTenths = cumulativeBoundaryTenths;
        }
        return phaseTenths;
    }

    public double runtimeSeconds() {
        return Math.max(0.0D, this.elapsedSeconds - this.creationMillis / 1_000.0D - this.cleanupMillis / 1_000.0D);
    }

    public double observedTps() {
        double elapsedRuntimeSeconds = runtimeSeconds();
        return elapsedRuntimeSeconds == 0.0D ? 0.0D : this.completedTicks / elapsedRuntimeSeconds;
    }
}
