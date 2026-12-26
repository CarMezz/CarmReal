package com.carmreal.rainerosion;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.event.level.LevelEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dynamic, {@code /tick}-aware wind-barrier adaptation system.
 *
 * <p>Initial rain-shadow and windward lush vegetation still generates immediately during chunk creation
 * via {@link OrographicVegetationFeature} and {@link MoistureField}. Over time, whenever a player builds
 * a wind barrier (tall wall, dam, artificial hill) or carves a pass/gap through terrain, this manager
 * traces the live loaded heightmap ({@code MOTION_BLOCKING_NO_LEAVES}) at 1-block resolution strictly
 * along the vanilla cloud direction (East {@code +X} &rarr; West {@code -X}):
 * <ul>
 *     <li>Windward (East) faces of new barriers gradually gain lush undergrowth &amp; saplings.</li>
 *     <li>Leeward (West) rain shadows gradually shed natural non-persistent leaves and dry into dry grass/dead bushes.</li>
 *     <li>Gaps/passes carved through mountains or walls let moisture stream West and regrow vegetation behind them.</li>
 *     <li>Gated on {@code level.tickRateManager().runsNormally()}, so {@code /tick freeze}, {@code /tick rate},
 *         and {@code /tick sprint} control propagation speed directly.</li>
 * </ul>
 */
public final class DynamicWindShadowManager {
    private static final int MAX_ACTIVE_WAVES = 12;
    private static final int MAX_PENDING_EDITS = 256;
    private static final int LATERAL_HALF_WIDTH = 12;
    private static final int UPWIND_BUFFER_BLOCKS = 8;
    private static final double DESCENT_RELAX_PER_BLOCK = 0.40;
    private static final double CLIMB_DEADZONE_PER_BLOCK = 0.225;
    private static final double CONTINENTAL_RECOVERY_PER_BLOCK = 0.015 / 8.0;
    private static final double CONTINENTAL_EQUILIBRIUM = 0.64;
    private static final int PASSIVE_SCAN_SAMPLES_PER_BURST = 20;

    private static final Map<ResourceKey<Level>, Deque<BlockPos>> PENDING_EDITS = new ConcurrentHashMap<>();
    private static final Map<ResourceKey<Level>, List<WindWave>> ACTIVE_WAVES = new ConcurrentHashMap<>();
    private static final Map<ResourceKey<Level>, Integer> TICK_COUNTERS = new ConcurrentHashMap<>();

    private DynamicWindShadowManager() {
    }

    /**
     * Tracks a live downwind moisture field sweeping East (+X) &rarr; West (-X) across {@code [minX..maxX] x [minZ..maxZ]}.
     * Re-computes moisture incrementally from live loaded heightmaps and applies gradual vegetation updates.
     */
    private static final class WindWave {
        final int minX;
        final int maxX;
        final int minZ;
        final int maxZ;
        final int widthX;
        final int widthZ;
        final float[][] targetMoisture;
        int cursorOffsetX; // Advances from 0 (East edge) to widthX - 1 (West edge), then wraps for continued gradual settling.
        int remainingPasses;

        WindWave(final int centerX, final int centerZ, final int rangeWest, final int halfWidthZ) {
            this.maxX = centerX + UPWIND_BUFFER_BLOCKS;
            this.minX = centerX - rangeWest;
            this.minZ = centerZ - halfWidthZ;
            this.maxZ = centerZ + halfWidthZ;
            this.widthX = this.maxX - this.minX + 1;
            this.widthZ = this.maxZ - this.minZ + 1;
            this.targetMoisture = new float[this.widthX][this.widthZ];
            this.cursorOffsetX = 0;
            this.remainingPasses = 4;
        }

        boolean overlaps(final int cx, final int cz) {
            return cx >= this.minX && cx <= this.maxX && cz >= this.minZ - 4 && cz <= this.maxZ + 4;
        }
    }

    public static void onLevelUnload(final LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel sl) {
            ResourceKey<Level> dim = sl.dimension();
            PENDING_EDITS.remove(dim);
            ACTIVE_WAVES.remove(dim);
            TICK_COUNTERS.remove(dim);
        }
    }

    public static void onBlockPlaced(final BlockEvent.EntityPlaceEvent event) {
        if (!RainErosionConfig.enableDynamicWindBarriers || !(event.getLevel() instanceof ServerLevel sl)) {
            return;
        }
        if (sl.dimension() != Level.OVERWORLD) {
            return;
        }
        BlockState placed = event.getPlacedBlock();
        if (!isTerrainBarrierBlock(placed)) {
            return;
        }
        enqueueEdit(sl, event.getPos());
    }

    public static void onBlockBroken(final BlockEvent.BreakEvent event) {
        if (!RainErosionConfig.enableDynamicWindBarriers || !(event.getLevel() instanceof ServerLevel sl)) {
            return;
        }
        if (sl.dimension() != Level.OVERWORLD) {
            return;
        }
        BlockState state = event.getState();
        if (!isTerrainBarrierBlock(state)) {
            return;
        }
        enqueueEdit(sl, event.getPos());
    }

    private static void enqueueEdit(final ServerLevel level, final BlockPos pos) {
        Deque<BlockPos> queue = PENDING_EDITS.computeIfAbsent(level.dimension(), _ -> new ArrayDeque<>());
        if (queue.size() < MAX_PENDING_EDITS) {
            queue.addLast(pos.immutable());
        }
    }

    public static int getActiveWaveCount(final ServerLevel level) {
        List<WindWave> waves = ACTIVE_WAVES.get(level.dimension());
        return waves == null ? 0 : waves.size();
    }

    /**
     * Triggers an immediate live wind-shadow scan centered on {@code (centerX, centerZ)}.
     */
    public static void triggerWaveAt(final ServerLevel level, final int centerX, final int centerZ) {
        if (level.dimension() != Level.OVERWORLD) {
            return;
        }
        List<WindWave> waves = ACTIVE_WAVES.computeIfAbsent(level.dimension(), _ -> new ArrayList<>());
        for (WindWave existing : waves) {
            if (existing.overlaps(centerX, centerZ)) {
                computeWaveField(level, existing);
                existing.cursorOffsetX = 0;
                existing.remainingPasses = Math.max(existing.remainingPasses, 4);
                return;
            }
        }
        if (waves.size() >= MAX_ACTIVE_WAVES) {
            waves.removeFirst();
        }
        WindWave wave = new WindWave(centerX, centerZ, Math.max(24, RainErosionConfig.dynamicWindRange), LATERAL_HALF_WIDTH);
        computeWaveField(level, wave);
        waves.add(wave);
    }

    /**
     * Live point-query used by {@code /rainwind info} to compare base worldgen moisture against current terrain/walls.
     */
    public static float sampleLiveMoisture(final ServerLevel level, final int worldX, final int worldZ) {
        if (level.dimension() != Level.OVERWORLD) {
            return MoistureField.sampleMoisture(
                    level.getSeed(),
                    level.getChunkSource().getGenerator(),
                    level,
                    level.getChunkSource().randomState(),
                    worldX,
                    worldZ
            );
        }
        int range = Math.max(32, RainErosionConfig.dynamicWindRange);
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        int seaLevel = generator.getSeaLevel();
        int startX = worldX + range;

        double cloud = MoistureField.sampleCloudMoisture(level.getSeed(), generator, level, randomState, startX, worldZ);
        int startFloor = getEffectiveHeight(level, generator, randomState, startX, worldZ);
        double prevElev = Math.max(seaLevel, startFloor);
        double groundRain = cloud * 0.56;

        double oceanEvap = RainErosionConfig.oceanEvapRate / 8.0;
        double baseLoss = RainErosionConfig.baseInlandRainLoss / 8.0;
        double oroLoss = RainErosionConfig.orographicLossPerBlock;

        for (int wx = startX - 1; wx >= worldX; wx--) {
            int h = getEffectiveHeight(level, generator, randomState, wx, worldZ);
            if (h < seaLevel) {
                cloud = Math.min(1.0, cloud + oceanEvap);
                prevElev = seaLevel;
                groundRain = cloud * 0.62;
            } else {
                double elev = Math.max(seaLevel, h);
                double climb = Math.max(0.0, elev - prevElev);
                if (cloud < CONTINENTAL_EQUILIBRIUM) {
                    cloud = Math.min(CONTINENTAL_EQUILIBRIUM, cloud + CONTINENTAL_RECOVERY_PER_BLOCK);
                }
                double effectiveClimb = Math.max(0.0, climb - CLIMB_DEADZONE_PER_BLOCK);
                double drop = baseLoss + effectiveClimb * oroLoss;
                double precipFactor = 0.78 + Math.min(0.45, climb * 0.045);
                groundRain = Mth.clamp(cloud * precipFactor, 0.0, 1.0);
                cloud = Math.max(0.0, cloud - drop * (0.50 + 0.65 * cloud));
                if (elev >= prevElev) {
                    prevElev = elev;
                } else {
                    prevElev = Math.max(elev, prevElev - DESCENT_RELAX_PER_BLOCK);
                }
            }
        }
        return (float) Mth.clamp(groundRain, 0.0, 1.0);
    }

    public static void onLevelTickPost(final TickEvent.LevelTickEvent.Post event) {
        if (!RainErosionConfig.enableDynamicWindBarriers) {
            return;
        }
        if (!(event.level() instanceof ServerLevel level) || level.dimension() != Level.OVERWORLD || level.players().isEmpty()) {
            return;
        }
        // Strictly respect /tick freeze, /tick rate, and /tick sprint!
        if (!level.tickRateManager().runsNormally()) {
            return;
        }

        ResourceKey<Level> dim = level.dimension();
        int counter = TICK_COUNTERS.getOrDefault(dim, 0) + 1;
        int interval = Math.max(1, RainErosionConfig.dynamicWindIntervalTicks);
        if (counter < interval) {
            TICK_COUNTERS.put(dim, counter);
            return;
        }
        TICK_COUNTERS.put(dim, 0);

        // 1. Drain player block place/break edits (deferred 1 burst so heightmaps are fully updated).
        drainPendingEdits(level);

        // 2. Passive discovery catches /fill, /setblock, explosions, and post-reload player barriers.
        passiveBarrierDiscovery(level);

        // 3. Advance every active wave strictly East (+X) -> West (-X).
        List<WindWave> waves = ACTIVE_WAVES.get(dim);
        if (waves == null || waves.isEmpty()) {
            return;
        }

        boolean modifySoil = level.getGameRules().get(RainErosionMod.MODIFY_SURFACE_SOIL.get());
        RandomSource random = level.getRandom();
        double adaptChance = Mth.clamp(RainErosionConfig.dynamicAdaptationChance, 0.05, 1.0);

        Iterator<WindWave> it = waves.iterator();
        while (it.hasNext()) {
            WindWave wave = it.next();
            int stepsPerBurst = 2;
            for (int s = 0; s < stepsPerBurst; s++) {
                if (wave.cursorOffsetX >= wave.widthX) {
                    wave.remainingPasses--;
                    if (wave.remainingPasses <= 0) {
                        it.remove();
                        break;
                    }
                    // Refresh live field in case player kept building/carving mid-wave.
                    computeWaveField(level, wave);
                    wave.cursorOffsetX = 0;
                }

                int wx = wave.maxX - wave.cursorOffsetX;
                for (int iz = 0; iz < wave.widthZ; iz++) {
                    int wz = wave.minZ + iz;
                    if (random.nextDouble() <= adaptChance) {
                        applyLiveColumn(level, wx, wz, wave.targetMoisture[wave.cursorOffsetX][iz], modifySoil, random);
                    }
                }
                wave.cursorOffsetX++;
            }
        }
    }

    private static void drainPendingEdits(final ServerLevel level) {
        Deque<BlockPos> queue = PENDING_EDITS.get(level.dimension());
        if (queue == null || queue.isEmpty()) {
            return;
        }
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        int minHeightDelta = Math.max(2, RainErosionConfig.minPlayerBarrierHeight);

        int budget = Math.min(queue.size(), 32);
        for (int i = 0; i < budget; i++) {
            BlockPos pos = queue.pollFirst();
            if (pos == null || !level.isLoaded(pos)) {
                continue;
            }
            int liveY = getEffectiveHeight(level, generator, randomState, pos.getX(), pos.getZ());
            int baseY = generator.getBaseHeight(pos.getX(), pos.getZ(), Heightmap.Types.OCEAN_FLOOR_WG, level, randomState);
            boolean significantDelta = Math.abs(liveY - baseY) >= minHeightDelta;
            boolean alreadyTracked = false;
            List<WindWave> waves = ACTIVE_WAVES.get(level.dimension());
            if (waves != null) {
                for (WindWave w : waves) {
                    if (w.overlaps(pos.getX(), pos.getZ())) {
                        alreadyTracked = true;
                        break;
                    }
                }
            }
            if (significantDelta || alreadyTracked) {
                triggerWaveAt(level, pos.getX(), pos.getZ());
            }
        }
    }

    private static void passiveBarrierDiscovery(final ServerLevel level) {
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        RandomSource random = level.getRandom();
        int minHeightDelta = Math.max(2, RainErosionConfig.minPlayerBarrierHeight);
        int radius = 56;
        BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

        for (ServerPlayer player : level.players()) {
            if (player.isSpectator()) {
                continue;
            }
            int px = player.getBlockX();
            int pz = player.getBlockZ();
            for (int i = 0; i < PASSIVE_SCAN_SAMPLES_PER_BURST; i++) {
                int x = px + random.nextInt(radius * 2 + 1) - radius;
                int z = pz + random.nextInt(radius * 2 + 1) - radius;
                probe.set(x, player.getBlockY(), z);
                if (!level.isLoaded(probe)) {
                    continue;
                }
                int liveY = getEffectiveHeight(level, generator, randomState, x, z);
                int baseY = generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, randomState);
                // Ignore trees, leaves, fences, and non-terrain blocks (only snow/dirt/stone/sand/masonry block wind).
                if (liveY - baseY >= minHeightDelta || baseY - liveY >= minHeightDelta) {
                    List<WindWave> existing = ACTIVE_WAVES.get(level.dimension());
                    boolean covered = false;
                    if (existing != null) {
                        for (WindWave w : existing) {
                            if (w.overlaps(x, z)) {
                                covered = true;
                                break;
                            }
                        }
                    }
                    if (!covered) {
                        // Also check that column isn't simply a vanilla village building (limit spam with wave cap).
                        triggerWaveAt(level, x, z);
                    }
                }
            }
        }
    }

    private static void computeWaveField(final ServerLevel level, final WindWave wave) {
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        int seaLevel = generator.getSeaLevel();
        int zCount = wave.widthZ;

        double[] cloud = new double[zCount];
        double[] nextCloud = new double[zCount];
        double[] prevElev = new double[zCount];

        for (int iz = 0; iz < zCount; iz++) {
            int wz = wave.minZ + iz;
            cloud[iz] = MoistureField.sampleCloudMoisture(level.getSeed(), generator, level, randomState, wave.maxX, wz);
            int startH = getEffectiveHeight(level, generator, randomState, wave.maxX, wz);
            prevElev[iz] = Math.max(seaLevel, startH);
        }

        double oceanEvap = RainErosionConfig.oceanEvapRate / 8.0;
        double baseLoss = RainErosionConfig.baseInlandRainLoss / 8.0;
        double oroLoss = RainErosionConfig.orographicLossPerBlock;
        double diffusion = Mth.clamp(RainErosionConfig.lateralDiffusion * 0.28, 0.0, 0.4);

        for (int ox = 0; ox < wave.widthX; ox++) {
            int wx = wave.maxX - ox;
            for (int iz = 0; iz < zCount; iz++) {
                int wz = wave.minZ + iz;
                int h = getEffectiveHeight(level, generator, randomState, wx, wz);
                double c = cloud[iz];
                double groundRain;

                if (h < seaLevel) {
                    c = Math.min(1.0, c + oceanEvap);
                    prevElev[iz] = seaLevel;
                    groundRain = c * 0.62;
                } else {
                    double elev = Math.max(seaLevel, h);
                    double climb = Math.max(0.0, elev - prevElev[iz]);
                    if (c < CONTINENTAL_EQUILIBRIUM) {
                        c = Math.min(CONTINENTAL_EQUILIBRIUM, c + CONTINENTAL_RECOVERY_PER_BLOCK);
                    }
                    double effectiveClimb = Math.max(0.0, climb - CLIMB_DEADZONE_PER_BLOCK);
                    double drop = baseLoss + effectiveClimb * oroLoss;
                    double precipFactor = 0.78 + Math.min(0.45, climb * 0.045);
                    groundRain = Mth.clamp(c * precipFactor, 0.0, 1.0);

                    // Splash extra orographic rain onto the 1..3 blocks directly East (windward side) of a sharp wall!
                    if (climb >= 3.0) {
                        float splashBoost = (float) Math.min(0.40, c * climb * 0.040);
                        for (int back = 1; back <= 3 && ox - back >= 0; back++) {
                            wave.targetMoisture[ox - back][iz] = Mth.clamp(wave.targetMoisture[ox - back][iz] + splashBoost, 0.0f, 1.0f);
                        }
                    }

                    c = Math.max(0.0, c - drop * (0.50 + 0.65 * c));
                    if (elev >= prevElev[iz]) {
                        prevElev[iz] = elev;
                    } else {
                        prevElev[iz] = Math.max(elev, prevElev[iz] - DESCENT_RELAX_PER_BLOCK);
                    }
                }

                cloud[iz] = c;
                wave.targetMoisture[ox][iz] = (float) Mth.clamp(groundRain, 0.0, 1.0);
            }

            if (diffusion > 0.0) {
                double halfD = diffusion * 0.5;
                double keep = 1.0 - diffusion;
                for (int iz = 0; iz < zCount; iz++) {
                    double left = cloud[Math.max(0, iz - 1)];
                    double self = cloud[iz];
                    double right = cloud[Math.min(zCount - 1, iz + 1)];
                    nextCloud[iz] = keep * self + halfD * (left + right);
                }
                System.arraycopy(nextCloud, 0, cloud, 0, zCount);
            }
        }
    }

    private static void applyLiveColumn(
            final ServerLevel level,
            final int wx,
            final int wz,
            final float liveMoisture,
            final boolean modifySoil,
            final RandomSource random
    ) {
        BlockPos checkPos = new BlockPos(wx, level.getSeaLevel(), wz);
        if (!level.isLoaded(checkPos)) {
            return;
        }
        int topY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, wx, wz) - 1;
        if (topY <= level.getMinY() || topY >= level.getMaxY() - 2) {
            return;
        }
        BlockPos surfacePos = new BlockPos(wx, topY, wz);
        BlockPos abovePos = surfacePos.above();
        // Protect interiors under solid roofs (leaves and natural logs don't count as roofs).
        if (hasSolidRoofAbove(level, abovePos)) {
            return;
        }
        if (level.getFluidState(abovePos).is(FluidTags.WATER) || level.getFluidState(surfacePos).is(FluidTags.WATER)) {
            return;
        }

        Holder<Biome> biomeHolder = level.getBiome(surfacePos);
        if (biomeHolder.is(BiomeTags.IS_OCEAN) || biomeHolder.is(BiomeTags.IS_DEEP_OCEAN)) {
            return;
        }

        BlockState ground = level.getBlockState(surfacePos);
        MoistureField.MoistureZone zone = MoistureField.classify(liveMoisture);
        float temp = biomeHolder.value().getBaseTemperature();
        boolean snowy = biomeHolder.value().coldEnoughToSnow(abovePos, level.getSeaLevel());

        switch (zone) {
            case RAIN_SHADOW -> applyLiveDrying(level, surfacePos, abovePos, ground, modifySoil, liveMoisture, true, random);
            case SEMI_ARID -> {
                if (random.nextFloat() < 0.35f) {
                    applyLiveDrying(level, surfacePos, abovePos, ground, false, liveMoisture, false, random);
                }
            }
            case HUMID -> applyLiveRegrowth(level, surfacePos, abovePos, ground, modifySoil, snowy, temp, false, random);
            case OROGRAPHIC_JUNGLE -> applyLiveRegrowth(level, surfacePos, abovePos, ground, modifySoil, snowy, temp, true, random);
            case MODERATE -> {
                // Recover dead bushes/dry grass softly when wind is restored (e.g. carved pass or cleared tree-shadow bug).
                BlockState above = level.getBlockState(abovePos);
                if ((above.is(Blocks.DEAD_BUSH) || above.is(Blocks.SHORT_DRY_GRASS) || above.is(Blocks.TALL_DRY_GRASS))
                        && isFertileSoil(ground) && random.nextFloat() < 0.65f) {
                    level.setBlock(abovePos, random.nextFloat() < 0.5f ? Blocks.SHORT_GRASS.defaultBlockState() : Blocks.AIR.defaultBlockState(), 3);
                }
            }
        }
    }

    private static void applyLiveDrying(
            final ServerLevel level,
            final BlockPos surfacePos,
            final BlockPos abovePos,
            final BlockState ground,
            final boolean modifySoil,
            final float moisture,
            final boolean fullShadow,
            final RandomSource random
    ) {
        // Wither whole natural trees atomically (leaves + trunk together) so no bald trunks or floating leaf shreds remain.
        // Player-placed hedges (PERSISTENT=true) and logs near man-made blocks are completely protected.
        if (fullShadow) {
            BlockPos.MutableBlockPos scan = new BlockPos.MutableBlockPos(surfacePos.getX(), abovePos.getY(), surfacePos.getZ());
            int maxScan = Math.min(abovePos.getY() + 28, level.getMaxY() - 1);
            for (int y = abovePos.getY(); y <= maxScan; y++) {
                scan.setY(y);
                BlockState st = level.getBlockState(scan);
                if (st.is(BlockTags.LEAVES) && st.hasProperty(LeavesBlock.PERSISTENT) && !st.getValue(LeavesBlock.PERSISTENT)) {
                    if (random.nextFloat() < 0.35f) {
                        witherWholeNaturalTree(level, scan.immutable());
                    }
                    break;
                }
            }
        }

        // Remove lush plants on the ground; cap dry flora via deterministic hash so it never accumulates endlessly.
        float dryRoll = columnHash(level.getSeed(), surfacePos.getX(), surfacePos.getZ(), 0xD7A41BL);
        float dryCap = fullShadow ? 0.032f : 0.012f;
        BlockState above = level.getBlockState(abovePos);
        if (isLushPlant(above)) {
            level.setBlock(abovePos, Blocks.AIR.defaultBlockState(), 3);
            if ((isFertileSoil(ground) || isSandySoil(ground)) && dryRoll < dryCap) {
                BlockState dry = dryRoll < dryCap * 0.3f ? Blocks.DEAD_BUSH.defaultBlockState() : Blocks.SHORT_DRY_GRASS.defaultBlockState();
                level.setBlock(abovePos, dry, 3);
            }
            level.sendParticles(ParticleTypes.WHITE_ASH, abovePos.getX() + 0.5, abovePos.getY() + 0.4, abovePos.getZ() + 0.5, 2, 0.2, 0.15, 0.2, 0.01);
        } else if (fullShadow && above.isAir() && (isFertileSoil(ground) || isSandySoil(ground)) && dryRoll < dryCap) {
            BlockState dry = dryRoll < dryCap * 0.3f ? Blocks.DEAD_BUSH.defaultBlockState() : Blocks.SHORT_DRY_GRASS.defaultBlockState();
            level.setBlock(abovePos, dry, 3);
        }

        // #6 Mud lifecycle: wet mud dries into packed mud in strong rain shadows.
        if (RainErosionConfig.enableMudLifecycle && fullShadow && ground.is(Blocks.MUD) && random.nextFloat() < 0.20f) {
            level.setBlock(surfacePos, Blocks.PACKED_MUD.defaultBlockState(), 3);
            level.sendParticles(ParticleTypes.WHITE_ASH, surfacePos.getX() + 0.5, surfacePos.getY() + 1.05, surfacePos.getZ() + 0.5, 2, 0.25, 0.08, 0.25, 0.01);
        }

        if (modifySoil && fullShadow && isGrassLike(ground) && random.nextFloat() < 0.18f) {
            BlockState target = moisture < RainErosionConfig.aridThreshold * 0.55f
                    ? Blocks.SAND.defaultBlockState()
                    : Blocks.COARSE_DIRT.defaultBlockState();
            level.setBlock(surfacePos, target, 3);
        }
    }

    /**
     * Bounded flood-fill removal of a single natural tree (non-persistent leaves + attached natural logs).
     * Aborts completely if any connected log sits near a man-made block (planks/cobblestone/fences/roofs/block entities).
     */
    private static void witherWholeNaturalTree(final ServerLevel level, final BlockPos seedLeaf) {
        final int maxBlocks = 140;
        Deque<BlockPos> queue = new ArrayDeque<>();
        Set<BlockPos> visited = new HashSet<>();
        List<BlockPos> leaves = new ArrayList<>();
        List<BlockPos> logs = new ArrayList<>();

        queue.add(seedLeaf);
        visited.add(seedLeaf);

        while (!queue.isEmpty() && visited.size() < maxBlocks) {
            BlockPos cur = queue.pollFirst();
            BlockState st = level.getBlockState(cur);
            boolean isNatLeaf = st.is(BlockTags.LEAVES) && st.hasProperty(LeavesBlock.PERSISTENT) && !st.getValue(LeavesBlock.PERSISTENT);
            boolean isNatLog = st.is(BlockTags.OVERWORLD_NATURAL_LOGS);
            if (!isNatLeaf && !isNatLog) {
                continue;
            }
            if (isNatLog && hasNearbyManMadeBlock(level, cur, 3)) {
                return; // Abort: likely a house, cabin, bridge, or decorative build!
            }
            if (isNatLeaf) {
                leaves.add(cur);
            } else {
                logs.add(cur);
            }

            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            continue;
                        }
                        if (isNatLeaf && Math.abs(dx) + Math.abs(dy) + Math.abs(dz) > 1) {
                            continue;
                        }
                        BlockPos next = cur.offset(dx, dy, dz);
                        // Bound canopy flood-fill within 5 blocks horizontally of the seed leaf so neighboring forest trees aren't merged.
                        if (Math.abs(next.getX() - seedLeaf.getX()) > 5 || Math.abs(next.getZ() - seedLeaf.getZ()) > 5) {
                            continue;
                        }
                        if (visited.contains(next) || !level.isLoaded(next)) {
                            continue;
                        }
                        BlockState nst = level.getBlockState(next);
                        boolean nextNatLeaf = nst.is(BlockTags.LEAVES) && nst.hasProperty(LeavesBlock.PERSISTENT) && !nst.getValue(LeavesBlock.PERSISTENT);
                        boolean nextNatLog = nst.is(BlockTags.OVERWORLD_NATURAL_LOGS);
                        if (nextNatLeaf || nextNatLog) {
                            visited.add(next);
                            queue.addLast(next);
                        }
                    }
                }
            }
        }

        // Only remove if this cluster really is bounded (not a giant interconnected mega-forest bridge).
        if (visited.size() >= maxBlocks) {
            return;
        }
        // Only remove logs that have no nearby persistent player leaves, and never leave bare trunks behind.
        for (BlockPos lp : leaves) {
            level.setBlock(lp, Blocks.AIR.defaultBlockState(), 3);
        }
        for (BlockPos logPos : logs) {
            level.setBlock(logPos, Blocks.AIR.defaultBlockState(), 3);
        }
        if (!leaves.isEmpty()) {
            BlockPos fx = leaves.getFirst();
            level.sendParticles(ParticleTypes.WHITE_ASH, fx.getX() + 0.5, fx.getY() + 0.5, fx.getZ() + 0.5, 6, 0.8, 0.6, 0.8, 0.02);
        }
    }

    private static boolean hasNearbyManMadeBlock(final ServerLevel level, final BlockPos center, final int radius) {
        BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) {
                        continue;
                    }
                    probe.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    if (!level.isLoaded(probe)) {
                        continue;
                    }
                    BlockState st = level.getBlockState(probe);
                    if (st.isAir() || st.is(BlockTags.LEAVES) || st.is(BlockTags.OVERWORLD_NATURAL_LOGS) || st.is(BlockTags.DIRT)) {
                        continue;
                    }
                    if (st.is(BlockTags.PLANKS) || st.is(BlockTags.STAIRS) || st.is(BlockTags.SLABS)
                            || st.is(BlockTags.FENCES) || st.is(BlockTags.WALLS) || st.is(BlockTags.DOORS)
                            || st.is(BlockTags.TRAPDOORS) || st.is(BlockTags.STONE_BRICKS) || st.is(BlockTags.WOOL)
                            || st.is(BlockTags.WOOL_CARPETS) || st.is(BlockTags.BEDS) || st.is(BlockTags.CONCRETE)
                            || st.is(Blocks.COBBLESTONE) || st.is(Blocks.BRICKS) || st.is(Blocks.GLASS)
                            || st.is(Blocks.TORCH) || st.is(Blocks.WALL_TORCH) || st.is(Blocks.LANTERN)
                            || st.hasBlockEntity()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void applyLiveRegrowth(
            final ServerLevel level,
            final BlockPos surfacePos,
            final BlockPos abovePos,
            final BlockState ground,
            final boolean modifySoil,
            final boolean snowy,
            final float temp,
            final boolean jungleZone,
            final RandomSource random
    ) {
        if (snowy || !isFertileSoil(ground)) {
            return;
        }

        if (modifySoil && ground.is(Blocks.COARSE_DIRT) && random.nextFloat() < 0.2f) {
            level.setBlock(surfacePos, Blocks.GRASS_BLOCK.defaultBlockState(), 3);
        } else if (modifySoil && jungleZone && isGrassLike(ground) && random.nextFloat() < 0.06f) {
            level.setBlock(surfacePos, Blocks.MOSS_BLOCK.defaultBlockState(), 3);
        }

        BlockState above = level.getBlockState(abovePos);
        boolean isDryFlora = above.is(Blocks.DEAD_BUSH) || above.is(Blocks.SHORT_DRY_GRASS) || above.is(Blocks.TALL_DRY_GRASS);
        if (!above.isAir() && !isDryFlora) {
            return;
        }

        float roll = random.nextFloat();
        if (jungleZone && roll < 0.012f && !hasAdjacentLogOrSapling(level, abovePos)) {
            BlockState sapling = temp < 0.3f
                    ? Blocks.SPRUCE_SAPLING.defaultBlockState()
                    : (temp >= 0.6f ? Blocks.JUNGLE_SAPLING.defaultBlockState() : Blocks.OAK_SAPLING.defaultBlockState());
            level.setBlock(abovePos, sapling, 3);
            level.sendParticles(ParticleTypes.HAPPY_VILLAGER, abovePos.getX() + 0.5, abovePos.getY() + 0.4, abovePos.getZ() + 0.5, 3, 0.25, 0.2, 0.25, 0.02);
        } else if (roll < (jungleZone ? 0.22f : 0.10f)) {
            BlockState sprout;
            float pick = random.nextFloat();
            if (jungleZone && pick < 0.18f && level.isEmptyBlock(abovePos.above())) {
                DoublePlantBlock.placeAt(level, Blocks.LARGE_FERN.defaultBlockState(), abovePos, 3);
                level.sendParticles(ParticleTypes.SPLASH, abovePos.getX() + 0.5, abovePos.getY() + 0.4, abovePos.getZ() + 0.5, 2, 0.2, 0.1, 0.2, 0.02);
                return;
            } else if (pick < 0.38f) {
                sprout = Blocks.FERN.defaultBlockState();
            } else if (pick < 0.58f) {
                sprout = Blocks.SHORT_GRASS.defaultBlockState();
            } else if (pick < 0.72f) {
                sprout = Blocks.WILDFLOWERS.defaultBlockState();
            } else if (pick < 0.86f && jungleZone) {
                sprout = Blocks.MOSS_CARPET.defaultBlockState();
            } else {
                sprout = Blocks.BUSH.defaultBlockState();
            }
            level.setBlock(abovePos, sprout, 3);
            level.sendParticles(ParticleTypes.SPLASH, abovePos.getX() + 0.5, abovePos.getY() + 0.4, abovePos.getZ() + 0.5, 2, 0.2, 0.1, 0.2, 0.02);
        }
    }

    /**
     * Terrain-only wind height: trees, logs, leaves, wood, fences, plants, and non-terrain blocks do NOT block wind.
     * Only solid earth, snow/ice, sand/gravel/clay, stone, and heavy masonry blocks (bricks/terracotta/concrete/obsidian) count.
     */
    private static int getEffectiveHeight(
            final ServerLevel level,
            final ChunkGenerator generator,
            final RandomState randomState,
            final int x,
            final int z
    ) {
        BlockPos probe = new BlockPos(x, level.getSeaLevel(), z);
        if (level.isLoaded(probe)) {
            int seaLevel = generator.getSeaLevel();
            int startY = Math.min(level.getMaxY() - 1, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1);
            int minY = Math.max(level.getMinY(), startY - 32);
            BlockPos.MutableBlockPos scan = new BlockPos.MutableBlockPos(x, startY, z);

            for (int y = startY; y >= minY; y--) {
                scan.setY(y);
                BlockState st = level.getBlockState(scan);
                if (st.isAir()) {
                    continue;
                }
                if (st.getFluidState().is(FluidTags.WATER)) {
                    if (y <= seaLevel) {
                        int floor = generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, randomState);
                        return Math.min(floor, seaLevel - 1);
                    }
                    continue;
                }
                if (isTerrainBarrierBlock(st)) {
                    return y + 1;
                }
            }
            return generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, randomState);
        }
        return generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, randomState);
    }

    public static boolean isTerrainBarrierBlock(final BlockState st) {
        if (st.isAir()
                || st.is(BlockTags.LOGS)
                || st.is(BlockTags.OVERWORLD_NATURAL_LOGS)
                || st.is(BlockTags.LEAVES)
                || st.is(BlockTags.PLANKS)
                || st.is(BlockTags.FENCES)
                || st.is(BlockTags.DOORS)
                || st.is(BlockTags.TRAPDOORS)
                || st.is(BlockTags.STAIRS)
                || st.is(BlockTags.SLABS)
                || st.is(BlockTags.WOOL)
                || st.is(BlockTags.WOOL_CARPETS)
                || st.is(BlockTags.BEDS)
                || st.hasBlockEntity()) {
            return false;
        }
        return st.is(BlockTags.BASE_STONE_OVERWORLD)
                || st.is(BlockTags.DIRT)
                || st.is(BlockTags.SAND)
                || st.is(BlockTags.MUD)
                || st.is(BlockTags.ICE)
                || st.is(BlockTags.STONE_BRICKS)
                || st.is(BlockTags.TERRACOTTA)
                || st.is(BlockTags.BADLANDS_TERRACOTTA)
                || st.is(BlockTags.CONCRETE)
                || st.is(Blocks.SNOW_BLOCK)
                || st.is(Blocks.POWDER_SNOW)
                || st.is(Blocks.GRAVEL)
                || st.is(Blocks.CLAY)
                || st.is(Blocks.DIRT_PATH)
                || st.is(Blocks.FARMLAND)
                || st.is(Blocks.COBBLESTONE)
                || st.is(Blocks.MOSSY_COBBLESTONE)
                || st.is(Blocks.SMOOTH_STONE)
                || st.is(Blocks.DEEPSLATE)
                || st.is(Blocks.COBBLED_DEEPSLATE)
                || st.is(Blocks.DEEPSLATE_BRICKS)
                || st.is(Blocks.DEEPSLATE_TILES)
                || st.is(Blocks.POLISHED_DEEPSLATE)
                || st.is(Blocks.BRICKS)
                || st.is(Blocks.MUD_BRICKS)
                || st.is(Blocks.PACKED_MUD)
                || st.is(Blocks.SANDSTONE)
                || st.is(Blocks.RED_SANDSTONE)
                || st.is(Blocks.OBSIDIAN)
                || st.is(Blocks.CRYING_OBSIDIAN)
                || st.is(Blocks.SOUL_SAND)
                || st.is(Blocks.SOUL_SOIL);
    }

    private static float columnHash(final long seed, final int x, final int z, final long salt) {
        long h = seed ^ (x * 0x9E3779B97F4A7C15L) ^ (z * 0xBF58476D1CE4E5B9L) ^ salt;
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        h ^= (h >>> 31);
        return ((h >>> 40) & 0xFFFFFF) / (float) 0x1000000;
    }

    private static boolean hasSolidRoofAbove(final ServerLevel level, final BlockPos startPos) {
        int maxScan = Math.min(startPos.getY() + 30, level.getMaxY() - 1);
        BlockPos.MutableBlockPos scan = new BlockPos.MutableBlockPos(startPos.getX(), startPos.getY(), startPos.getZ());
        for (int y = startPos.getY(); y <= maxScan; y++) {
            scan.setY(y);
            BlockState st = level.getBlockState(scan);
            if (!st.isAir() && st.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES) && !st.is(BlockTags.OVERWORLD_NATURAL_LOGS)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAdjacentLogOrSapling(final ServerLevel level, final BlockPos pos) {
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                BlockState st = level.getBlockState(pos.offset(dx, 0, dz));
                if (st.is(BlockTags.LOGS) || st.is(BlockTags.SAPLINGS)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isLushPlant(final BlockState st) {
        return st.is(Blocks.SHORT_GRASS)
                || st.is(Blocks.TALL_GRASS)
                || st.is(Blocks.FERN)
                || st.is(Blocks.LARGE_FERN)
                || st.is(Blocks.BUSH)
                || st.is(Blocks.FIREFLY_BUSH)
                || st.is(Blocks.SWEET_BERRY_BUSH)
                || st.is(Blocks.WILDFLOWERS)
                || st.is(Blocks.PINK_PETALS)
                || st.is(Blocks.LEAF_LITTER)
                || st.is(Blocks.MOSS_CARPET)
                || st.is(Blocks.PALE_MOSS_CARPET)
                || st.is(Blocks.SUGAR_CANE)
                || st.is(Blocks.BAMBOO)
                || st.is(Blocks.VINE)
                || st.is(BlockTags.FLOWERS);
    }

    private static boolean isGrassLike(final BlockState st) {
        return st.is(Blocks.GRASS_BLOCK) || st.is(Blocks.PODZOL) || st.is(Blocks.MYCELIUM) || st.is(Blocks.MOSS_BLOCK);
    }

    private static boolean isFertileSoil(final BlockState st) {
        return st.is(BlockTags.DIRT) || st.is(Blocks.GRASS_BLOCK) || st.is(Blocks.MOSS_BLOCK) || st.is(Blocks.MUD);
    }

    private static boolean isSandySoil(final BlockState st) {
        return st.is(Blocks.SAND) || st.is(Blocks.RED_SAND);
    }
}
