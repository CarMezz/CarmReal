package com.carmreal.rainerosion;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.listener.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Subtle client-side atmospheric particles visually revealing the vanilla wind direction (West / -X):
 * <ul>
 *     <li>Dry rain shadows: sparse warm sand/dust motes drifting strictly West (-X).</li>
 *     <li>Humid windward slopes &amp; waterfalls: soft rising mist/cloud wisps drifting West.</li>
 *     <li>Nearby lit campfires: extra smoke wisps bent West by the prevailing wind.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = RainErosionMod.MODID, value = Dist.CLIENT)
public final class WindAtmosphereClient {
    private static final DustParticleOptions DRY_DUST = new DustParticleOptions(0xC9B17E, 0.85f);

    private WindAtmosphereClient() {
    }

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent.Post event) {
        if (!RainErosionConfig.enableWindParticles) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null || mc.isPaused() || level.dimension() != Level.OVERWORLD) {
            return;
        }
        if (!level.tickRateManager().runsNormally()) {
            return;
        }

        RandomSource random = level.getRandom();
        BlockPos playerPos = mc.player.blockPosition();
        int px = playerPos.getX();
        int py = playerPos.getY();
        int pz = playerPos.getZ();

        // 1. Sample 4 sky-lit columns around the player for dry wind dust or humid windward mist.
        for (int i = 0; i < 4; i++) {
            int x = px + random.nextInt(33) - 16;
            int z = pz + random.nextInt(33) - 16;
            if (!level.hasChunk(x >> 4, z >> 4)) {
                continue;
            }
            int topY = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
            if (Math.abs(topY - py) > 22) {
                continue;
            }
            BlockPos samplePos = new BlockPos(x, topY, z);
            float moisture = WeatherShadowHelper.getClientMoisture(level, x, z);

            if (moisture < RainErosionConfig.aridThreshold && random.nextFloat() < 0.30f) {
                // Dry rain-shadow dust streaking West (-X).
                double dy = topY + 0.3 + random.nextDouble() * 2.5;
                level.addParticle(
                        random.nextFloat() < 0.65f ? DRY_DUST : ParticleTypes.WHITE_ASH,
                        x + random.nextDouble(), dy, z + random.nextDouble(),
                        -0.14 - random.nextDouble() * 0.06, 0.01, (random.nextDouble() - 0.5) * 0.02
                );
            } else if (moisture >= RainErosionConfig.humidThreshold && level.isRaining() && random.nextFloat() < 0.14f) {
                // Humid windward slope mist drifting West (-X).
                double dy = topY + 0.6 + random.nextDouble() * 2.0;
                level.addParticle(
                        ParticleTypes.CLOUD,
                        x + random.nextDouble(), dy, z + random.nextDouble(),
                        -0.055, 0.015, (random.nextDouble() - 0.5) * 0.01
                );
            } else {
                // Waterfall mist around falling water blocks.
                BlockPos below = samplePos.below();
                FluidState fs = level.getFluidState(below);
                if (fs.is(FluidTags.WATER) && fs.hasProperty(FlowingFluid.FALLING) && fs.getValue(FlowingFluid.FALLING) && random.nextFloat() < 0.45f) {
                    level.addParticle(
                            ParticleTypes.CLOUD,
                            x + 0.5, below.getY() + 0.5, z + 0.5,
                            -0.05, 0.03, (random.nextDouble() - 0.5) * 0.02
                    );
                }
            }
        }

        // 2. Occasionally bend nearby lit campfire smoke toward West (-X).
        if (level.getGameTime() % 4 == 0) {
            BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
            for (int i = 0; i < 6; i++) {
                int x = px + random.nextInt(25) - 12;
                int y = py + random.nextInt(13) - 6;
                int z = pz + random.nextInt(25) - 12;
                probe.set(x, y, z);
                if (!level.isLoaded(probe)) {
                    continue;
                }
                BlockState st = level.getBlockState(probe);
                if (CampfireBlock.isLitCampfire(st)) {
                    level.addParticle(
                            ParticleTypes.CAMPFIRE_COSY_SMOKE,
                            x + 0.5, y + 0.85, z + 0.5,
                            -0.065, 0.045, (random.nextDouble() - 0.5) * 0.01
                    );
                }
            }
        }
    }
}
