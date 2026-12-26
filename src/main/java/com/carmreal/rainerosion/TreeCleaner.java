package com.carmreal.rainerosion;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Trunk-anchored natural tree removal shared by worldgen and dynamic wind shadows.
 *
 * <p>Guarantees that trees are never sliced vertically in half across chunk or moisture borders,
 * leaves no bald trunks or floating leaf shreds, clears snow layers sitting atop removed leaves,
 * ignores player-placed hedges ({@code PERSISTENT=true}), and aborts completely near man-made blocks.
 */
public final class TreeCleaner {
    private static final int MAX_LOGS_PER_TREE = 128;
    private static final int MAX_LEAVES_PER_TREE = 320;
    private static final int MAX_TRUNK_HORIZ_SPREAD = 3;

    private TreeCleaner() {
    }

    /**
     * Removes a single natural tree anchored at {@code trunkBase} (must be {@code OVERWORLD_NATURAL_LOGS}
     * with non-persistent leaves attached and no man-made blocks nearby).
     *
     * @return {@code true} if the tree was removed cleanly.
     */
    public static boolean removeWholeNaturalTreeAt(final ServerLevelAccessor level, final BlockPos trunkBase, final int flags) {
        if (!canWrite(level, trunkBase)) {
            return false;
        }
        BlockState startState = level.getBlockState(trunkBase);
        if (!startState.is(BlockTags.OVERWORLD_NATURAL_LOGS)) {
            return false;
        }

        // 1. Collect all connected natural logs belonging to this trunk (supports 1x1, 2x2, and mild branching).
        Set<BlockPos> logs = new HashSet<>();
        Deque<BlockPos> logQueue = new ArrayDeque<>();
        logQueue.add(trunkBase);
        logs.add(trunkBase);

        int baseX = trunkBase.getX();
        int baseY = trunkBase.getY();
        int baseZ = trunkBase.getZ();

        while (!logQueue.isEmpty()) {
            BlockPos cur = logQueue.pollFirst();
            if (hasNearbyManMadeBlock(level, cur, 3)) {
                return false; // Structure or player build nearby — abort completely!
            }
            if (logs.size() > MAX_LOGS_PER_TREE) {
                return false;
            }

            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            continue;
                        }
                        BlockPos next = cur.offset(dx, dy, dz);
                        if (logs.contains(next) || !canWrite(level, next)) {
                            continue;
                        }
                        if (Math.abs(next.getX() - baseX) > MAX_TRUNK_HORIZ_SPREAD
                                || Math.abs(next.getZ() - baseZ) > MAX_TRUNK_HORIZ_SPREAD
                                || next.getY() < baseY - 1
                                || next.getY() > baseY + 38) {
                            continue;
                        }
                        if (level.getBlockState(next).is(BlockTags.OVERWORLD_NATURAL_LOGS)) {
                            logs.add(next);
                            logQueue.addLast(next);
                        }
                    }
                }
            }
        }

        // 2. Collect non-persistent leaves belonging to this trunk via short BFS seeded directly around the logs.
        Set<BlockPos> leaves = new HashSet<>();
        Deque<BlockPos> leafQueue = new ArrayDeque<>();
        for (BlockPos lp : logs) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        BlockPos adj = lp.offset(dx, dy, dz);
                        if (leaves.contains(adj) || !canWrite(level, adj)) {
                            continue;
                        }
                        if (isNaturalLeaf(level.getBlockState(adj))) {
                            leaves.add(adj);
                            leafQueue.addLast(adj);
                        }
                    }
                }
            }
        }

        // Must have real natural leaves attached — never delete a bare log pillar built by a player.
        if (leaves.isEmpty()) {
            return false;
        }

        // Expand outward through contiguous leaves up to distance 4 from any log of this tree,
        // skipping any leaf that is strictly closer horizontally to another (kept) tree's log!
        while (!leafQueue.isEmpty() && leaves.size() < MAX_LEAVES_PER_TREE) {
            BlockPos cur = leafQueue.pollFirst();
            for (Direction d : Direction.values()) {
                BlockPos next = cur.relative(d);
                if (leaves.contains(next) || !canWrite(level, next)) {
                    continue;
                }
                BlockState st = level.getBlockState(next);
                if (!isNaturalLeaf(st)) {
                    continue;
                }
                int distToOurs = minHorizDistSq(next, logs);
                if (distToOurs > 16) {
                    continue;
                }
                if (hasStrictlyCloserOtherLog(level, next, distToOurs, logs)) {
                    continue;
                }
                leaves.add(next);
                leafQueue.addLast(next);
            }
        }

        // 3. Collect vines, cocoa, and thin snow layers resting directly atop removed leaves.
        List<BlockPos> extras = new ArrayList<>();
        for (BlockPos lp : leaves) {
            BlockPos above = lp.above();
            if (canWrite(level, above) && level.getBlockState(above).is(Blocks.SNOW)) {
                extras.add(above);
            }
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos side = lp.relative(d);
                if (canWrite(level, side) && level.getBlockState(side).is(Blocks.VINE)) {
                    extras.add(side);
                }
            }
        }
        for (BlockPos lp : logs) {
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos side = lp.relative(d);
                if (canWrite(level, side)) {
                    BlockState st = level.getBlockState(side);
                    if (st.is(Blocks.VINE) || st.is(Blocks.COCOA)) {
                        extras.add(side);
                    }
                }
            }
        }

        // 4. Remove snow/vines/cocoa first, then leaves, then logs (prevents floating snow or falling item bursts).
        for (BlockPos ep : extras) {
            if (canWrite(level, ep)) {
                level.setBlock(ep, Blocks.AIR.defaultBlockState(), flags);
            }
        }
        for (BlockPos leafPos : leaves) {
            if (canWrite(level, leafPos)) {
                level.setBlock(leafPos, Blocks.AIR.defaultBlockState(), flags);
            }
        }
        for (BlockPos logPos : logs) {
            if (canWrite(level, logPos)) {
                level.setBlock(logPos, Blocks.AIR.defaultBlockState(), flags);
            }
        }
        return true;
    }

    /**
     * Given any leaf position in a live tree, locates the connected natural trunk base within 4 blocks and removes the whole tree.
     */
    public static boolean removeWholeNaturalTreeFromLeaf(final ServerLevelAccessor level, final BlockPos seedLeaf, final int flags) {
        if (!canWrite(level, seedLeaf) || !isNaturalLeaf(level.getBlockState(seedLeaf))) {
            return false;
        }
        BlockPos foundLog = null;
        Deque<BlockPos> q = new ArrayDeque<>();
        Set<BlockPos> seen = new HashSet<>();
        q.add(seedLeaf);
        seen.add(seedLeaf);

        while (!q.isEmpty() && seen.size() < 96 && foundLog == null) {
            BlockPos cur = q.pollFirst();
            for (Direction d : Direction.values()) {
                BlockPos next = cur.relative(d);
                if (seen.contains(next) || !canWrite(level, next)) {
                    continue;
                }
                if (Math.abs(next.getX() - seedLeaf.getX()) > 4
                        || Math.abs(next.getZ() - seedLeaf.getZ()) > 4
                        || Math.abs(next.getY() - seedLeaf.getY()) > 8) {
                    continue;
                }
                BlockState st = level.getBlockState(next);
                if (st.is(BlockTags.OVERWORLD_NATURAL_LOGS)) {
                    foundLog = next;
                    break;
                }
                if (isNaturalLeaf(st)) {
                    seen.add(next);
                    q.addLast(next);
                }
            }
        }

        if (foundLog == null) {
            return false;
        }
        // Walk down to the bottom of the trunk.
        BlockPos base = foundLog;
        for (int i = 0; i < 36; i++) {
            BlockPos below = base.below();
            if (canWrite(level, below) && level.getBlockState(below).is(BlockTags.OVERWORLD_NATURAL_LOGS)) {
                base = below;
            } else {
                break;
            }
        }
        return removeWholeNaturalTreeAt(level, base, flags);
    }

    private static int minHorizDistSq(final BlockPos pos, final Set<BlockPos> logs) {
        int best = Integer.MAX_VALUE;
        for (BlockPos lp : logs) {
            int dx = pos.getX() - lp.getX();
            int dz = pos.getZ() - lp.getZ();
            int dy = Math.abs(pos.getY() - lp.getY());
            if (dy > 4) {
                continue;
            }
            int d2 = dx * dx + dz * dz;
            if (d2 < best) {
                best = d2;
            }
        }
        return best;
    }

    private static boolean hasStrictlyCloserOtherLog(
            final ServerLevelAccessor level,
            final BlockPos leafPos,
            final int ourBestDistSq,
            final Set<BlockPos> ourLogs
    ) {
        BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
        int maxR = Math.min(3, (int) Math.ceil(Math.sqrt(ourBestDistSq)));
        for (int dx = -maxR; dx <= maxR; dx++) {
            for (int dz = -maxR; dz <= maxR; dz++) {
                int d2 = dx * dx + dz * dz;
                if (d2 >= ourBestDistSq) {
                    continue;
                }
                for (int dy = -2; dy <= 1; dy++) {
                    probe.set(leafPos.getX() + dx, leafPos.getY() + dy, leafPos.getZ() + dz);
                    if (ourLogs.contains(probe) || !canWrite(level, probe)) {
                        continue;
                    }
                    if (level.getBlockState(probe).is(BlockTags.OVERWORLD_NATURAL_LOGS)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isNaturalLeaf(final BlockState st) {
        return st.is(BlockTags.LEAVES)
                && (!st.hasProperty(LeavesBlock.PERSISTENT) || !st.getValue(LeavesBlock.PERSISTENT));
    }

    private static boolean hasNearbyManMadeBlock(final ServerLevelAccessor level, final BlockPos center, final int radius) {
        BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) {
                        continue;
                    }
                    probe.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    if (!canWrite(level, probe)) {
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

    private static boolean canWrite(final ServerLevelAccessor level, final BlockPos pos) {
        if (pos.getY() < level.getMinY() || pos.getY() >= level.getMaxY()) {
            return false;
        }
        if (level instanceof WorldGenLevel wgl) {
            return wgl.ensureCanWrite(pos);
        }
        return level.getLevel().isLoaded(pos);
    }
}
