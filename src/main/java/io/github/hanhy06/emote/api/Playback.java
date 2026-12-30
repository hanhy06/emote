package io.github.hanhy06.emote.api;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Optional;
import java.util.UUID;

/**
 * A live session handle; use it on the server thread while the server is running.
 * A successful play request starts as PENDING and becomes RUNNING after its first frame is applied.
 * Use {@link #snapshot()} to retain playback data without retaining a live view.
 */
public interface Playback {
    UUID getSessionId();

    Identifier getEmoteId();

    EmoteInfo getEmote();

    PlaybackState getState();

    /** Returns whether the session is pending or running; closing sessions are already inactive. */
    boolean isActive();

    /** Empty until closing begins; the reason remains available after the session closes. */
    Optional<PlaybackStopReason> getStopReason();

    /**
     * Returns the number of playback ticks applied since this session started.
     * This count starts at zero and does not rewind when seeking or looping.
     */
    long getElapsedTicks();

    /**
     * Returns the current position in the playback timeline, in ticks, or {@code null} before the first frame is applied.
     * The timeline includes start delays, transitions, waits and loop delays. Sequence repetitions advance through
     * the expanded timeline; a looping Animation returns to its loop start, including the start-delay offset.
     * This position follows playback progress independently of a custom Animation clock.
     */
    @Nullable Integer getTimelineTick();

    /**
     * Returns the active Animation's clip position, in ticks, or {@code null} outside an Animation segment.
     * This value follows the clip's clock, including a custom Molang clock, and excludes delays and transitions.
     */
    @Nullable Integer getAnimationTick();

    /**
     * Returns the current segment, Sequence step and active Animation, or {@code null} before the first frame is applied.
     * {@link PlaybackCursor#segmentTick()} is the playback position within the current segment: it starts at zero
     * on entry and advances independently of the Animation's clip clock.
     */
    @Nullable PlaybackCursor getCursor();

    /**
     * Returns the currently resolved timeline, or {@code null} before the first frame is applied.
     * Segment bounds use timeline ticks, with inclusive starts and exclusive ends. Its duration includes all delays,
     * transitions and waits, and is {@code null} while the end is unknown or playback is indefinite, such as LOOP or HOLD.
     * The Animation's declared clip duration remains available separately through its clip data.
     */
    @Nullable PlaybackTimeline getTimeline();

    MinecraftServer getServer();

    ServerLevel getWorld();

    PlaybackPlacement getPlacement();

    Vec3 getRootPosition();

    /** Returns the primary actor, named {@code actor}; actorless playback returns empty. */
    Optional<Entity> getActor();

    /** Returns a bound actor, or empty if the name is unknown or the entity has been removed. */
    Optional<Entity> getActor(String name);

    /**
     * Returns the node's transformed origin in absolute world coordinates, including nodes without attachments.
     * Empty before a pose is available or when the node is unknown.
     */
    Optional<Vec3> getNodeWorldPosition(String nodeId);

    /** Begins closing with the manual reason; returns whether this call stopped an active session. */
    boolean stop();

    /** Begins closing with the supplied reason; callbacks and display cleanup run in deferred playback cleanup. */
    boolean stop(PlaybackStopReason reason);

    /**
     * Queues a move to a position in the resolved timeline, including delay, wait and transition segments.
     * Elapsed ticks are preserved. A custom Animation clock requires {@link #seekAnimation(int)} or
     * {@link #seekStep(int, int, int)} when the requested timeline position cannot be reconstructed.
     *
     * @return whether the move was queued; server-synchronized playback cannot be moved
     * @throws IllegalArgumentException if the position is negative, outside the known timeline or cannot be reconstructed
     */
    boolean seekTimeline(int timelineTick);

    /**
     * Queues a move within the active Animation's clip. Timeline position, segment progress and elapsed ticks are
     * preserved; the segment's remaining duration is recalculated from the new clip position when possible.
     *
     * @return whether the move was queued; returns {@code false} outside an Animation segment or when seeking is unavailable
     * @throws IllegalArgumentException if the clip position is outside the Animation's declared duration
     */
    boolean seekAnimation(int animationTick);

    /**
     * Queues a move to a zero-based Sequence step and repetition, at the requested Animation clip position.
     * An {@code emote:empty} step requires an Animation tick of zero. Elapsed ticks are preserved.
     *
     * @return whether the move was queued; returns {@code false} when seeking is unavailable
     * @throws IllegalArgumentException if the step, repetition or clip position does not identify a valid destination
     */
    boolean seekStep(int stepIndex, int repeatIndex, int animationTick);

    /**
     * Queues a root placement change without restarting; returns false for an inactive session.
     * Actor placement resumes following the actor and throws {@link IllegalArgumentException} if no actor placement exists.
     */
    boolean setPlacement(PlaybackPlacement placement);

    /**
     * Replaces the content of an existing block display in this session. Hidden displays stay hidden.
     * Later animation NBT can overwrite the change. All setDisplay overloads follow the same rules.
     *
     * @return false if the session is inactive
     * @throws IllegalArgumentException if the target is missing or has the wrong display type
     */
    boolean setDisplay(String nodeId, String attachmentId, BlockState state);

    /** Replaces an item display's stack while preserving its display context. */
    boolean setDisplay(String nodeId, String attachmentId, ItemStack item);

    /** Replaces a text display's component, resolving it in the display's world. */
    boolean setDisplay(String nodeId, String attachmentId, Component text);

    /** Updates the block attachment named {@code display}. */
    default boolean setDisplay(String nodeId, BlockState state) {
        return setDisplay(nodeId, "display", state);
    }

    /** Updates the item attachment named {@code display}. */
    default boolean setDisplay(String nodeId, ItemStack item) {
        return setDisplay(nodeId, "display", item);
    }

    /** Updates the text attachment named {@code display}. */
    default boolean setDisplay(String nodeId, Component text) {
        return setDisplay(nodeId, "display", text);
    }

    /** Captures the current state and pose position; the returned data does not advance with this session. */
    PlaybackInfo snapshot();
}
