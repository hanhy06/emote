package io.github.hanhy06.emote.examples;

import io.github.hanhy06.emote.api.EmoteCallbacks;
import io.github.hanhy06.emote.api.PlaybackContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LightBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.*;

/** Step 0 stays empty until the first weather check selects the tree. */
public final class ChristmasTreeExample implements EmoteCallbacks {
    private static final int CLEAR_STEP = 1;
    private static final int SNOW_STEP = 2;
    private static final Identifier PLAZA_TREE = Identifier.parse("christmas:tree_900cm");
    private static final BlockState LIGHT = Blocks.LIGHT.defaultBlockState().setValue(LightBlock.LEVEL, 11);
    private final Map<LevelChunk, Map<BlockPos, Integer>> lights = new IdentityHashMap<>();

    private record Placement(Map<LevelChunk, List<BlockPos>> byChunk) {}

    public ChristmasTreeExample() {
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            var placed = lights.remove(chunk);
            if (placed == null) return;
            // The chunk is about to be saved. Going through the level could reload it.
            for (BlockPos pos : placed.keySet()) {
                if (chunk.getBlockState(pos) == LIGHT) chunk.setBlockState(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
        });
    }

    @Override
    public void onStart(PlaybackContext context) {
        updateSnow(context);
        if (!(context.getActor().orElse(null) instanceof Marker)) return;

        var level = context.getWorld();
        var base = BlockPos.containing(context.getRootPosition());
        boolean plaza = PLAZA_TREE.equals(context.getScopeEmoteId());
        var from = plaza ? base.offset(-1, 0, -1) : base;
        var to = plaza ? base.offset(1, 6, 1) : base;
        var placement = new Placement(new IdentityHashMap<>());
        context.setUserState(placement);
        for (var cursor : BlockPos.betweenClosed(from, to)) {
            var pos = cursor.immutable();
            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) continue;
            var state = level.getBlockState(pos);
            if (state.is(Blocks.AIR)) {
                if (!level.setBlock(pos, LIGHT, Block.UPDATE_CLIENTS)) continue;
            } else if (state != LIGHT || !lights.getOrDefault(chunk, Map.of()).containsKey(pos)) {
                continue;
            }
            lights.computeIfAbsent(chunk, ignored -> new HashMap<>()).merge(pos, 1, Integer::sum);
            placement.byChunk().computeIfAbsent(chunk, ignored -> new ArrayList<>()).add(pos);
        }
    }

    @Override
    public void onClose(PlaybackContext context) {
        if (!(context.getUserState() instanceof Placement(var byChunk))) return;
        var level = context.getWorld();
        byChunk.forEach((chunk, positions) -> {
            var placed = lights.get(chunk);
            if (placed == null) return;
            var chunkPos = chunk.getPos();
            boolean loaded = level.getChunkSource().getChunkNow(chunkPos.x(), chunkPos.z()) == chunk;
            for (var pos : positions) {
                if (placed.computeIfPresent(pos, (key, count) -> count > 1 ? count - 1 : null) != null) continue;
                if (chunk.getBlockState(pos) != LIGHT) continue;
                if (loaded) level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                else chunk.setBlockState(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
            if (placed.isEmpty()) lights.remove(chunk);
        });
    }

    @Override
    public void onTick(PlaybackContext context) {
        if (context.getScopeElapsedTicks() % 20 == 0) updateSnow(context);
    }

    private static void updateSnow(PlaybackContext context) {
        var pos = BlockPos.containing(context.getRootPosition());
        int step = context.getWorld().precipitationAt(pos) == Biome.Precipitation.SNOW ? SNOW_STEP : CLEAR_STEP;
        if (context.getCursor().stepIndex() != step) context.seekStep(step, 0, 0);
    }
}
