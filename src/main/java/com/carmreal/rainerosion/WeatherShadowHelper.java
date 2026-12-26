package com.carmreal.rainerosion;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-speed cached rain-shadow lookup shared by weather Mixins and client atmosphere particles.
 *
 * <p>Caches boolean rain-shadow results on a 4x4-block horizontal grid with a 40-tick (2-second) TTL so
 * {@code WeatherEffectRenderer} stays buttery smooth at high frame rates while reacting promptly to
 * player-built terrain/stone/snow walls and carved mountain passes.
 */
public final class WeatherShadowHelper {
    private static final int TTL_TICKS = 40;
    private static final int MAX_CACHE_ENTRIES = 4096;
    private static final int CLIENT_FETCH_BLOCKS = 128;
    private static final double DESCENT_RELAX_PER_BLOCK = 0.40;
    private static final double CLIMB_DEADZONE_PER_BLOCK = 0.225;
    private static final double CONTINENTAL_RECOVERY_PER_BLOCK = 0.015 / 8.0;
    private static final double CONTINENTAL_EQUILIBRIUM = 0.64;

    private record CacheEntry(float moisture, boolean rainShadow, long expiresAtTick) {
    }

    private static final Map<Long, CacheEntry> SERVER_CACHE = new ConcurrentHashMap<>();
    private static final Map<Long, CacheEntry> CLIENT_CACHE = new ConcurrentHashMap<>();

    private WeatherShadowHelper() {
    }

    public static void clearCaches() {
        SERVER_CACHE.clear();
        CLIENT_CACHE.clear();
    }

    private static long cellKey(final int x, final int z) {
        int cx = x >> 2;
        int cz = z >> 2;
        return (((long) cx) << 32) ^ (cz & 0xFFFFFFFFL);
    }

    public static boolean isInRainShadowServer(final ServerLevel level, final int worldX, final int worldZ) {
        if (!RainErosionConfig.enableTrueWeatherRainShadow || level.dimension() != Level.OVERWORLD) {
            return false;
        }
        return getServerMoisture(level, worldX, worldZ) < RainErosionConfig.aridThreshold;
    }

    public static float getServerMoisture(final ServerLevel level, final int worldX, final int worldZ) {
        long now = level.getGameTime();
        long key = cellKey(worldX, worldZ);
        CacheEntry cached = SERVER_CACHE.get(key);
        if (cached != null && now < cached.expiresAtTick()) {
            return cached.moisture();
        }
        if (SERVER_CACHE.size() >= MAX_CACHE_ENTRIES) {
            SERVER_CACHE.clear();
        }
        float m = DynamicWindShadowManager.sampleLiveMoisture(level, (worldX & ~3) + 2, (worldZ & ~3) + 2);
        SERVER_CACHE.put(key, new CacheEntry(m, m < RainErosionConfig.aridThreshold, now + TTL_TICKS));
        return m;
    }

    public static boolean isInRainShadowClient(final ClientLevel level, final int worldX, final int worldZ) {
        if (!RainErosionConfig.enableTrueWeatherRainShadow || level.dimension() != Level.OVERWORLD) {
            return false;
        }
        return getClientMoisture(level, worldX, worldZ) < RainErosionConfig.aridThreshold;
    }

    public static float getClientMoisture(final ClientLevel level, final int worldX, final int worldZ) {
        long now = level.getGameTime();
        long key = cellKey(worldX, worldZ);
        CacheEntry cached = CLIENT_CACHE.get(key);
        if (cached != null && now < cached.expiresAtTick()) {
            return cached.moisture();
        }
        if (CLIENT_CACHE.size() >= MAX_CACHE_ENTRIES) {
            CLIENT_CACHE.clear();
        }
        float m = computeClientMoisture(level, (worldX & ~3) + 2, (worldZ & ~3) + 2);
        CLIENT_CACHE.put(key, new CacheEntry(m, m < RainErosionConfig.aridThreshold, now + TTL_TICKS));
        return m;
    }

    /**
     * Pure client-side East (+X) &rarr; West (-X) ray over loaded terrain-only blocks (zero cross-thread server access).
     */
    private static float computeClientMoisture(final ClientLevel level, final int targetX, final int targetZ) {
        int seaLevel = level.getSeaLevel();
        int startX = targetX + CLIENT_FETCH_BLOCKS;
        double cloud = RainErosionConfig.continentalBaseMoisture;
        double oceanEvap = RainErosionConfig.oceanEvapRate / 8.0;
        double baseLoss = RainErosionConfig.baseInlandRainLoss / 8.0;
        double oroLoss = RainErosionConfig.orographicLossPerBlock;

        int startH = getClientTerrainHeight(level, startX, targetZ, seaLevel);
        double prevElev = startH < 0 ? seaLevel : Math.max(seaLevel, startH);
        double groundRain = cloud * 0.78;
        BlockPos.MutableBlockPos scan = new BlockPos.MutableBlockPos();

        for (int wx = startX - 1; wx >= targetX; wx--) {
            int h = getClientTerrainHeight(level, wx, targetZ, seaLevel, scan);
            if (h < 0) {
                continue;
            }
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

    private static int getClientTerrainHeight(final ClientLevel level, final int x, final int z, final int seaLevel) {
        return getClientTerrainHeight(level, x, z, seaLevel, new BlockPos.MutableBlockPos());
    }

    private static int getClientTerrainHeight(
            final ClientLevel level,
            final int x,
            final int z,
            final int seaLevel,
            final BlockPos.MutableBlockPos scan
    ) {
        if (!level.hasChunk(x >> 4, z >> 4)) {
            return -1;
        }
        int startY = Math.min(level.getMaxY() - 1, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1);
        int minY = Math.max(level.getMinY(), startY - 36);
        for (int y = startY; y >= minY; y--) {
            scan.set(x, y, z);
            BlockState st = level.getBlockState(scan);
            if (st.isAir()) {
                continue;
            }
            if (st.getFluidState().is(FluidTags.WATER)) {
                if (y <= seaLevel) {
                    return seaLevel - 1;
                }
                continue;
            }
            if (DynamicWindShadowManager.isTerrainBarrierBlock(st)) {
                return y + 1;
            }
        }
        return seaLevel;
    }
}
