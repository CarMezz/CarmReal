package com.carmreal.rainerosion;

import net.minecraft.util.Mth;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Deterministic regional cloud-moisture and orographic rain-shadow simulator.
 *
 * <p>Direction verified directly from Minecraft 26.3 {@code net.minecraft.client.renderer.CloudRenderer}:
 * {@code cloudX = cameraPosition.x + cloudOffset * 0.030000001F} with UBO translation {@code -xInCell},
 * meaning vanilla clouds drift strictly toward <b>West (-X)</b> at {@code 0.6 blocks/s} ({@code 12} blocks/cell).
 * Consequently, wind originates from <b>East (+X)</b> and carries moisture toward <b>West (-X)</b>:
 * <ul>
 *     <li>Over ocean/water ({@code floorY < seaLevel}), clouds evaporate and accumulate moisture.</li>
 *     <li>Over land, clouds steadily shed moisture and dump extra orographic rain when forced to climb slopes.</li>
 *     <li>Leeward (West-facing) sides behind mountain ridges fall into dry rain shadows.</li>
 *     <li>Cross-wind (North-South) diffusion lets moisture flow through mountain gaps/passes and fan out behind them.</li>
 * </ul>
 */
public final class MoistureField {
    /** Vanilla cloud drift direction along X (West = -1). */
    public static final int CLOUD_DRIFT_DIR_X = -1;
    /** Upwind origin direction along X (East = +1). */
    public static final int WIND_ORIGIN_DIR_X = 1;
    /** Vanilla cloud drift speed in blocks per second (0.03 blocks/tick * 20 ticks/s). */
    public static final float VANILLA_CLOUD_SPEED_BLOCKS_PER_SEC = 0.6f;
    /** Vanilla cloud texture pixel size in blocks. */
    public static final int VANILLA_CLOUD_CELL_BLOCKS = 12;

    private static final int TILE_CELLS = 16;
    private static final int MARGIN_Z_CELLS = 8;
    private static final int MAX_CACHED_TILES = 384;
    private static final double DESCENT_RELAX_BLOCKS_PER_CELL = 3.2;
    private static final double CLIMB_DEADZONE_PER_CELL = 1.8;
    private static final double CONTINENTAL_RECOVERY_PER_CELL = 0.015;
    private static final double CONTINENTAL_EQUILIBRIUM = 0.64;

    private static final ConcurrentHashMap<TileKey, MoistureTile> CACHE = new ConcurrentHashMap<>();

    private MoistureField() {
    }

    public static void clearCache() {
        CACHE.clear();
    }

    public enum MoistureZone {
        RAIN_SHADOW,
        SEMI_ARID,
        MODERATE,
        HUMID,
        OROGRAPHIC_JUNGLE
    }

    public record SampleInfo(
            float groundMoisture,
            float cloudMoisture,
            int terrainHeight,
            boolean isOcean,
            int distanceToOceanEastBlocks,
            int maxUpwindPeakAboveHere,
            MoistureZone zone
    ) {
    }

    private record TileKey(long seed, int tileX, int tileZ, int step, int fetchCells) {
    }

    private static final class MoistureTile {
        // Indexed [cellX][cellZ] for 0..TILE_CELLS inclusive so bilinear interpolation never misses edges.
        final float[][] ground = new float[TILE_CELLS + 1][TILE_CELLS + 1];
        final float[][] cloud = new float[TILE_CELLS + 1][TILE_CELLS + 1];
    }

    public static MoistureZone classify(final float moisture) {
        if (moisture < RainErosionConfig.aridThreshold) {
            return MoistureZone.RAIN_SHADOW;
        }
        if (moisture < RainErosionConfig.semiAridThreshold) {
            return MoistureZone.SEMI_ARID;
        }
        if (moisture < RainErosionConfig.humidThreshold) {
            return MoistureZone.MODERATE;
        }
        if (moisture < RainErosionConfig.jungleThreshold) {
            return MoistureZone.HUMID;
        }
        return MoistureZone.OROGRAPHIC_JUNGLE;
    }

    /**
     * Smoothly sampled ground moisture in {@code [0, 1]} at world position {@code (worldX, worldZ)}.
     */
    public static float sampleMoisture(
            final long seed,
            final ChunkGenerator generator,
            final LevelHeightAccessor heightAccessor,
            final RandomState randomState,
            final int worldX,
            final int worldZ
    ) {
        int step = Math.max(4, RainErosionConfig.sampleStep);
        double gx = (double) worldX / step;
        double gz = (double) worldZ / step;
        int cellX = Mth.floor(gx);
        int cellZ = Mth.floor(gz);
        float fx = (float) (gx - cellX);
        float fz = (float) (gz - cellZ);

        int tileX = Math.floorDiv(cellX, TILE_CELLS);
        int tileZ = Math.floorDiv(cellZ, TILE_CELLS);
        int localX = cellX - tileX * TILE_CELLS;
        int localZ = cellZ - tileZ * TILE_CELLS;

        MoistureTile tile = getOrComputeTile(seed, generator, heightAccessor, randomState, tileX, tileZ, step);

        float m00 = tile.ground[localX][localZ];
        float m10 = tile.ground[localX + 1][localZ];
        float m01 = tile.ground[localX][localZ + 1];
        float m11 = tile.ground[localX + 1][localZ + 1];

        float m0 = Mth.lerp(fx, m00, m10);
        float m1 = Mth.lerp(fx, m01, m11);
        return Mth.clamp(Mth.lerp(fz, m0, m1), 0.0f, 1.0f);
    }

    public static float sampleCloudMoisture(
            final long seed,
            final ChunkGenerator generator,
            final LevelHeightAccessor heightAccessor,
            final RandomState randomState,
            final int worldX,
            final int worldZ
    ) {
        int step = Math.max(4, RainErosionConfig.sampleStep);
        int cellX = Math.floorDiv(worldX, step);
        int cellZ = Math.floorDiv(worldZ, step);
        int tileX = Math.floorDiv(cellX, TILE_CELLS);
        int tileZ = Math.floorDiv(cellZ, TILE_CELLS);
        int localX = cellX - tileX * TILE_CELLS;
        int localZ = cellZ - tileZ * TILE_CELLS;
        MoistureTile tile = getOrComputeTile(seed, generator, heightAccessor, randomState, tileX, tileZ, step);
        return Mth.clamp(tile.cloud[localX][localZ], 0.0f, 1.0f);
    }

    public static SampleInfo inspectColumn(
            final long seed,
            final ChunkGenerator generator,
            final LevelHeightAccessor heightAccessor,
            final RandomState randomState,
            final int worldX,
            final int worldZ
    ) {
        int step = Math.max(4, RainErosionConfig.sampleStep);
        int fetchCells = Math.max(16, RainErosionConfig.upwindFetchCells);
        int seaLevel = generator.getSeaLevel();
        int hereY = generator.getBaseHeight(worldX, worldZ, Heightmap.Types.OCEAN_FLOOR_WG, heightAccessor, randomState);
        boolean isOcean = hereY < seaLevel;

        int distOcean = -1;
        int maxPeakAbove = 0;
        for (int i = 1; i <= fetchCells; i++) {
            int probeX = worldX + i * step * WIND_ORIGIN_DIR_X;
            int h = generator.getBaseHeight(probeX, worldZ, Heightmap.Types.OCEAN_FLOOR_WG, heightAccessor, randomState);
            if (distOcean < 0 && h < seaLevel) {
                distOcean = i * step;
            }
            if (h > hereY && h - hereY > maxPeakAbove) {
                maxPeakAbove = h - hereY;
            }
        }

        float m = sampleMoisture(seed, generator, heightAccessor, randomState, worldX, worldZ);
        float c = sampleCloudMoisture(seed, generator, heightAccessor, randomState, worldX, worldZ);
        return new SampleInfo(m, c, hereY, isOcean, distOcean, maxPeakAbove, classify(m));
    }

    private static MoistureTile getOrComputeTile(
            final long seed,
            final ChunkGenerator generator,
            final LevelHeightAccessor heightAccessor,
            final RandomState randomState,
            final int tileX,
            final int tileZ,
            final int step
    ) {
        int fetchCells = Math.max(16, RainErosionConfig.upwindFetchCells);
        TileKey key = new TileKey(seed, tileX, tileZ, step, fetchCells);
        MoistureTile existing = CACHE.get(key);
        if (existing != null) {
            return existing;
        }

        if (CACHE.size() >= MAX_CACHED_TILES) {
            CACHE.clear();
        }

        MoistureTile computed = computeTile(generator, heightAccessor, randomState, tileX, tileZ, step, fetchCells);
        CACHE.putIfAbsent(key, computed);
        return CACHE.getOrDefault(key, computed);
    }

    private static MoistureTile computeTile(
            final ChunkGenerator generator,
            final LevelHeightAccessor heightAccessor,
            final RandomState randomState,
            final int tileX,
            final int tileZ,
            final int step,
            final int fetchCells
    ) {
        MoistureTile tile = new MoistureTile();
        int seaLevel = generator.getSeaLevel();
        int baseCellX = tileX * TILE_CELLS;
        int baseCellZ = tileZ * TILE_CELLS;

        int zCount = TILE_CELLS + 1 + 2 * MARGIN_Z_CELLS;
        // Start East (baseCellX + TILE_CELLS + fetchCells) and march West to baseCellX.
        int startCellX = baseCellX + TILE_CELLS + fetchCells;
        int endCellX = baseCellX;

        double[] cloudMoisture = new double[zCount];
        double[] nextCloud = new double[zCount];
        double[] prevElev = new double[zCount];

        double initialMoisture = RainErosionConfig.continentalBaseMoisture;
        double oceanEvap = RainErosionConfig.oceanEvapRate;
        double baseLoss = RainErosionConfig.baseInlandRainLoss;
        double oroLossPerBlock = RainErosionConfig.orographicLossPerBlock;
        double diffusion = Mth.clamp(RainErosionConfig.lateralDiffusion, 0.0, 0.6);

        for (int iz = 0; iz < zCount; iz++) {
            cloudMoisture[iz] = initialMoisture;
            prevElev[iz] = seaLevel;
        }

        // March strictly along vanilla cloud drift direction: East (+X) -> West (-X).
        for (int cx = startCellX; cx >= endCellX; cx--) {
            int wx = cx * step;
            int localX = cx - baseCellX;
            boolean store = localX >= 0 && localX <= TILE_CELLS;

            for (int iz = 0; iz < zCount; iz++) {
                int cz = baseCellZ + iz - MARGIN_Z_CELLS;
                int wz = cz * step;
                int floorY = generator.getBaseHeight(wx, wz, Heightmap.Types.OCEAN_FLOOR_WG, heightAccessor, randomState);

                double c = cloudMoisture[iz];
                double groundRain;

                if (floorY < seaLevel) {
                    // Over ocean/deep water: cloud absorbs evaporated moisture (example1 rule).
                    c = Math.min(1.0, c + oceanEvap);
                    prevElev[iz] = seaLevel;
                    groundRain = c * 0.62;
                } else {
                    double elev = Math.max(seaLevel, floorY);
                    double climb = Math.max(0.0, elev - prevElev[iz]);
                    // Scale consistently when sampleStep differs from 8 blocks.
                    double stepScale = step / 8.0;

                    // Gentle continental recharge keeps flat plains moderate instead of drying the entire continent west of one hill.
                    if (c < CONTINENTAL_EQUILIBRIUM) {
                        c = Math.min(CONTINENTAL_EQUILIBRIUM, c + CONTINENTAL_RECOVERY_PER_CELL * stepScale);
                    }

                    // Small undulations stay below the deadzone; real mountains trigger strong orographic dumping.
                    double effectiveClimb = Math.max(0.0, climb - CLIMB_DEADZONE_PER_CELL * stepScale);
                    double drop = baseLoss * stepScale + effectiveClimb * oroLossPerBlock;
                    double precipFactor = 0.78 + Math.min(0.45, climb * 0.045);
                    groundRain = Mth.clamp(c * precipFactor, 0.0, 1.0);

                    // Deplete cloud moisture; steep mountain climbs cast real leeward rain shadows without killing gentle plains.
                    double consumed = drop * (0.50 + 0.65 * c);
                    c = Math.max(0.0, c - consumed);

                    // Maintain effective cloud crest height slowly so narrow valleys behind peaks remain shadowed.
                    if (elev >= prevElev[iz]) {
                        prevElev[iz] = elev;
                    } else {
                        prevElev[iz] = Math.max(elev, prevElev[iz] - DESCENT_RELAX_BLOCKS_PER_CELL * stepScale);
                    }
                }

                cloudMoisture[iz] = c;

                if (store) {
                    int localZ = iz - MARGIN_Z_CELLS;
                    if (localZ >= 0 && localZ <= TILE_CELLS) {
                        tile.ground[localX][localZ] = (float) Mth.clamp(groundRain, 0.0, 1.0);
                        tile.cloud[localX][localZ] = (float) Mth.clamp(c, 0.0, 1.0);
                    }
                }
            }

            // Cross-wind diffusion: lets moist air sneak through mountain passes/gaps and spread behind them.
            if (diffusion > 0.0) {
                double halfD = diffusion * 0.5;
                double keep = 1.0 - diffusion;
                for (int iz = 0; iz < zCount; iz++) {
                    double left = cloudMoisture[Math.max(0, iz - 1)];
                    double self = cloudMoisture[iz];
                    double right = cloudMoisture[Math.min(zCount - 1, iz + 1)];
                    nextCloud[iz] = keep * self + halfD * (left + right);
                }
                System.arraycopy(nextCloud, 0, cloudMoisture, 0, zCount);
            }
        }

        return tile;
    }
}
