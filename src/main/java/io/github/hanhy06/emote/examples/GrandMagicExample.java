package io.github.hanhy06.emote.examples;

import io.github.hanhy06.emote.api.EmoteCallbacks;
import io.github.hanhy06.emote.api.PlaybackContext;
import net.minecraft.core.particles.TrailParticleOption;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

public final class GrandMagicExample implements EmoteCallbacks {
    private static final int AQUA = 0x39EBFF;
    private static final int GOLD = 0xFFD479;
    private static final int WHITE = 0xEDFFFF;
    private static final double SECTOR = Math.PI / 4;
    private static final int IMPACT = 81;

    @Override
    public void onTick(PlaybackContext context) {
        Integer tick = context.getAnimationTick();
        if (tick == null || tick < 10 || tick > IMPACT + 3) return;
        ServerLevel level = context.getWorld();
        Vec3 center = context.getRootPosition().add(0, 0.12, 0);

        if (tick >= IMPACT) {
            // Stagger the wave so the outer edge is followed by a thinner gold rim.
            int age = tick - IMPACT;
            for (int i = 0; i < 48; i++) {
                double angle = (i + age * 0.25) * Math.TAU / 48;
                Vec3 start = polar(center, angle, 0.4);
                Vec3 end = polar(center, angle, age < 2 ? 4.1 : 3.3).add(0, 0.15 + (i % 4) * 0.12, 0);
                trail(level, start, end, age < 2 ? AQUA : GOLD, 11);
            }
            return;
        }

        // Refresh each stroke in sections. All remaining points expire at the impact.
        int phase = (tick - 10) % 24;
        int lifetime = Math.min(24, IMPACT - tick) + 1;
        Vec3 focus = tick >= 65 && tick <= 75 ? context.getNodeWorldPosition("sunstone").orElseThrow() : center;
        for (int i = 0; i < 8; i++) {
            double angle = i * SECTOR;
            dot(level, polar(center, angle + SECTOR * phase / 24, 2.16), AQUA, lifetime);
            if (tick >= 18) {
                dot(level, polar(center, angle - SECTOR * ((tick - 18) % 24) / 24, 1.78), WHITE, lifetime);
            }

            // Two interlaced squares, each side bowed inward toward the central seal.
            if (tick >= 26) {
                int step = (tick - 26) % 24;
                Vec3 a = polar(center, angle, 1.78);
                Vec3 b = polar(center, angle + SECTOR, 0.54);
                Vec3 c = polar(center, angle + 2 * SECTOR, 1.78);
                double t = (step + 0.5) / 48;
                dot(level, a.lerp(b, t).lerp(b.lerp(c, t), t), GOLD, lifetime);
                dot(level, c.lerp(b, t).lerp(b.lerp(a, t), t), GOLD, lifetime);
            }
            if (tick >= 34 && phase < 8) {
                dot(level, polar(center, angle + SECTOR * phase / 8, 0.62), AQUA, lifetime);
                double width = (4 - Math.abs(phase - 4)) * 0.018;
                double radius = 1.79 + phase * 0.045;
                dot(level, polar(center, angle + width, radius), GOLD, lifetime);
                if (width > 0) dot(level, polar(center, angle - width, radius), GOLD, lifetime);
            }

            if (tick >= 34 && tick < 65) {
                double orbit = angle - (tick - 34) * 0.095;
                Vec3 start = polar(center, orbit, 2.16);
                trail(level, start, polar(center, orbit - 0.32, 2.16).add(0, 0.65, 0), WHITE, 9);
            } else if (tick >= 65 && tick <= 75) {
                trail(level, polar(center, angle, 1.78), focus, i % 2 == 0 ? AQUA : GOLD, 80 - tick);
            }
        }
    }

    private static Vec3 polar(Vec3 center, double angle, double radius) {
        return center.add(Math.cos(angle) * radius, 0, Math.sin(angle) * radius);
    }

    private static void dot(ServerLevel level, Vec3 point, int color, int lifetime) {
        trail(level, point, point, color, lifetime);
    }

    private static void trail(ServerLevel level, Vec3 start, Vec3 end, int color, int lifetime) {
        level.sendParticles(new TrailParticleOption(end, color, lifetime), start.x, start.y, start.z, 1, 0, 0, 0, 0);
    }
}
