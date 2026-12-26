package com.carmreal.rainerosion;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.event.level.LevelEvent;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Real-time permanent flowing-water erosion engine (inspired by {@code example2.mp4})
 * combined with rain-runoff synergy from {@link MoistureField} (inspired by {@code example1.mp4}).
 *
 * <ul>
 *     <li>Flowing water (streams, waterfalls, spilled buckets) erodes soft soil progressively over time:
 *         grass/podzol/mycelium/moss/path/farmland &rarr; dirt &rarr; coarse dirt &rarr; gravel &rarr; permanently carved channel.</li>
 *     <li>Sand, red sand, snow, mud, clay, and fragile vegetation wash away cleanly.</li>
 *     <li>Optional slow erosion of wooden bridges/planks/fences/logs when soaked by moving current.</li>
 *     <li>Dense materials (stone, cobblestone, deepslate, bricks, stone bricks, terracotta, concrete, glass,
 *         obsidian, metals, block entities) are 100% immune.</li>
 *     <li>Eroded terrain never regenerates on its own.</li>
 * </ul>
 */
public final class WaterErosionManager {
    private static final int MAX_QUEUE_PER_LEVEL = 4096;
    private static final int MAX_SOUNDS_PER_BURST = 4;

    private static final Map<ResourceKey<Level>, Deque<BlockPos>> ACTIVE_QUEUES = new ConcurrentHashMap<>();
    private static final Map<ResourceKey<Level>, Integer> TICK_COUNTERS = new ConcurrentHashMap<>();

    private WaterErosionManager() {
    }

    private record ErosionSpec(int threshold, @Nullable BlockState nextState, SoundEvent sound, boolean isFragilePlant) {
    }

    public static void onLevelUnload(final LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel sl) {
            ACTIVE_QUEUES.remove(sl.dimension());
            TICK_COUNTERS.remove(sl.dimension());
            if (sl.dimension() == Level.OVERWORLD) {
                MoistureField.clearCache();
            }
        }
    }

    public static void onNeighborNotify(final BlockEvent.NeighborNotifyEvent event) {
        if (!RainErosionConfig.enableWaterErosion) {
            return;
        }
        if (!(event.getLevel() instanceof ServerLevel sl)) {
            return;
        }
        BlockState state = event.getState();
        FluidState fluid = state.getFluidState();
        if (fluid.is(FluidTags.WATER) && isActiveErosiveWater(sl, event.getPos(), fluid)) {
            enqueueWaterPos(sl, event.getPos());
        }
    }

    public static void onBlockBreak(final BlockEvent.BreakEvent event) {
        if (event.getLevel() instanceof ServerLevel sl) {
            ErosionSavedData data = ErosionSavedData.get(sl);
            if (data.clear(event.getPos()) && RainErosionConfig.showCracksAndParticles) {
                clearCrack(sl, event.getPos());
            }
        }
    }

    public static void onLevelTickPost(final TickEvent.LevelTickEvent.Post event) {
        if (!RainErosionConfig.enableWaterErosion) {
            return;
        }
        if (!(event.level() instanceof ServerLevel level) || level.players().isEmpty()) {
            return;
        }
        // Respect /tick freeze (MinecraftServer invokes onPostLevelTick even when frozen).
        if (!level.tickRateManager().runsNormally()) {
            return;
        }

        ResourceKey<Level> dim = level.dimension();
        int counter = TICK_COUNTERS.getOrDefault(dim, 0) + 1;
        int interval = Math.max(1, RainErosionConfig.erosionIntervalTicks);
        if (counter < interval) {
            TICK_COUNTERS.put(dim, counter);
            return;
        }
        TICK_COUNTERS.put(dim, 0);

        ErosionSavedData data = ErosionSavedData.get(level);
        RandomSource random = level.getRandom();
        int[] soundBudget = {MAX_SOUNDS_PER_BURST};

        // 1. Drain a bounded slice of recently updated active water positions (fresh buckets/waterfalls react fast).
        Deque<BlockPos> queue = ACTIVE_QUEUES.get(dim);
        if (queue != null && !queue.isEmpty()) {
            int maxQueued = Math.min(queue.size(), 96);
            for (int i = 0; i < maxQueued; i++) {
                BlockPos pos = queue.pollFirst();
                if (pos == null) {
                    break;
                }
                if (!level.isLoaded(pos)) {
                    continue;
                }
                FluidState fluid = level.getFluidState(pos);
                if (fluid.is(FluidTags.WATER) && isActiveErosiveWater(level, pos, fluid)) {
                    erodeAroundWater(level, data, pos, fluid, random, soundBudget);
                    if (random.nextFloat() < 0.72f && queue.size() < MAX_QUEUE_PER_LEVEL) {
                        queue.addLast(pos);
                    }
                }
            }
        }

        // 2. Bounded random sampling around each player to discover natural streams, rivers, and waterfalls.
        int radius = Math.max(16, RainErosionConfig.erosionRadius);
        int checksPerPlayer = Math.max(16, RainErosionConfig.erosionChecksPerPlayer);
        boolean isRainingOverworld = RainErosionConfig.rainRunoffErosion
                && level.dimension() == Level.OVERWORLD
                && level.isRaining();

        BlockPos.MutableBlockPos samplePos = new BlockPos.MutableBlockPos();
        for (ServerPlayer player : level.players()) {
            if (player.isSpectator()) {
                continue;
            }
            int px = player.getBlockX();
            int py = player.getBlockY();
            int pz = player.getBlockZ();

            for (int i = 0; i < checksPerPlayer; i++) {
                int rx = px + random.nextInt(radius * 2 + 1) - radius;
                int rz = pz + random.nextInt(radius * 2 + 1) - radius;
                samplePos.set(rx, py, rz);
                if (!level.isLoaded(samplePos)) {
                    continue;
                }

                // Alternate between local volume sampling (caves/waterfalls/player bases) and surface stream sampling.
                int ry;
                if ((i & 1) == 0) {
                    int surfY = level.getHeight(Heightmap.Types.MOTION_BLOCKING, rx, rz) - 1;
                    ry = surfY - random.nextInt(3);
                } else {
                    ry = py + random.nextInt(41) - 20;
                }
                if (ry <= RainErosionConfig.minErosionY || ry >= level.getMaxY() - 1) {
                    continue;
                }

                samplePos.set(rx, ry, rz);
                BlockState state = level.getBlockState(samplePos);
                FluidState fluid = state.getFluidState();
                if (fluid.is(FluidTags.WATER) && isActiveErosiveWater(level, samplePos, fluid)) {
                    BlockPos waterPos = samplePos.immutable();
                    erodeAroundWater(level, data, waterPos, fluid, random, soundBudget);
                    // Feed discovered flowing water into queue for sustained carving.
                    if (random.nextFloat() < 0.25f) {
                        enqueueWaterPos(level, waterPos);
                    }
                } else if (isRainingOverworld && (i & 7) == 0) {
                    // Synergy with Part 1: rain only weathers exposed steep slopes inside humid/windward zones.
                    tryRainRunoff(level, data, rx, rz, random, soundBudget);
                }
            }
        }
    }

    private static void enqueueWaterPos(final ServerLevel level, final BlockPos pos) {
        Deque<BlockPos> queue = ACTIVE_QUEUES.computeIfAbsent(level.dimension(), _ -> new ArrayDeque<>());
        if (queue.size() < MAX_QUEUE_PER_LEVEL) {
            queue.addLast(pos.immutable());
        }
    }

    /**
     * Calm flat deep ocean water is NOT erosive; only flowing currents, waterfalls, and drop edges erode terrain.
     */
    private static boolean isActiveErosiveWater(final ServerLevel level, final BlockPos pos, final FluidState fluid) {
        if (!fluid.is(FluidTags.WATER)) {
            return false;
        }
        if (!fluid.isSource()) {
            return true;
        }
        if (fluid.hasProperty(FlowingFluid.FALLING) && fluid.getValue(FlowingFluid.FALLING)) {
            return true;
        }
        // Source block right at a waterfall lip or adjacent to rushing water.
        FluidState below = level.getFluidState(pos.below());
        if (level.isEmptyBlock(pos.below()) || (below.is(FluidTags.WATER) && !below.isSource())) {
            return true;
        }
        for (Direction d : Direction.Plane.HORIZONTAL) {
            FluidState side = level.getFluidState(pos.relative(d));
            if (side.is(FluidTags.WATER) && !side.isSource()) {
                return true;
            }
        }
        return false;
    }

    private static void erodeAroundWater(
            final ServerLevel level,
            final ErosionSavedData data,
            final BlockPos waterPos,
            final FluidState fluid,
            final RandomSource random,
            final int[] soundBudget
    ) {
        boolean falling = fluid.hasProperty(FlowingFluid.FALLING) && fluid.getValue(FlowingFluid.FALLING);
        if (!falling) {
            FluidState above = level.getFluidState(waterPos.above());
            falling = above.is(FluidTags.WATER) && (above.hasProperty(FlowingFluid.FALLING) && above.getValue(FlowingFluid.FALLING));
        }

        double speedMult = Math.max(0.1, RainErosionConfig.erosionSpeedMultiplier);
        int basePower = falling ? 4 : (!fluid.isSource() ? 2 : 1);
        int verticalWear = Math.max(1, (int) Math.round(basePower * speedMult));
        int bankWear = Math.max(1, (int) Math.round(Math.max(1, basePower * 0.5) * speedMult));

        // 1. Wash away fragile plants occupying the water block itself (e.g. underwater/flooded grass & flowers).
        BlockState waterBlockState = level.getBlockState(waterPos);
        if (!waterBlockState.is(Blocks.WATER) && isFragilePlant(waterBlockState)) {
            level.destroyBlock(waterPos, RainErosionConfig.dropErodedPlants);
            data.incrementEroded();
        }

        // 2. Carve directly downward (strongest erosion under waterfalls and streams).
        BlockPos below = waterPos.below();
        if (below.getY() >= RainErosionConfig.minErosionY) {
            applyWear(level, data, below, verticalWear, random, soundBudget, true);
        }

        // 3. Erode riverbanks and walls horizontally adjacent to rushing water.
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (random.nextFloat() < 0.55f) {
                BlockPos side = waterPos.relative(d);
                if (side.getY() >= RainErosionConfig.minErosionY) {
                    applyWear(level, data, side, bankWear, random, soundBudget, false);
                }
            }
        }
    }

    private static void tryRainRunoff(
            final ServerLevel level,
            final ErosionSavedData data,
            final int x,
            final int z,
            final RandomSource random,
            final int[] soundBudget
    ) {
        if (random.nextFloat() > 0.25f) {
            return;
        }
        int topY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
        if (topY <= RainErosionConfig.minErosionY || topY >= level.getMaxY() - 2) {
            return;
        }
        BlockPos topPos = new BlockPos(x, topY, z);
        if (!level.canSeeSky(topPos.above())) {
            return;
        }

        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        float moisture = MoistureField.sampleMoisture(level.getSeed(), generator, level, randomState, x, z);
        // Rain runoff ONLY affects humid/windward zones where clouds actually drop rain (no erosion in rain shadow).
        if (moisture < RainErosionConfig.humidThreshold) {
            return;
        }

        // Only slopes suffer surface runoff erosion.
        boolean onSlope = false;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            int adjY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x + d.getStepX(), z + d.getStepZ()) - 1;
            if (adjY <= topY - 1) {
                onSlope = true;
                break;
            }
        }
        if (!onSlope) {
            return;
        }

        BlockState state = level.getBlockState(topPos);
        if (state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.DIRT) || state.is(Blocks.COARSE_DIRT)
                || state.is(Blocks.GRAVEL) || state.is(Blocks.SAND) || state.is(Blocks.RED_SAND) || state.is(Blocks.MUD)) {
            int wear = Math.max(1, (int) Math.round(RainErosionConfig.erosionSpeedMultiplier));
            applyWear(level, data, topPos, wear, random, soundBudget, false);
        }
    }

    private static void applyWear(
            final ServerLevel level,
            final ErosionSavedData data,
            final BlockPos pos,
            final int amount,
            final RandomSource random,
            final int[] soundBudget,
            final boolean isVerticalUnderWater
    ) {
        if (!level.isLoaded(pos)) {
            return;
        }
        BlockState state = level.getBlockState(pos);
        if (state.isAir() || state.is(Blocks.WATER) || !state.getFluidState().isEmpty()) {
            return;
        }
        if (isDenseProtected(level, pos, state)) {
            data.clear(pos);
            return;
        }

        ErosionSpec spec = getErosionSpec(state);
        if (spec == null) {
            return;
        }

        // Fragile plants wash away immediately.
        if (spec.isFragilePlant()) {
            boolean drop = RainErosionConfig.dropErodedPlants;
            level.destroyBlock(pos, drop);
            data.clear(pos);
            data.incrementEroded();
            scheduleAdjacentWaterTicks(level, pos);
            return;
        }

        int wear = data.addWear(pos, amount);
        if (wear < spec.threshold()) {
            if (RainErosionConfig.showCracksAndParticles) {
                int stage = Math.min(9, (int) ((wear * 10L) / spec.threshold()));
                if (stage >= 2) {
                    level.destroyBlockProgress(breakerId(pos), pos, stage);
                }
                if (random.nextFloat() < 0.25f) {
                    level.sendParticles(
                            new BlockParticleOption(ParticleTypes.BLOCK, state),
                            pos.getX() + 0.5, pos.getY() + 0.9, pos.getZ() + 0.5,
                            3, 0.25, 0.1, 0.25, 0.03
                    );
                }
            }
            return;
        }

        // Threshold reached -> permanently erode block to next stage or carve it open!
        data.clear(pos);
        if (RainErosionConfig.showCracksAndParticles) {
            clearCrack(level, pos);
            level.sendParticles(
                    new BlockParticleOption(ParticleTypes.BLOCK, state),
                    pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5,
                    10, 0.35, 0.35, 0.35, 0.08
            );
            level.sendParticles(
                    ParticleTypes.SPLASH,
                    pos.getX() + 0.5, pos.getY() + 0.95, pos.getZ() + 0.5,
                    5, 0.3, 0.1, 0.3, 0.05
            );
            if (soundBudget[0] > 0) {
                soundBudget[0]--;
                level.playSound(null, pos, spec.sound(), SoundSource.BLOCKS, 0.38f, 0.8f + random.nextFloat() * 0.35f);
            }
        }

        if (spec.nextState() != null) {
            level.setBlock(pos, spec.nextState(), 3);
        } else {
            if (RainErosionConfig.dropErodedBlocks) {
                Block.dropResources(state, level, pos);
            }
            // Clear fragile plant resting atop carved soil block so nothing floats awkwardly.
            BlockPos above = pos.above();
            BlockState aboveState = level.getBlockState(above);
            if (isFragilePlant(aboveState)) {
                level.destroyBlock(above, RainErosionConfig.dropErodedPlants);
            }

            // If water is directly above or flowing into a vertical carve, rush falling water straight down.
            FluidState aboveFluid = level.getFluidState(above);
            if (isVerticalUnderWater || aboveFluid.is(FluidTags.WATER)) {
                BlockState fallingWater = Fluids.FLOWING_WATER.getFlowing(8, true).createLegacyBlock();
                level.setBlock(pos, fallingWater, 3);
                level.scheduleTick(pos, Fluids.FLOWING_WATER, 2);
                enqueueWaterPos(level, pos);
            } else {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            }
            data.incrementEroded();
        }

        scheduleAdjacentWaterTicks(level, pos);
    }

    private static void scheduleAdjacentWaterTicks(final ServerLevel level, final BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockPos adj = pos.relative(d);
            if (!level.isLoaded(adj)) {
                continue;
            }
            FluidState fs = level.getFluidState(adj);
            if (fs.is(FluidTags.WATER)) {
                level.scheduleTick(adj, fs.getType(), 2);
                enqueueWaterPos(level, adj);
            }
        }
    }

    private static boolean isDenseProtected(final ServerLevel level, final BlockPos pos, final BlockState state) {
        if (state.getDestroySpeed(level, pos) < 0.0f) {
            return true;
        }
        if (state.hasBlockEntity()) {
            return true;
        }
        return state.is(BlockTags.BASE_STONE_OVERWORLD)
                || state.is(BlockTags.STONE_BRICKS)
                || state.is(BlockTags.TERRACOTTA)
                || state.is(BlockTags.BADLANDS_TERRACOTTA)
                || state.is(BlockTags.CONCRETE)
                || state.is(BlockTags.CONCRETE_SLABS)
                || state.is(BlockTags.CONCRETE_STAIRS)
                || state.is(BlockTags.ANVIL)
                || state.is(BlockTags.SHULKER_BOXES)
                || state.is(BlockTags.BEDS)
                || state.is(BlockTags.RAILS)
                || state.is(Blocks.STONE)
                || state.is(Blocks.SMOOTH_STONE)
                || state.is(Blocks.COBBLESTONE)
                || state.is(Blocks.MOSSY_COBBLESTONE)
                || state.is(Blocks.DEEPSLATE)
                || state.is(Blocks.COBBLED_DEEPSLATE)
                || state.is(Blocks.DEEPSLATE_BRICKS)
                || state.is(Blocks.DEEPSLATE_TILES)
                || state.is(Blocks.POLISHED_DEEPSLATE)
                || state.is(Blocks.BRICKS)
                || state.is(Blocks.MUD_BRICKS)
                || state.is(Blocks.PACKED_MUD)
                || state.is(Blocks.SANDSTONE)
                || state.is(Blocks.RED_SANDSTONE)
                || state.is(Blocks.OBSIDIAN)
                || state.is(Blocks.CRYING_OBSIDIAN)
                || state.is(Blocks.GLASS)
                || state.is(Blocks.TINTED_GLASS)
                || state.is(BlockTags.MINEABLE_WITH_PICKAXE);
    }

    private static @Nullable ErosionSpec getErosionSpec(final BlockState state) {
        if (isFragilePlant(state)) {
            return new ErosionSpec(1, null, SoundEvents.GRASS_BREAK, true);
        }

        // Sand & snow wash away quickly into pools and channels.
        if (state.is(Blocks.SAND) || state.is(Blocks.RED_SAND)) {
            return new ErosionSpec(6, null, SoundEvents.SAND_BREAK, false);
        }
        if (state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.POWDER_SNOW)) {
            return new ErosionSpec(4, null, SoundEvents.SNOW_BREAK, false);
        }

        // Staged soil erosion: grass -> dirt -> coarse dirt -> gravel -> carved away!
        if (state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.PODZOL) || state.is(Blocks.MYCELIUM)
                || state.is(Blocks.MOSS_BLOCK) || state.is(Blocks.DIRT_PATH) || state.is(Blocks.FARMLAND)) {
            return new ErosionSpec(8, Blocks.DIRT.defaultBlockState(), SoundEvents.GRASS_BREAK, false);
        }
        if (state.is(Blocks.DIRT) || state.is(Blocks.ROOTED_DIRT)) {
            return new ErosionSpec(10, Blocks.COARSE_DIRT.defaultBlockState(), SoundEvents.GRAVEL_BREAK, false);
        }
        if (state.is(Blocks.COARSE_DIRT)) {
            return new ErosionSpec(10, Blocks.GRAVEL.defaultBlockState(), SoundEvents.GRAVEL_BREAK, false);
        }
        if (state.is(Blocks.GRAVEL)) {
            return new ErosionSpec(12, null, SoundEvents.GRAVEL_BREAK, false);
        }
        if (state.is(Blocks.MUD) || state.is(Blocks.MUDDY_MANGROVE_ROOTS)) {
            return new ErosionSpec(12, null, SoundEvents.MUD_BREAK, false);
        }
        if (state.is(Blocks.CLAY)) {
            return new ErosionSpec(22, null, SoundEvents.GRAVEL_BREAK, false);
        }

        // Optional slow erosion of wooden bridges/fences/planks/logs (matches example2.mp4 bridge scene).
        if (RainErosionConfig.erodeWood && isWoodBlock(state)) {
            return new ErosionSpec(68, null, SoundEvents.WOOD_BREAK, false);
        }

        return null;
    }

    private static boolean isFragilePlant(final BlockState state) {
        return state.is(Blocks.SHORT_GRASS)
                || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN)
                || state.is(Blocks.LARGE_FERN)
                || state.is(Blocks.SHORT_DRY_GRASS)
                || state.is(Blocks.TALL_DRY_GRASS)
                || state.is(Blocks.DEAD_BUSH)
                || state.is(Blocks.BUSH)
                || state.is(Blocks.FIREFLY_BUSH)
                || state.is(Blocks.LEAF_LITTER)
                || state.is(Blocks.WILDFLOWERS)
                || state.is(Blocks.PINK_PETALS)
                || state.is(Blocks.MOSS_CARPET)
                || state.is(Blocks.PALE_MOSS_CARPET)
                || state.is(Blocks.SNOW)
                || state.is(Blocks.SUGAR_CANE)
                || state.is(Blocks.VINE)
                || state.is(BlockTags.FLOWERS)
                || state.is(BlockTags.CROPS)
                || state.is(BlockTags.SAPLINGS);
    }

    private static boolean isWoodBlock(final BlockState state) {
        return state.is(BlockTags.PLANKS)
                || state.is(BlockTags.LOGS)
                || state.is(BlockTags.WOODEN_FENCES)
                || state.is(BlockTags.WOODEN_SLABS)
                || state.is(BlockTags.WOODEN_STAIRS)
                || state.is(BlockTags.WOODEN_TRAPDOORS)
                || state.is(BlockTags.WOODEN_DOORS)
                || state.is(BlockTags.BAMBOO_BLOCKS);
    }

    private static int breakerId(final BlockPos pos) {
        return (pos.hashCode() & 0x3FFFFFFF) | 0x40000000;
    }

    private static void clearCrack(final ServerLevel level, final BlockPos pos) {
        level.destroyBlockProgress(breakerId(pos), pos, -1);
    }
}
