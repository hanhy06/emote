package io.github.hanhy06.emote.api;

import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.Objects;

/**
 * Root position and orientation used to place playback in the world.
 *
 * @param mode actor placement resolves its transform from the actor; external placement uses position and yaw
 * @param position finite absolute world position in blocks, validated even in {@link Mode#ACTOR} mode
 * @param yaw finite world yaw in degrees, validated and wrapped to {@code [-180, 180)} even in {@link Mode#ACTOR} mode
 */
public record PlaybackPlacement(Mode mode, Vec3 position, float yaw) {
    /** Whether playback follows its actor or uses an externally supplied world transform. */
    public enum Mode { ACTOR, EXTERNAL }

    public PlaybackPlacement {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(position, "position");
        if (!Double.isFinite(position.x) || !Double.isFinite(position.y) || !Double.isFinite(position.z) || !Float.isFinite(yaw)) {
            throw new IllegalArgumentException("Placement position and yaw must be finite");
        }
        yaw = Mth.wrapDegrees(yaw);
    }

    /** Creates actor-relative placement; the zero position and yaw are placeholders resolved from the actor. */
    public static PlaybackPlacement actor() {
        return new PlaybackPlacement(Mode.ACTOR, Vec3.ZERO, 0);
    }

    public static PlaybackPlacement external(Vec3 position, float yaw) {
        return new PlaybackPlacement(Mode.EXTERNAL, position, yaw);
    }
}
