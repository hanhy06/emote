package io.github.hanhy06.emote.examples;

import io.github.hanhy06.emote.api.EmoteCallbacks;
import io.github.hanhy06.emote.api.PlaybackContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

public final class DigInExample implements EmoteCallbacks {
    @Override
    public void onStart(PlaybackContext context) {
        BlockState ground = context.getActor().map(Entity::getBlockStateOn)
            .orElseGet(() -> context.getWorld().getBlockState(BlockPos.containing(context.getRootPosition().add(0, -0.01, 0))));
        if (ground.getRenderShape() != RenderShape.MODEL) ground = Blocks.GRASS_BLOCK.defaultBlockState();
        context.setDisplay(context.getPayload(), ground);
        context.setUserState(ground);
    }

    @Override
    public void onTick(PlaybackContext context) {
        Integer tick = context.getAnimationTick();
        if (tick == null) return;
        int particles;
        switch (tick) {
            case 28, 39 -> particles = 18;
            case 49, 53, 57, 61 -> particles = 14;
            case 65 -> particles = 28;
            default -> { return; }
        }

        BlockState ground = (BlockState) context.getUserState();
        var level = context.getWorld();
        Vec3 surface = context.getRootPosition().add(0, 0.08, 0);
        Vec3 origin = tick < 49 ? context.getNodeWorldPosition("shovel_tip").orElseThrow() : surface;
        level.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, ground), origin.x, surface.y, origin.z,
            particles, 0.16, 0.05, 0.16, 0.14);
        var sounds = ground.getSounds(level);
        var sound = tick == 65 ? sounds.breakSound() : sounds.hitSound();
        float pitch = tick == 65 ? 0.85F : tick >= 49 ? 1.18F : 1.0F;
        sound.ifPresent(event -> level.playSound(null, origin.x, surface.y, origin.z, event, SoundSource.BLOCKS, 0.8F, sounds.pitch() * pitch));
    }
}
