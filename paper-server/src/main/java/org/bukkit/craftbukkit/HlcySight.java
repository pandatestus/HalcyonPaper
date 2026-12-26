package org.bukkit.craftbukkit;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.HlcyRegion;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

// Halcyon - what somebody outside of a region sees of it, from the sides and from above. Reads every block at most once, so use a new one after changes.
final class HlcySight {

    // the first rays run straight along the axes, the others in all directions
    private static final int STRAIGHT = 20, ALL = 1024, STARTS = 4;

    private static final double[] RAYS = new double[ALL * 6]; // start inside of the block, direction
    private static final double[] OPEN = {}, FULL = {}; // a block with another shape has min and max of its boxes
    private static final double EPSILON = 1.0E-4; // no gap between two boxes

    static {
        int i = 0;
        int[][] straight = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}};
        for (int[] direction : straight)
            for (int corner = 0; corner < 4; corner++) { // not in the middle, there is the edge of a slab
                double a = (corner & 1) == 0 ? 0.3 : 0.7, b = corner < 2 ? 0.3 : 0.7;
                for (double value : new double[]{a, direction[1] == 0 ? b : 0.5, direction[2] == 0 && direction[1] == 0 ? a : b, direction[0], direction[1], direction[2]}) RAYS[i++] = value;
            }
        Random random = new Random(1); // always the same rays, so the same wargear always looks the same
        while (i < RAYS.length) {
            for (int axis = 0; axis < 3; axis++) RAYS[i++] = random.nextDouble();
            for (int axis = 0; axis < 3; axis++) RAYS[i++] = random.nextGaussian();
        }
    }

    private final BlockGetter level;
    private final Function<BlockState, VoxelShape> shape;
    private final int minX, minY, minZ, sizeX, sizeY, sizeZ;
    private final double[][] blocks; // null: not read yet
    private final Map<BlockState, double[]> boxes = new HashMap<>();

    /** shape: what of a block nobody can look through */
    HlcySight(BlockGetter level, HlcyRegion region, Function<BlockState, VoxelShape> shape) {
        this.level = level;
        this.shape = shape;
        this.minX = region.minX();
        this.minY = region.minY();
        this.minZ = region.minZ();
        this.sizeX = Math.max(0, region.maxX() - this.minX + 1);
        this.sizeY = Math.max(0, region.maxY() - this.minY + 1);
        this.sizeZ = Math.max(0, region.maxZ() - this.minZ + 1);
        this.blocks = new double[this.sizeX * this.sizeY * this.sizeZ][];
    }

    /** Every visible block; straight: only what is visible straight along the axes. What is visible is always next to something visible that one can look
     *  through, so only those are checked: with rays in all directions and with rays to the places through which the block next to it was visible. */
    void visible(boolean straight, Consumer<BlockPos> found) {
        double[][] sights = new double[this.blocks.length][]; // the ray that got out: place and direction
        boolean[] checked = new boolean[this.blocks.length];
        int[] edge = new int[this.blocks.length]; // the visible blocks found last
        int count = 0;
        for (int x = 0; x < this.sizeX; x++)
            for (int y = 0; y < this.sizeY; y++)
                for (int z = 0; z < this.sizeZ; z++) {
                    this.block(x, y, z); // the other threads must not read the world
                    if (x > 0 && z > 0 && x < this.sizeX - 1 && y < this.sizeY - 1 && z < this.sizeZ - 1) continue;
                    int index = edge[count++] = this.index(x, y, z);
                    sights[index] = new double[]{x + 0.5, y + 0.5, z + 0.5, x == 0 ? -1 : x == this.sizeX - 1 ? 1 : 0, y == this.sizeY - 1 ? 1 : 0, z == 0 ? -1 : z == this.sizeZ - 1 ? 1 : 0};
                }

        while (count > 0) {
            List<Check> checks = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int from = edge[i];
                found.accept(this.pos(this.x(from), this.y(from), this.z(from)));
                if (this.blocks[from] == FULL) continue;
                this.neighbours(from, index -> {
                    if (sights[index] != null || straight && checked[index]) return;
                    checks.add(new Check(index, straight ? STRAIGHT : checked[index] ? 0 : ALL, straight ? null : sights[from]));
                    checked[index] = true;
                });
            }
            double[][] results = checks.parallelStream().map(this::check).toArray(double[][]::new);
            count = 0;
            for (int i = 0; i < results.length; i++) {
                int index = checks.get(i).index;
                if (results[i] == null || sights[index] != null) continue;
                sights[index] = results[i];
                edge[count++] = index;
            }
        }
    }

    /** What is visible through this open block of the region; hidden: which of it matters. */
    void visibleThrough(BlockPos hole, Predicate<BlockPos> hidden, Consumer<BlockPos> found) {
        int x = hole.getX() - this.minX, y = hole.getY() - this.minY, z = hole.getZ() - this.minZ;
        boolean[] checked = new boolean[this.blocks.length];
        IntArrayList queue = new IntArrayList();
        Consumer<BlockPos> add = pos -> {
            int index = this.index(pos.getX() - this.minX, pos.getY() - this.minY, pos.getZ() - this.minZ);
            if (checked[index] || !hidden.test(pos)) return;
            checked[index] = true;
            queue.add(index);
        };
        for (int i = 0; i < ALL * 6; i += 6) {
            if (!this.trace(x, y, z, RAYS[i], RAYS[i + 1], RAYS[i + 2], RAYS[i + 3], RAYS[i + 4], RAYS[i + 5], null)) continue;
            add.accept(hole.immutable());
            this.trace(x, y, z, RAYS[i], RAYS[i + 1], RAYS[i + 2], -RAYS[i + 3], -RAYS[i + 4], -RAYS[i + 5], add);
        }
        // the rays miss some blocks that are far away, so check what is next to the ones they hit
        for (int i = 0; i < queue.size(); i++) {
            int from = queue.getInt(i);
            found.accept(this.pos(this.x(from), this.y(from), this.z(from)));
            if (this.block(this.x(from), this.y(from), this.z(from)) == FULL) continue;
            this.neighbours(from, index -> {
                if (checked[index] || !hidden.test(this.pos(this.x(index), this.y(index), this.z(index)))) return;
                checked[index] = true;
                for (int ray = STRAIGHT; ray < STRAIGHT + 64; ray++) {
                    int to = (ray + 64) * 6;
                    if (this.aim(index, ray, x + RAYS[to], y + RAYS[to + 1], z + RAYS[to + 2]) == null) continue;
                    queue.add(index);
                    break;
                }
            });
        }
    }

    // sight: a ray that got out of a block next to it, or null
    private record Check(int index, int rays, double[] sight) {}

    private double[] check(Check check) {
        int index = check.index, x = this.x(index), y = this.y(index), z = this.z(index);
        double[] sight = check.sight;
        if (sight != null) {
            double length = Math.sqrt(sight[3] * sight[3] + sight[4] * sight[4] + sight[5] * sight[5]);
            int ray = STRAIGHT;
            for (int step = 0; ; step++) {
                double toX = sight[0] + sight[3] / length * step, toY = sight[1] + sight[4] / length * step, toZ = sight[2] + sight[5] / length * step;
                if (toX < 0 || toY < 0 || toZ < 0 || toX > this.sizeX || toY > this.sizeY || toZ > this.sizeZ) break;
                for (int i = 0; i < STARTS; i++) {
                    double[] found = this.aim(index, ray++ % ALL, toX, toY, toZ);
                    if (found != null) return found;
                }
            }
        }
        for (int i = 0; i < check.rays * 6; i += 6)
            if (this.trace(x, y, z, RAYS[i], RAYS[i + 1], RAYS[i + 2], RAYS[i + 3], RAYS[i + 4], RAYS[i + 5], null))
                return new double[]{x + RAYS[i], y + RAYS[i + 1], z + RAYS[i + 2], RAYS[i + 3], RAYS[i + 4], RAYS[i + 5]};
        return null;
    }

    // a ray from this block, starting where the given ray does, through the place; null if it does not get out
    private double[] aim(int index, int ray, double toX, double toY, double toZ) {
        int x = this.x(index), y = this.y(index), z = this.z(index);
        double startX = RAYS[ray * 6], startY = RAYS[ray * 6 + 1], startZ = RAYS[ray * 6 + 2];
        double dirX = toX - x - startX, dirY = toY - y - startY, dirZ = toZ - z - startZ;
        return this.trace(x, y, z, startX, startY, startZ, dirX, dirY, dirZ, null) ? new double[]{x + startX, y + startY, z + startZ, dirX, dirY, dirZ} : null;
    }

    private void neighbours(int index, IntConsumer found) {
        int x = this.x(index), y = this.y(index), z = this.z(index);
        if (x > 0) found.accept(this.index(x - 1, y, z));
        if (y > 0) found.accept(this.index(x, y - 1, z));
        if (z > 0) found.accept(this.index(x, y, z - 1));
        if (x < this.sizeX - 1) found.accept(this.index(x + 1, y, z));
        if (y < this.sizeY - 1) found.accept(this.index(x, y + 1, z));
        if (z < this.sizeZ - 1) found.accept(this.index(x, y, z + 1));
    }

    // whether the ray gets from this block (which does not stop it) out of the region, but not through the ground
    private boolean trace(int x, int y, int z, double startX, double startY, double startZ, double dirX, double dirY, double dirZ, Consumer<BlockPos> passed) {
        int blockX = x, blockY = y, blockZ = z, stepX = dirX > 0 ? 1 : -1, stepY = dirY > 0 ? 1 : -1, stepZ = dirZ > 0 ? 1 : -1;
        // how far it is to the next block in every direction
        double nextX = dirX == 0 ? Double.MAX_VALUE : ((dirX > 0 ? 1 : 0) - startX) / dirX, deltaX = Math.abs(1 / dirX);
        double nextY = dirY == 0 ? Double.MAX_VALUE : ((dirY > 0 ? 1 : 0) - startY) / dirY, deltaY = Math.abs(1 / dirY);
        double nextZ = dirZ == 0 ? Double.MAX_VALUE : ((dirZ > 0 ? 1 : 0) - startZ) / dirZ, deltaZ = Math.abs(1 / dirZ);
        while (true) {
            if (nextX <= nextY && nextX <= nextZ) {
                blockX += stepX;
                nextX += deltaX;
                if (blockX < 0 || blockX >= this.sizeX) return true;
            } else if (nextY <= nextZ) {
                blockY += stepY;
                nextY += deltaY;
                if (blockY < 0) return false;
                if (blockY >= this.sizeY) return true;
            } else {
                blockZ += stepZ;
                nextZ += deltaZ;
                if (blockZ < 0 || blockZ >= this.sizeZ) return true;
            }
            if (passed != null) passed.accept(this.pos(blockX, blockY, blockZ));
            double[] block = this.block(blockX, blockY, blockZ);
            if (block == OPEN) continue;
            if (block == FULL || hits(block, x + startX - blockX, y + startY - blockY, z + startZ - blockZ, dirX, dirY, dirZ)) return false;
        }
    }

    private static boolean hits(double[] boxes, double x, double y, double z, double dirX, double dirY, double dirZ) {
        for (int i = 0; i < boxes.length; i += 6) {
            // dividing by 0 gives the right infinity: the start is never exactly on a side of a box
            double x1 = (boxes[i] - x) / dirX, x2 = (boxes[i + 3] - x) / dirX;
            double y1 = (boxes[i + 1] - y) / dirY, y2 = (boxes[i + 4] - y) / dirY;
            double z1 = (boxes[i + 2] - z) / dirZ, z2 = (boxes[i + 5] - z) / dirZ;
            if (Math.max(Math.max(Math.min(x1, x2), Math.min(y1, y2)), Math.min(z1, z2)) <= Math.min(Math.min(Math.max(x1, x2), Math.max(y1, y2)), Math.max(z1, z2))) return true;
        }
        return false;
    }

    private double[] block(int x, int y, int z) {
        int index = this.index(x, y, z);
        double[] block = this.blocks[index];
        if (block == null) this.blocks[index] = block = this.boxes.computeIfAbsent(this.level.getBlockState(this.pos(x, y, z)), state -> boxes(this.shape.apply(state)));
        return block;
    }

    private static double[] boxes(VoxelShape shape) {
        if (shape.isEmpty()) return OPEN;
        if (shape == Shapes.block() || net.minecraft.world.level.block.Block.isShapeFullBlock(shape)) return FULL;
        List<AABB> list = shape.toAabbs();
        double[] boxes = new double[list.size() * 6];
        int i = 0;
        for (AABB box : list)
            for (double value : new double[]{box.minX - EPSILON, box.minY - EPSILON, box.minZ - EPSILON, box.maxX + EPSILON, box.maxY + EPSILON, box.maxZ + EPSILON}) boxes[i++] = value;
        return boxes;
    }

    private int index(int x, int y, int z) {
        return (x * this.sizeY + y) * this.sizeZ + z;
    }

    private int x(int index) {
        return index / this.sizeZ / this.sizeY;
    }

    private int y(int index) {
        return index / this.sizeZ % this.sizeY;
    }

    private int z(int index) {
        return index % this.sizeZ;
    }

    private BlockPos pos(int x, int y, int z) {
        return new BlockPos(this.minX + x, this.minY + y, this.minZ + z);
    }
}
