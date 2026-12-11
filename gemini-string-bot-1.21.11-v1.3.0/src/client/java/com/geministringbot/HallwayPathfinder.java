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
 * 2D hallway BFS pathfinder with line-of-sight path smoothing (string pulling),
 * strict booth-front alignment, and block raycast checks.
 */
public final class HallwayPathfinder {

    private static final Direction[] CARDINALS = {
        Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST
    };

    private static final double PLAYER_EYE_HEIGHT = 1.62;
    private static final double STRICT_VILLAGER_REACH = 2.75;
    private static final double SMOOTH_HALF_WIDTH = 0.36;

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
     * Checks whether a ray from eyePos to targetPoint hits zero blocks under both
     * OUTLINE and COLLIDER raycasts.
     */
    public static boolean isUnobstructed(ClientWorld world, ClientPlayerEntity player, Vec3d eyePos, Vec3d targetPoint) {
        BlockHitResult outlineHit = world.raycast(new RaycastContext(
            eyePos,
            targetPoint,
            RaycastContext.ShapeType.OUTLINE,
            RaycastContext.FluidHandling.NONE,
            player
        ));
        if (outlineHit.getType() != HitResult.Type.MISS) {
            return false;
        }

        BlockHitResult colliderHit = world.raycast(new RaycastContext(
            eyePos,
            targetPoint,
            RaycastContext.ShapeType.COLLIDER,
            RaycastContext.FluidHandling.NONE,
            player
        ));
        return colliderHit.getType() == HitResult.Type.MISS;
    }

    /**
     * Returns an unobstructed aim point on the villager's head/upper chest within strict reach,
     * or null if blocked by any block or outside reach.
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
            new Vec3d(center.x, box.maxY - 0.18, center.z),
            new Vec3d(center.x, box.maxY - 0.35, center.z),
            new Vec3d(center.x, center.y + 0.25, center.z)
        };

        for (Vec3d pt : candidates) {
            if (eyePos.distanceTo(pt) > STRICT_VILLAGER_REACH) continue;
            if (isUnobstructed(world, player, eyePos, pt)) {
                return pt;
            }
        }
        return null;
    }

    /**
     * Finds the exact walkable hallway tile directly in front of a villager's booth.
     */
    public static BlockPos findFrontStandingTile(
        ClientWorld world,
        ClientPlayerEntity player,
        VillagerEntity villager,
        int floorY
    ) {
        BlockPos vBlock = new BlockPos(
            (int) Math.floor(villager.getX()),
            floorY,
            (int) Math.floor(villager.getZ())
        );

        BlockPos bestTile = null;
        double bestScore = Double.MAX_VALUE;

        for (Direction dir : CARDINALS) {
            BlockPos windowPos = vBlock.offset(dir);
            if (!world.getBlockState(windowPos.up()).getCollisionShape(world, windowPos.up()).isEmpty()) {
                continue;
            }

            for (int dist = 1; dist <= 2; dist++) {
                BlockPos candidate = vBlock.offset(dir, dist);
                if (!isWalkable(world, candidate)) continue;

                Vec3d tileEye = new Vec3d(
                    candidate.getX() + 0.5,
                    candidate.getY() + PLAYER_EYE_HEIGHT,
                    candidate.getZ() + 0.5
                );
                Vec3d visible = findVisibleVillagerPoint(world, player, tileEye, villager);
                if (visible == null) continue;

                double d = tileEye.distanceTo(visible);
                if (d < bestScore) {
                    bestScore = d;
                    bestTile = candidate.toImmutable();
                }
            }
        }
        return bestTile;
    }

    /**
     * Finds a smoothed walkable path directly to the villager's front-center booth standing tile.
     */
    public static List<BlockPos> findPathToVillager(
        ClientWorld world,
        ClientPlayerEntity player,
        BlockPos start,
        VillagerEntity villager,
        int maxSearchRadius
    ) {
        BlockPos origin = start.toImmutable();
        BlockPos frontTile = findFrontStandingTile(world, player, villager, origin.getY());
        if (frontTile == null) {
            return null;
        }

        if (origin.equals(frontTile)
            && player.getEntityPos().squaredDistanceTo(frontTile.getX() + 0.5, player.getY(), frontTile.getZ() + 0.5) <= 0.16
            && findVisibleVillagerPoint(world, player, player.getEyePos(), villager) != null) {
            return Collections.emptyList();
        }

        if (origin.equals(frontTile)) {
            return Collections.singletonList(frontTile);
        }

        return findPathToExactTile(world, origin, frontTile, maxSearchRadius);
    }

    /**
     * 2D BFS from origin to exactGoal on walkable floor tiles, followed by string-pull smoothing.
     */
    public static List<BlockPos> findPathToExactTile(
        ClientWorld world,
        BlockPos origin,
        BlockPos exactGoal,
        int maxSearchRadius
    ) {
        if (origin.equals(exactGoal)) {
            return Collections.emptyList();
        }
        if (!isWalkable(world, exactGoal)) {
            return null;
        }

        Queue<BlockPos> queue = new ArrayDeque<>();
        Map<BlockPos, BlockPos> parent = new HashMap<>();
        Set<BlockPos> visited = new HashSet<>();

        queue.add(origin);
        visited.add(origin);
        int maxRadiusSq = maxSearchRadius * maxSearchRadius;

        while (!queue.isEmpty()) {
            BlockPos current = queue.poll();
            if (current.equals(exactGoal)) {
                return smoothPath(world, origin, reconstructPath(origin, exactGoal, parent));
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
     * Finds a smoothed walkable path to the closest standing tile with clear line of sight to targetBlock.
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

        return smoothPath(world, origin, reconstructPath(origin, bestGoal, parent));
    }

    /**
     * Collapses straight hallway stretches and safe open diagonals into minimal smooth
     * waypoints while maintaining full player-hitbox clearance around obstacles and chests.
     */
    private static List<BlockPos> smoothPath(ClientWorld world, BlockPos origin, List<BlockPos> rawPath) {
        if (rawPath.size() <= 1) {
            return rawPath;
        }

        List<BlockPos> full = new ArrayList<>(rawPath.size() + 1);
        full.add(origin);
        full.addAll(rawPath);

        List<BlockPos> smoothed = new ArrayList<>();
        int idx = 0;
        while (idx < full.size() - 1) {
            int furthest = idx + 1;
            for (int j = full.size() - 1; j > idx + 1; j--) {
                if (isSegmentWalkable(world, full.get(idx), full.get(j))) {
                    furthest = j;
                    break;
                }
            }
            smoothed.add(full.get(furthest));
            idx = furthest;
        }
        return smoothed;
    }

    private static boolean isSegmentWalkable(ClientWorld world, BlockPos a, BlockPos b) {
        if (a.getY() != b.getY()) return false;
        int y = a.getY();
        double ax = a.getX() + 0.5;
        double az = a.getZ() + 0.5;
        double bx = b.getX() + 0.5;
        double bz = b.getZ() + 0.5;

        double dist = Math.hypot(bx - ax, bz - az);
        int steps = Math.max(1, (int) Math.ceil(dist / 0.2));

        for (int s = 0; s <= steps; s++) {
            double t = (double) s / steps;
            double x = ax + (bx - ax) * t;
            double z = az + (bz - az) * t;

            // Check all 4 corners of the player's footprint to prevent clipping crafting tables or floor chests
            if (!isWalkable(world, new BlockPos((int) Math.floor(x - SMOOTH_HALF_WIDTH), y, (int) Math.floor(z - SMOOTH_HALF_WIDTH)))) return false;
            if (!isWalkable(world, new BlockPos((int) Math.floor(x + SMOOTH_HALF_WIDTH), y, (int) Math.floor(z - SMOOTH_HALF_WIDTH)))) return false;
            if (!isWalkable(world, new BlockPos((int) Math.floor(x - SMOOTH_HALF_WIDTH), y, (int) Math.floor(z + SMOOTH_HALF_WIDTH)))) return false;
            if (!isWalkable(world, new BlockPos((int) Math.floor(x + SMOOTH_HALF_WIDTH), y, (int) Math.floor(z + SMOOTH_HALF_WIDTH)))) return false;
        }
        return true;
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
