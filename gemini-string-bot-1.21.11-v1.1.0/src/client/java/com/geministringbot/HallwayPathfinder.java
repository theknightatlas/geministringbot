package com.geministringbot;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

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
 * 2D hallway BFS pathfinder with strict block raycast line-of-sight checks.
 * Ensures the bot stays on solid walkway blocks and NEVER tries to trade with
 * villagers or open blocks through walls or dividers.
 */
public final class HallwayPathfinder {

    private static final Direction[] CARDINALS = {
        Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST
    };

    private static final double PLAYER_EYE_HEIGHT = 1.62;
    private static final double VILLAGER_MAX_REACH = 3.2;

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
     * Raycasts from eyePos to multiple points on the villager's head and upper body.
     * Returns the first unobstructed point within reach, or null if blocked by any block.
     */
    public static Vec3d findVisibleVillagerPoint(
        ClientWorld world,
        ClientPlayerEntity player,
        Vec3d eyePos,
        VillagerEntity villager
    ) {
        Box box = villager.getBoundingBox();
        Vec3d center = box.getCenter();
        Vec3d[] candidates = {
            villager.getEyePos(),
            new Vec3d(center.x, box.maxY - 0.12, center.z),
            new Vec3d(center.x, box.maxY - 0.35, center.z),
            new Vec3d(center.x, center.y + 0.25, center.z),
            center
        };

        for (Vec3d pt : candidates) {
            if (eyePos.distanceTo(pt) > VILLAGER_MAX_REACH) continue;

            BlockHitResult hit = world.raycast(new RaycastContext(
                eyePos,
                pt,
                RaycastContext.ShapeType.OUTLINE,
                RaycastContext.FluidHandling.NONE,
                player
            ));

            if (hit.getType() == HitResult.Type.MISS) {
                return pt;
            }
        }
        return null;
    }

    /**
     * Checks whether eyePos has an unobstructed line of sight to targetBlock.
     */
    public static boolean hasBlockLineOfSight(
        ClientWorld world,
        ClientPlayerEntity player,
        Vec3d eyePos,
        BlockPos targetBlock,
        double maxReach
    ) {
        Vec3d[] candidates = {
            Vec3d.ofCenter(targetBlock).add(0.0, 0.4375, 0.0),
            Vec3d.ofCenter(targetBlock)
        };

        for (Vec3d pt : candidates) {
            if (eyePos.distanceTo(pt) > maxReach) continue;

            BlockHitResult hit = world.raycast(new RaycastContext(
                eyePos,
                pt,
                RaycastContext.ShapeType.OUTLINE,
                RaycastContext.FluidHandling.NONE,
                player
            ));

            if (hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(targetBlock)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds a walkable path to the best standing tile that has direct, unobstructed
     * line of sight to the villager (prefers standing right in front of the booth).
     * Returns an empty list if already in a good LOS position, or null if unreachable/blocked.
     */
    public static List<BlockPos> findPathToVillager(
        ClientWorld world,
        ClientPlayerEntity player,
        BlockPos start,
        VillagerEntity villager,
        int maxSearchRadius
    ) {
        BlockPos origin = start.toImmutable();
        Vec3d villagerPos = villager.getEntityPos();

        // Already standing in a walkable spot with direct LOS and close reach
        if (isWalkable(world, origin)
            && horizDistSq(origin, villagerPos) <= 5.5
            && findVisibleVillagerPoint(world, player, player.getEyePos(), villager) != null) {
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

            double dSq = horizDistSq(current, villagerPos);
            if (dSq <= VILLAGER_MAX_REACH * VILLAGER_MAX_REACH && isWalkable(world, current)) {
                Vec3d tileEye = new Vec3d(current.getX() + 0.5, current.getY() + PLAYER_EYE_HEIGHT, current.getZ() + 0.5);
                if (findVisibleVillagerPoint(world, player, tileEye, villager) != null) {
                    if (bestGoal == null || dSq < bestGoalDistSq) {
                        bestGoal = current;
                        bestGoalDistSq = dSq;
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
        if (bestGoal.equals(origin)) {
            return Collections.emptyList();
        }

        return reconstructPath(origin, bestGoal, parent);
    }

    /**
     * Finds a walkable path to the best standing tile with clear line of sight to targetBlock.
     */
    public static List<BlockPos> findPathToBlock(
        ClientWorld world,
        ClientPlayerEntity player,
        BlockPos start,
        BlockPos targetBlock,
        double maxReach,
        int maxSearchRadius
    ) {
        BlockPos origin = start.toImmutable();
        Vec3d targetCenter = Vec3d.ofCenter(targetBlock);

        if (isWalkable(world, origin)
            && horizDistSq(origin, targetCenter) <= maxReach * maxReach
            && hasBlockLineOfSight(world, player, player.getEyePos(), targetBlock, maxReach + 0.6)) {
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

            double dSq = horizDistSq(current, targetCenter);
            if (dSq <= maxReach * maxReach && isWalkable(world, current)) {
                Vec3d tileEye = new Vec3d(current.getX() + 0.5, current.getY() + PLAYER_EYE_HEIGHT, current.getZ() + 0.5);
                if (hasBlockLineOfSight(world, player, tileEye, targetBlock, maxReach + 0.6)) {
                    if (bestGoal == null || dSq < bestGoalDistSq) {
                        bestGoal = current;
                        bestGoalDistSq = dSq;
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
        if (bestGoal.equals(origin)) {
            return Collections.emptyList();
        }

        return reconstructPath(origin, bestGoal, parent);
    }

    private static List<BlockPos> reconstructPath(BlockPos origin, BlockPos goal, Map<BlockPos, BlockPos> parent) {
        List<BlockPos> path = new ArrayList<>();
        BlockPos step = goal;
        while (step != null && !step.equals(origin)) {
            path.add(step);
            step = parent.get(step);
        }
        Collections.reverse(path);
        return path;
    }

    public static double horizDistSq(BlockPos pos, Vec3d target) {
        double dx = (pos.getX() + 0.5) - target.x;
        double dz = (pos.getZ() + 0.5) - target.z;
        return dx * dx + dz * dz;
    }
}
