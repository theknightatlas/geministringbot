package com.geministringbot;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * Lightweight 2D hallway BFS pathfinder.
 * Stays strictly on solid full-top walkway blocks (never steps onto floor chests, barrels,
 * trapdoors, or water) and routes cleanly around obstacles like a crafting table.
 */
public final class HallwayPathfinder {

    private static final Direction[] CARDINALS = {
        Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST
    };

    private HallwayPathfinder() {}

    public static boolean isWalkable(ClientWorld world, BlockPos pos) {
        BlockPos floorPos = pos.down();
        BlockState floor = world.getBlockState(floorPos);

        // Require a solid full top surface and never walk onto chests, barrels, or fluid
        if (!floor.isSideSolidFullSquare(world, floorPos, Direction.UP)) return false;
        if (floor.isOf(Blocks.CHEST) || floor.isOf(Blocks.TRAPPED_CHEST) || floor.isOf(Blocks.BARREL)) return false;
        if (!world.getFluidState(floorPos).isEmpty()) return false;

        // Feet and head spaces must be collision-free (allows torches/air) and fluid-free
        BlockState feet = world.getBlockState(pos);
        BlockState head = world.getBlockState(pos.up());
        if (!feet.getCollisionShape(world, pos).isEmpty()) return false;
        if (!head.getCollisionShape(world, pos.up()).isEmpty()) return false;
        if (!world.getFluidState(pos).isEmpty()) return false;
        if (!world.getFluidState(pos.up()).isEmpty()) return false;

        return true;
    }

    /**
     * Finds a cardinal-step path from start to the closest walkable tile within maxHorizDist
     * of targetCenter. Returns an empty list if already within reach, or null if unreachable.
     */
    public static List<BlockPos> findPathNear(
        ClientWorld world,
        BlockPos start,
        Vec3d targetCenter,
        double maxHorizDist,
        int maxSearchRadius
    ) {
        BlockPos origin = start.toImmutable();
        double maxDistSq = maxHorizDist * maxHorizDist;

        if (isWalkable(world, origin) && horizDistSq(origin, targetCenter) <= maxDistSq) {
            return Collections.emptyList();
        }

        Queue<BlockPos> queue = new ArrayDeque<>();
        Map<BlockPos, BlockPos> parent = new HashMap<>();
        Set<BlockPos> visited = new HashSet<>();

        queue.add(origin);
        visited.add(origin);

        BlockPos bestGoal = null;
        double bestGoalDistSq = Double.MAX_VALUE;
        int maxRadiusSq = maxSearchRadius * maxSearchRadius;

        while (!queue.isEmpty()) {
            BlockPos current = queue.poll();

            if (!current.equals(origin) && horizDistSq(current, targetCenter) <= maxDistSq) {
                double dSq = horizDistSq(current, targetCenter);
                if (bestGoal == null || dSq < bestGoalDistSq) {
                    bestGoal = current;
                    bestGoalDistSq = dSq;
                    // Good enough as soon as we find an adjacent standing spot
                    if (dSq <= 2.25) {
                        break;
                    }
                }
            }

            for (Direction dir : CARDINALS) {
                BlockPos next = current.offset(dir);
                if (visited.contains(next)) continue;

                int dx = next.getX() - origin.getX();
                int dz = next.getZ() - origin.getZ();
                if (dx * dx + dz * dz > maxRadiusSq) continue;

                if (isWalkable(world, next)) {
                    visited.add(next);
                    parent.put(next, current);
                    queue.add(next);
                }
            }
        }

        if (bestGoal == null) {
            return null;
        }

        List<BlockPos> path = new ArrayList<>();
        BlockPos step = bestGoal;
        while (step != null && !step.equals(origin)) {
            path.add(step);
            step = parent.get(step);
        }
        Collections.reverse(path);
        return path;
    }

    public static boolean isReachable(
        ClientWorld world,
        BlockPos start,
        Vec3d targetCenter,
        double maxHorizDist,
        int maxSearchRadius
    ) {
        return findPathNear(world, start, targetCenter, maxHorizDist, maxSearchRadius) != null;
    }

    public static double horizDistSq(BlockPos pos, Vec3d target) {
        double dx = (pos.getX() + 0.5) - target.x;
        double dz = (pos.getZ() + 0.5) - target.z;
        return dx * dx + dz * dz;
    }
}
