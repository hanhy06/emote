package io.github.hanhy06.emote.examples;

import io.github.hanhy06.emote.api.EmoteCallbacks;
import io.github.hanhy06.emote.api.PlaybackContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.SharedConstants;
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
    private static final int HEAVY_SNOW_STEP = 4;
    private static final Identifier PLAZA_TREE = Identifier.parse("christmas:tree_900cm");
    private static final BlockState LIGHT = Blocks.LIGHT.defaultBlockState().setValue(LightBlock.LEVEL, 11);
    private static final BlockState PLAZA_LIGHT = Blocks.LIGHT.defaultBlockState().setValue(LightBlock.LEVEL, LightBlock.MAX_LEVEL);
    private final Map<LevelChunk, Map<BlockPos, PlacedLight>> lights = new IdentityHashMap<>();

    private static final class PlacedLight {
        final BlockState state;
        int users;

        PlacedLight(BlockState state) { this.state = state; }
    }

    private static final class TreeState {
        final Map<LevelChunk, List<BlockPos>> byChunk = new IdentityHashMap<>();
        boolean snowing;
        long nextChange;
    }

    public ChristmasTreeExample() {
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
            var placed = lights.remove(chunk);
            if (placed == null) return;
            // The chunk is about to be saved. Going through the level could reload it.
            placed.forEach((pos, light) -> {
                if (chunk.getBlockState(pos) == light.state) chunk.setBlockState(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            });
        });
    }

    @Override
    public void onStart(PlaybackContext context) {
        var tree = new TreeState();
        context.setUserState(tree);
        updateSnow(context, tree);
        if (!(context.getActor().orElse(null) instanceof Marker)) return;

        var level = context.getWorld();
        var base = BlockPos.containing(context.getRootPosition());
        boolean plaza = PLAZA_TREE.equals(context.getScopeEmoteId());
        var light = plaza ? PLAZA_LIGHT : LIGHT;
        var from = plaza ? base.offset(-1, 2, -1) : base;
        var to = plaza ? base.offset(1, 8, 1) : base;
        for (var cursor : BlockPos.betweenClosed(from, to)) {
            var pos = cursor.immutable();
            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) continue;
            var state = level.getBlockState(pos);
            if (state.is(Blocks.AIR)) {
                if (!level.setBlock(pos, light, Block.UPDATE_CLIENTS)) continue;
            } else if (state != light || !lights.getOrDefault(chunk, Map.of()).containsKey(pos)) {
                continue;
            }
            lights.computeIfAbsent(chunk, ignored -> new HashMap<>()).computeIfAbsent(pos, ignored -> new PlacedLight(light)).users++;
            tree.byChunk.computeIfAbsent(chunk, ignored -> new ArrayList<>()).add(pos);
        }
    }

    @Override
    public void onClose(PlaybackContext context) {
        if (!(context.getUserState() instanceof TreeState tree)) return;
        var level = context.getWorld();
        tree.byChunk.forEach((chunk, positions) -> {
            var placed = lights.get(chunk);
            if (placed == null) return;
            var chunkPos = chunk.getPos();
            boolean loaded = level.getChunkSource().getChunkNow(chunkPos.x(), chunkPos.z()) == chunk;
            for (var pos : positions) {
                var light = placed.get(pos);
                if (--light.users > 0) continue;
                placed.remove(pos);
                if (chunk.getBlockState(pos) != light.state) continue;
                if (loaded) level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                else chunk.setBlockState(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
            if (placed.isEmpty()) lights.remove(chunk);
        });
    }

    @Override
    public void onTick(PlaybackContext context) {
        if (context.getScopeElapsedTicks() % SharedConstants.TICKS_PER_SECOND == 0) updateSnow(context, (TreeState) context.getUserState());
    }

    private static void updateSnow(PlaybackContext context, TreeState tree) {
        var pos = BlockPos.containing(context.getRootPosition());
        boolean snowing = context.getWorld().precipitationAt(pos) == Biome.Precipitation.SNOW;
        int current = context.getCursor().stepIndex();
        int step = snowing ? SNOW_STEP : CLEAR_STEP;
        if (PLAZA_TREE.equals(context.getScopeEmoteId())) {
            long now = context.getScopeElapsedTicks();
            int interval = (snowing ? 3 : 5) * SharedConstants.TICKS_PER_MINUTE;
            if (tree.snowing != snowing || current == 0) {
                tree.snowing = snowing;
                tree.nextChange = now + interval;
            }
            if (current >= SNOW_STEP) {
                step = current;
                if (now >= tree.nextChange) {
                    step = snowing ? Math.min(current + 1, HEAVY_SNOW_STEP) : current - 1;
                    tree.nextChange = now + interval;
                }
            }
        }
        if (current != step) context.seekStep(step, 0, 0);
    }
}
