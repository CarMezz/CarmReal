package com.carmreal.rainerosion;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.feature.Feature;

/**
 * World-generation vegetation pass driven by {@link MoistureField} (aligned to vanilla cloud drift West / -X).
 *
 * <p>Never modifies vanilla biome assignments or registry entries. Instead, shapes flora density and species
 * within existing biomes:
 * <ul>
 *     <li>Rain shadows (leeward / West of ridges): clears natural trees &amp; lush plants, scatters dry grass/dead bushes.</li>
 *     <li>Semi-arid transition: probabilistically thins flora, leaving rare lone surviving trees.</li>
 *     <li>Humid windward slopes: adds undergrowth, ferns, flowers, leaf litter, vines, and extra trees.</li>
 *     <li>Orographic jungle zone: creates lush multi-layered trees, jungle bushes, vines, large ferns, moss carpet, and bamboo.</li>
 * </ul>
 */
public record OrographicVegetationFeature() implements Feature {
    public static final MapCodec<OrographicVegetationFeature> CODEC = MapCodec.unit(OrographicVegetationFeature::new);

    @Override
    public MapCodec<OrographicVegetationFeature> codec() {
        return CODEC;
    }

    @Override
    public boolean place(final WorldGenLevel level, final ChunkGenerator chunkGenerator, final RandomSource random, final BlockPos origin) {
        if (!RainErosionConfig.enableOrographicVegetation) {
            return false;
        }

        long seed = level.getSeed();
        RandomState randomState = level.getLevel().getChunkSource().randomState();
        boolean modifySurfaceSoil = level.getLevel().getGameRules().get(RainErosionMod.MODIFY_SURFACE_SOIL.get());
        int seaLevel = chunkGenerator.getSeaLevel();
        int chunkMinX = (origin.getX() >> 4) << 4;
        int chunkMinZ = (origin.getZ() >> 4) << 4;
        int maxY = level.getMaxY();

        boolean changedAny = false;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int lx = 0; lx < 16; lx++) {
            int wx = chunkMinX + lx;
            for (int lz = 0; lz < 16; lz++) {
                int wz = chunkMinZ + lz;
                float moisture = MoistureField.sampleMoisture(seed, chunkGenerator, level, randomState, wx, wz);
                MoistureField.MoistureZone zone = MoistureField.classify(moisture);

                // Solid terrain surface below leaves/plants.
                int topY = level.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, wx, wz) - 1;
                if (topY <= level.getMinY() || topY >= maxY - 2) {
                    continue;
                }

                cursor.set(wx, topY, wz);
                if (!level.ensureCanWrite(cursor)) {
                    continue;
                }

                Holder<Biome> biomeHolder = level.getBiome(cursor);
                if (biomeHolder.is(BiomeTags.IS_OCEAN) || biomeHolder.is(BiomeTags.IS_DEEP_OCEAN)) {
                    continue;
                }

                BlockPos surfacePos = cursor.immutable();
                BlockPos abovePos = surfacePos.above();
                if (level.getFluidState(abovePos).is(FluidTags.WATER) || level.getFluidState(surfacePos).is(FluidTags.WATER)) {
                    continue;
                }

                BlockState ground = level.getBlockState(surfacePos);
                if (ground.isAir() || ground.is(BlockTags.ICE) || ground.is(BlockTags.LEAVES)) {
                    continue;
                }

                float temp = biomeHolder.value().getBaseTemperature();
                boolean snowy = biomeHolder.value().coldEnoughToSnow(abovePos, seaLevel);
                float roll = columnHash(seed, wx, wz, 0x51A7E3L);
                float roll2 = columnHash(seed, wx, wz, 0x9E3779B9L);
                boolean inInterior = lx >= 2 && lx <= 13 && lz >= 2 && lz <= 13;

                switch (zone) {
                    case RAIN_SHADOW -> changedAny |= applyRainShadow(level, surfacePos, ground, topY, maxY, temp, moisture, modifySurfaceSoil, roll, roll2);
                    case SEMI_ARID -> changedAny |= applySemiArid(level, seed, surfacePos, ground, topY, maxY, moisture, roll);
                    case MODERATE -> {
                        // Preserve vanilla vegetation in moderate zones.
                        if (!snowy && isFertileSoil(ground) && level.isEmptyBlock(abovePos) && moisture > 0.54f && roll < 0.08f) {
                            safeSet(level, abovePos, Blocks.WILDFLOWERS.defaultBlockState());
                            changedAny = true;
                        }
                    }
                    case HUMID -> changedAny |= applyHumid(level, biomeHolder, surfacePos, ground, snowy, temp, moisture, inInterior, roll, roll2, random);
                    case OROGRAPHIC_JUNGLE -> changedAny |= applyOrographicJungle(level, biomeHolder, surfacePos, ground, snowy, temp, moisture, modifySurfaceSoil, inInterior, roll, roll2, random);
                }
            }
        }

        return changedAny;
    }

    private static boolean applyRainShadow(
            final WorldGenLevel level,
            final BlockPos surfacePos,
            final BlockState ground,
            final int topY,
            final int maxY,
            final float temp,
            final float moisture,
            final boolean modifySurfaceSoil,
            final float roll,
            final float roll2
    ) {
        boolean changed = false;
        // Strip natural trees and lush vegetation in the rain shadow.
        changed |= clearNaturalVegetationColumn(level, surfacePos.getX(), surfacePos.getZ(), topY + 1, Math.min(topY + 34, maxY - 1), true);

        // Optional soil drying (controlled by gamerule rain_erosion:modify_surface_soil, off by default).
        BlockState currentGround = ground;
        if (modifySurfaceSoil) {
            if (moisture < RainErosionConfig.aridThreshold * 0.55f && isGrassLike(ground)) {
                currentGround = Blocks.SAND.defaultBlockState();
                safeSet(level, surfacePos, currentGround);
                changed = true;
            } else if (isGrassLike(ground)) {
                currentGround = Blocks.COARSE_DIRT.defaultBlockState();
                safeSet(level, surfacePos, currentGround);
                changed = true;
            }
        }

        BlockPos above = surfacePos.above();
        if (level.isEmptyBlock(above) && (isFertileSoil(currentGround) || isSandySoil(currentGround))) {
            // Keep arid flora sparse (~4% total) so rain shadows look dry rather than carpeted in dry grass.
            if (roll < 0.022f) {
                safeSet(level, above, Blocks.SHORT_DRY_GRASS.defaultBlockState());
                changed = true;
            } else if (roll < 0.028f) {
                safeSet(level, above, Blocks.TALL_DRY_GRASS.defaultBlockState());
                changed = true;
            } else if (roll < 0.040f) {
                safeSet(level, above, Blocks.DEAD_BUSH.defaultBlockState());
                changed = true;
            } else if (isSandySoil(currentGround) && temp >= 0.8f && roll2 < 0.010f && canPlaceCactus(level, above)) {
                int h = 1 + (roll > 0.5f ? 1 : 0) + (roll2 < 0.003f ? 1 : 0);
                for (int i = 0; i < h; i++) {
                    safeSet(level, above.above(i), Blocks.CACTUS.defaultBlockState());
                }
                changed = true;
            }
        }
        return changed;
    }

    private static boolean applySemiArid(
            final WorldGenLevel level,
            final long seed,
            final BlockPos surfacePos,
            final BlockState ground,
            final int topY,
            final int maxY,
            final float moisture,
            final float roll
    ) {
        double arid = RainErosionConfig.aridThreshold;
        double semi = RainErosionConfig.semiAridThreshold;
        float dryness = (float) Math.max(0.0, Math.min(1.0, (semi - moisture) / Math.max(0.01, semi - arid)));

        boolean changed = false;
        // Decide tree removal per 6x6 cell so an entire tree is either removed cleanly or kept fully intact (no bald trunks!).
        int cellX = Math.floorDiv(surfacePos.getX(), 6);
        int cellZ = Math.floorDiv(surfacePos.getZ(), 6);
        boolean clearTrees = columnHash(seed, cellX, cellZ, 0x3C6EF372L) < dryness * 0.72f;
        if (clearTrees || roll < dryness * 0.85f) {
            changed |= clearNaturalVegetationColumn(level, surfacePos.getX(), surfacePos.getZ(), topY + 1, Math.min(topY + 34, maxY - 1), clearTrees);
        }

        BlockPos above = surfacePos.above();
        if (level.isEmptyBlock(above) && (isFertileSoil(ground) || isSandySoil(ground))) {
            if (roll < dryness * 0.014f) {
                safeSet(level, above, Blocks.SHORT_DRY_GRASS.defaultBlockState());
                changed = true;
            } else if (roll < dryness * 0.018f) {
                safeSet(level, above, Blocks.DEAD_BUSH.defaultBlockState());
                changed = true;
            }
        }
        return changed;
    }

    private static boolean applyHumid(
            final WorldGenLevel level,
            final Holder<Biome> biomeHolder,
            final BlockPos surfacePos,
            final BlockState ground,
            final boolean snowy,
            final float temp,
            final float moisture,
            final boolean inInterior,
            final float roll,
            final float roll2,
            final RandomSource random
    ) {
        boolean changed = false;
        if (snowy || (!isFertileSoil(ground) && !(temp >= 0.9f && isSandySoil(ground) && moisture >= 0.72f))) {
            return false;
        }

        BlockPos above = surfacePos.above();
        if (isFertileSoil(ground) && level.isEmptyBlock(above)) {
            if (roll < 0.08f) {
                safeSet(level, above, Blocks.FERN.defaultBlockState());
                changed = true;
            } else if (roll < 0.16f) {
                safeSet(level, above, Blocks.SHORT_GRASS.defaultBlockState());
                changed = true;
            } else if (roll < 0.20f) {
                safeSet(level, above, Blocks.BUSH.defaultBlockState());
                changed = true;
            } else if (roll < 0.25f) {
                safeSet(level, above, Blocks.WILDFLOWERS.defaultBlockState());
                changed = true;
            } else if (roll < 0.29f) {
                safeSet(level, above, Blocks.LEAF_LITTER.defaultBlockState());
                changed = true;
            } else if (roll < 0.34f && level.isEmptyBlock(above.above())) {
                DoublePlantBlock.placeAt(level, (roll2 < 0.5f ? Blocks.TALL_GRASS : Blocks.LARGE_FERN).defaultBlockState(), above, 2);
                changed = true;
            }
        }

        // Occasional extra tree on humid windward slopes.
        if (inInterior && isFertileSoil(ground) && roll2 < 0.018f && canPlaceTree(level, above, 7)) {
            placeBiomeTree(level, biomeHolder, surfacePos, above, temp, false, random);
            changed = true;
        }
        return changed;
    }

    private static boolean applyOrographicJungle(
            final WorldGenLevel level,
            final Holder<Biome> biomeHolder,
            final BlockPos surfacePos,
            final BlockState ground,
            final boolean snowy,
            final float temp,
            final float moisture,
            final boolean modifySurfaceSoil,
            final boolean inInterior,
            final float roll,
            final float roll2,
            final RandomSource random
    ) {
        boolean changed = false;
        boolean warm = temp >= 0.45f;
        boolean hot = temp >= 0.85f;
        boolean oasisOnSand = hot && isSandySoil(ground) && moisture >= 0.82f;

        if (!isFertileSoil(ground) && !oasisOnSand) {
            return false;
        }

        // Optional soil lushing (controlled by gamerule rain_erosion:modify_surface_soil, off by default).
        if (modifySurfaceSoil && isGrassLike(ground) && roll < 0.26f) {
            safeSet(level, surfacePos, (roll2 < 0.65f ? Blocks.MOSS_BLOCK : Blocks.PODZOL).defaultBlockState());
            changed = true;
        }

        BlockPos above = surfacePos.above();

        // Cold windward mountain slopes get dense snowy spruce taiga instead of tropical jungle.
        if (snowy) {
            if (inInterior && isFertileSoil(ground) && roll2 < 0.038f && canPlaceTree(level, above, 9)) {
                placeSpruceTree(level, above, random);
                changed = true;
            }
            return changed;
        }

        // Dense windward jungle trees and shrubs.
        if (inInterior && roll2 < (warm ? 0.052f : 0.035f) && canPlaceTree(level, above, 10)) {
            if (oasisOnSand) {
                // Anchor oasis tree with a single rooted dirt block so it never floats on sand.
                safeSet(level, surfacePos, Blocks.ROOTED_DIRT.defaultBlockState());
            }
            placeBiomeTree(level, biomeHolder, surfacePos, above, temp, true, random);
            changed = true;
        } else if (inInterior && warm && roll2 >= 0.052f && roll2 < 0.095f && level.isEmptyBlock(above)) {
            placeJungleBush(level, above, random);
            changed = true;
        }

        // Lush ground layer vegetation.
        if (level.isEmptyBlock(above)) {
            if (isAdjacentToWater(level, surfacePos) && warm && roll < 0.28f) {
                int h = 2 + random.nextInt(2);
                for (int i = 0; i < h && level.isEmptyBlock(above.above(i)); i++) {
                    safeSet(level, above.above(i), Blocks.SUGAR_CANE.defaultBlockState());
                }
                changed = true;
            } else if (hot && roll < 0.035f && !oasisOnSand) {
                int h = 4 + random.nextInt(5);
                for (int i = 0; i < h && level.isEmptyBlock(above.above(i)); i++) {
                    safeSet(level, above.above(i), Blocks.BAMBOO.defaultBlockState());
                }
                changed = true;
            } else if (roll < 0.14f && level.isEmptyBlock(above.above())) {
                DoublePlantBlock.placeAt(level, (roll2 < 0.55f ? Blocks.LARGE_FERN : Blocks.TALL_GRASS).defaultBlockState(), above, 2);
                changed = true;
            } else if (roll < 0.28f) {
                safeSet(level, above, Blocks.FERN.defaultBlockState());
                changed = true;
            } else if (roll < 0.40f) {
                safeSet(level, above, Blocks.MOSS_CARPET.defaultBlockState());
                changed = true;
            } else if (roll < 0.50f) {
                safeSet(level, above, Blocks.BUSH.defaultBlockState());
                changed = true;
            } else if (roll < 0.58f) {
                safeSet(level, above, Blocks.SHORT_GRASS.defaultBlockState());
                changed = true;
            } else if (roll < 0.65f) {
                safeSet(level, above, Blocks.WILDFLOWERS.defaultBlockState());
                changed = true;
            } else if (roll < 0.72f) {
                safeSet(level, above, Blocks.LEAF_LITTER.defaultBlockState());
                changed = true;
            }
        }
        return changed;
    }

    private static boolean clearNaturalVegetationColumn(
            final WorldGenLevel level,
            final int x,
            final int z,
            final int minY,
            final int maxY,
            final boolean includeTrees
    ) {
        boolean changed = false;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, minY, z);

        // Determine whether this column or an immediate neighbor carries natural leaves so offset tree trunks are never left bare.
        boolean hasNaturalCanopyAbove = false;
        if (includeTrees) {
            outer:
            for (int y = minY; y <= maxY; y++) {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        pos.set(x + dx, y, z + dz);
                        if (level.getBlockState(pos).is(BlockTags.LEAVES)) {
                            hasNaturalCanopyAbove = true;
                            break outer;
                        }
                    }
                }
            }
            pos.set(x, minY, z);
        }

        for (int y = minY; y <= maxY; y++) {
            pos.setY(y);
            BlockState st = level.getBlockState(pos);
            if (st.isAir()) {
                continue;
            }
            if (isRemovablePlant(st)) {
                safeSet(level, pos, Blocks.AIR.defaultBlockState());
                changed = true;
            } else if (includeTrees && (st.is(BlockTags.LEAVES) || st.is(Blocks.COCOA))) {
                if (!hasNearbyManMadeBlock(level, pos, 2)) {
                    safeSet(level, pos, Blocks.AIR.defaultBlockState());
                    changed = true;
                }
            } else if (includeTrees && hasNaturalCanopyAbove && st.is(BlockTags.OVERWORLD_NATURAL_LOGS)) {
                if (!hasNearbyManMadeBlock(level, pos, 3)) {
                    safeSet(level, pos, Blocks.AIR.defaultBlockState());
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static boolean hasNearbyManMadeBlock(final WorldGenLevel level, final BlockPos center, final int radius) {
        BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) {
                        continue;
                    }
                    probe.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    BlockState st = level.getBlockState(probe);
                    if (isManMadeBlock(st)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isManMadeBlock(final BlockState st) {
        if (st.isAir() || st.is(BlockTags.LEAVES) || st.is(BlockTags.OVERWORLD_NATURAL_LOGS) || st.is(BlockTags.DIRT)) {
            return false;
        }
        return st.is(BlockTags.PLANKS)
                || st.is(BlockTags.STAIRS)
                || st.is(BlockTags.SLABS)
                || st.is(BlockTags.FENCES)
                || st.is(BlockTags.WALLS)
                || st.is(BlockTags.DOORS)
                || st.is(BlockTags.TRAPDOORS)
                || st.is(BlockTags.STONE_BRICKS)
                || st.is(BlockTags.WOOL)
                || st.is(BlockTags.WOOL_CARPETS)
                || st.is(BlockTags.BEDS)
                || st.is(BlockTags.CONCRETE)
                || st.is(Blocks.COBBLESTONE)
                || st.is(Blocks.BRICKS)
                || st.is(Blocks.GLASS)
                || st.is(Blocks.TORCH)
                || st.is(Blocks.WALL_TORCH)
                || st.is(Blocks.LANTERN)
                || st.is(Blocks.CHEST)
                || st.is(Blocks.CRAFTING_TABLE)
                || st.is(Blocks.FURNACE)
                || st.hasBlockEntity();
    }

    private static boolean isRemovablePlant(final BlockState st) {
        return st.is(Blocks.SHORT_GRASS)
                || st.is(Blocks.TALL_GRASS)
                || st.is(Blocks.FERN)
                || st.is(Blocks.LARGE_FERN)
                || st.is(Blocks.VINE)
                || st.is(Blocks.BAMBOO)
                || st.is(Blocks.SUGAR_CANE)
                || st.is(Blocks.BUSH)
                || st.is(Blocks.FIREFLY_BUSH)
                || st.is(Blocks.SWEET_BERRY_BUSH)
                || st.is(Blocks.LEAF_LITTER)
                || st.is(Blocks.WILDFLOWERS)
                || st.is(Blocks.PINK_PETALS)
                || st.is(Blocks.MOSS_CARPET)
                || st.is(Blocks.PALE_MOSS_CARPET)
                || st.is(BlockTags.FLOWERS)
                || st.is(BlockTags.SAPLINGS);
    }

    private static boolean canPlaceTree(final WorldGenLevel level, final BlockPos basePos, final int heightCheck) {
        for (int i = 0; i < heightCheck; i++) {
            BlockPos p = basePos.above(i);
            if (p.getY() >= level.getMaxY() - 2) {
                return false;
            }
            BlockState st = level.getBlockState(p);
            if (!st.isAir() && !st.is(BlockTags.REPLACEABLE_BY_TREES) && !isRemovablePlant(st)) {
                return false;
            }
        }
        // Keep a small spacing from adjacent trunks so canopies breathe naturally.
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockState adj = level.getBlockState(basePos.relative(d));
            if (adj.is(BlockTags.LOGS)) {
                return false;
            }
        }
        return true;
    }

    private static void placeBiomeTree(
            final WorldGenLevel level,
            final Holder<Biome> biomeHolder,
            final BlockPos groundPos,
            final BlockPos basePos,
            final float temp,
            final boolean lushJungleStyle,
            final RandomSource random
    ) {
        if (temp < 0.28f || biomeHolder.is(BiomeTags.IS_TAIGA)) {
            placeSpruceTree(level, basePos, random);
            return;
        }
        if (lushJungleStyle && temp >= 0.6f) {
            placeJungleTree(level, basePos, random);
            return;
        }
        if (biomeHolder.is(BiomeTags.IS_SAVANNA)) {
            placeJungleTree(level, basePos, random);
            return;
        }
        if (biomeHolder.is(BiomeTags.IS_FOREST) && random.nextInt(4) == 0) {
            placeSimpleTree(level, basePos, Blocks.BIRCH_LOG.defaultBlockState(), Blocks.BIRCH_LEAVES.defaultBlockState(), 5 + random.nextInt(3), false, random);
            return;
        }
        placeSimpleTree(level, basePos, Blocks.OAK_LOG.defaultBlockState(), Blocks.OAK_LEAVES.defaultBlockState(), 5 + random.nextInt(3), lushJungleStyle, random);
    }

    private static void placeJungleTree(final WorldGenLevel level, final BlockPos basePos, final RandomSource random) {
        int height = 6 + random.nextInt(5);
        placeSimpleTree(level, basePos, Blocks.JUNGLE_LOG.defaultBlockState(), Blocks.JUNGLE_LEAVES.defaultBlockState(), height, true, random);
    }

    private static void placeSimpleTree(
            final WorldGenLevel level,
            final BlockPos basePos,
            final BlockState logState,
            final BlockState leafState,
            final int height,
            final boolean withVines,
            final RandomSource random
    ) {
        for (int y = 0; y < height; y++) {
            safeSet(level, basePos.above(y), logState);
        }

        // Layered rounded canopy.
        for (int dy = -2; dy <= 1; dy++) {
            int radius = dy <= -1 ? 2 : 1;
            int y = basePos.getY() + height + dy;
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.abs(dx) == radius && Math.abs(dz) == radius && (dy == 1 || random.nextInt(3) == 0)) {
                        continue;
                    }
                    BlockPos lp = new BlockPos(basePos.getX() + dx, y, basePos.getZ() + dz);
                    if (level.isEmptyBlock(lp) || level.getBlockState(lp).is(BlockTags.REPLACEABLE)) {
                        safeSet(level, lp, leafState);
                        if (withVines && dy == -2 && Math.max(Math.abs(dx), Math.abs(dz)) == radius && random.nextInt(3) == 0) {
                            hangVine(level, lp.below(), random);
                        }
                    }
                }
            }
        }

        if (withVines) {
            for (Direction d : Direction.Plane.HORIZONTAL) {
                if (random.nextInt(3) == 0) {
                    BlockPos side = basePos.above(height - 3).relative(d);
                    if (level.isEmptyBlock(side)) {
                        BlockState vine = Blocks.VINE.defaultBlockState().setValue(VineBlock.getPropertyForFace(d.getOpposite()), true);
                        int len = 2 + random.nextInt(3);
                        for (int k = 0; k < len && level.isEmptyBlock(side.below(k)); k++) {
                            safeSet(level, side.below(k), vine);
                        }
                    }
                }
            }
        }
    }

    private static void placeSpruceTree(final WorldGenLevel level, final BlockPos basePos, final RandomSource random) {
        int height = 6 + random.nextInt(4);
        BlockState log = Blocks.SPRUCE_LOG.defaultBlockState();
        BlockState leaves = Blocks.SPRUCE_LEAVES.defaultBlockState();
        for (int y = 0; y < height; y++) {
            safeSet(level, basePos.above(y), log);
        }
        int radius = 0;
        for (int y = height; y >= 2; y--) {
            BlockPos center = basePos.above(y);
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx == 0 && dz == 0 && y < height) {
                        continue;
                    }
                    if (radius >= 2 && Math.abs(dx) == radius && Math.abs(dz) == radius) {
                        continue;
                    }
                    BlockPos lp = center.offset(dx, 0, dz);
                    if (level.isEmptyBlock(lp)) {
                        safeSet(level, lp, leaves);
                    }
                }
            }
            if (radius >= 2 || (y == height - 1)) {
                radius = (radius >= 2) ? 1 : 2;
            } else {
                radius++;
            }
        }
    }

    private static void placeJungleBush(final WorldGenLevel level, final BlockPos basePos, final RandomSource random) {
        safeSet(level, basePos, Blocks.JUNGLE_LOG.defaultBlockState());
        BlockState leaves = Blocks.JUNGLE_LEAVES.defaultBlockState();
        safeSetIfEmpty(level, basePos.above(), leaves);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                if (Math.abs(dx) + Math.abs(dz) <= 1 || random.nextInt(2) == 0) {
                    safeSetIfEmpty(level, basePos.offset(dx, 0, dz), leaves);
                }
            }
        }
    }

    private static void hangVine(final WorldGenLevel level, final BlockPos startPos, final RandomSource random) {
        int len = 1 + random.nextInt(4);
        // Pick horizontal faces touching a solid/leaf support at the top; vines without a horizontal face stay 1 block tall.
        BlockState baseVine = Blocks.VINE.defaultBlockState();
        boolean hasHorizontal = false;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockState adj = level.getBlockState(startPos.relative(d));
            if (adj.isSolidRender() || adj.is(BlockTags.LEAVES) || adj.is(BlockTags.LOGS)) {
                baseVine = baseVine.setValue(VineBlock.getPropertyForFace(d), true);
                hasHorizontal = true;
            }
        }
        int maxLen = hasHorizontal ? len : 1;
        for (int i = 0; i < maxLen; i++) {
            BlockPos p = startPos.below(i);
            if (!level.isEmptyBlock(p)) {
                break;
            }
            BlockState vine = baseVine;
            if (i == 0 && !hasHorizontal) {
                vine = vine.setValue(VineBlock.UP, true);
            }
            safeSet(level, p, vine);
        }
    }

    private static boolean canPlaceCactus(final WorldGenLevel level, final BlockPos pos) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (!level.isEmptyBlock(pos.relative(d))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAdjacentToWater(final WorldGenLevel level, final BlockPos surfacePos) {
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (level.getFluidState(surfacePos.relative(d)).is(FluidTags.WATER)) {
                return true;
            }
        }
        return false;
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

    private static void safeSet(final WorldGenLevel level, final BlockPos pos, final BlockState state) {
        if (level.ensureCanWrite(pos)) {
            level.setBlock(pos, state, 2);
        }
    }

    private static void safeSetIfEmpty(final WorldGenLevel level, final BlockPos pos, final BlockState state) {
        if (level.ensureCanWrite(pos) && level.isEmptyBlock(pos)) {
            level.setBlock(pos, state, 2);
        }
    }

    private static float columnHash(final long seed, final int x, final int z, final long salt) {
        long h = seed ^ (x * 0x9E3779B97F4A7C15L) ^ (z * 0xBF58476D1CE4E5B9L) ^ salt;
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        h ^= (h >>> 31);
        return ((h >>> 40) & 0xFFFFFF) / (float) 0x1000000;
    }
}
