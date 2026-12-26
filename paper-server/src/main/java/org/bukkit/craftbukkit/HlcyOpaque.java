package org.bukkit.craftbukkit;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.AbstractSkullBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DecoratedPotBlock;
import net.minecraft.world.level.block.EnderChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

// Halcyon - which parts of a block nobody can look through, as boxes: min and max of the first, of the second, ...
// hlcy/sight.txt has them from the models and textures of the game (with the holes of trapdoors, windows, bars), written by scripts/hlcy-sight.py.
// shortcut: a face with many holes is up to 60 boxes, a whole wargear out of leaves or grates takes 2 s to calculate; use bitmaps per face if somebody builds that
final class HlcyOpaque {

    static final double[] OPEN = {}, FULL = {0, 0, 0, 1, 1, 1};
    private static final double EPSILON = 1.0E-4; // no gap between two boxes
    private static final Map<BlockState, double[]> BOXES = new IdentityHashMap<>();
    private static final Map<double[], Boolean> SEE_THROUGH = new IdentityHashMap<>();

    static {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(HlcyOpaque.class.getResourceAsStream("/hlcy/sight.txt"), StandardCharsets.UTF_8))) {
            List<double[]> shapes = new ArrayList<>();
            for (String line = reader.readLine(); !line.isEmpty(); line = reader.readLine()) shapes.add(parse(line));
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                String[] parts = line.split(" ");
                List<double[]> boxes = new ArrayList<>();
                for (int i = 1; i < parts.length; i++) {
                    String[] run = parts[i].split("\\*");
                    for (int count = run.length == 1 ? 1 : Integer.parseInt(run[1]); count > 0; count--) boxes.add(shapes.get(Integer.parseInt(run[0])));
                }
                List<BlockState> states = BuiltInRegistries.BLOCK.getValue(ResourceLocation.withDefaultNamespace(parts[0])).getStateDefinition().getPossibleStates();
                if (states.size() != boxes.size()) throw new IllegalStateException("hlcy/sight.txt does not fit to this version: " + parts[0]);
                for (int i = 0; i < boxes.size(); i++) BOXES.put(states.get(i), boxes.get(i));
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private HlcyOpaque() {
    }

    static double[] boxes(BlockState state) {
        double[] boxes = BOXES.get(state);
        if (boxes == null) BOXES.put(state, boxes = withoutModel(state));
        return boxes;
    }

    private static double[] withoutModel(BlockState state) {
        Block block = state.getBlock();
        boolean solid = block instanceof BedBlock || block instanceof ShulkerBoxBlock || block instanceof AbstractSkullBlock || block instanceof DecoratedPotBlock || block instanceof EnderChestBlock;
        VoxelShape shape = solid ? state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) : state.getOcclusionShape();
        if (shape.isEmpty()) return OPEN;
        if (Block.isShapeFullBlock(shape)) return FULL;
        List<AABB> list = shape.toAabbs();
        double[] result = new double[list.size() * 6];
        for (int i = 0; i < list.size(); i++) {
            AABB box = list.get(i);
            set(result, i * 6, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
        }
        return result;
    }

    /** Whether one can look through somewhere in every direction: glass, bars or a fence, but no slab, stair or closed trapdoor without holes. */
    static boolean seeThrough(double[] boxes) {
        return boxes == OPEN || boxes != FULL && SEE_THROUGH.computeIfAbsent(boxes, HlcyOpaque::hasGaps);
    }

    private static boolean hasGaps(double[] boxes) {
        for (int axis = 0; axis < 3; axis++) {
            boolean gap = false;
            for (int i = 0; i < 256 && !gap; i++) {
                double a = (i % 16 + 0.5) / 16, b = (i / 16 + 0.5) / 16;
                int first = axis == 0 ? 1 : 0, second = axis == 2 ? 1 : 2;
                gap = true;
                for (int box = 0; box < boxes.length && gap; box += 6)
                    gap = a < boxes[box + first] || a > boxes[box + first + 3] || b < boxes[box + second] || b > boxes[box + second + 3];
            }
            if (!gap) return false;
        }
        return true;
    }

    private static double[] parse(String line) {
        if (line.equals("-")) return OPEN;
        if (line.equals("0,0,0,16,16,16")) return FULL;
        String[] boxes = line.split(" ");
        double[] result = new double[boxes.length * 6];
        for (int i = 0; i < boxes.length; i++) {
            double[] box = new double[6];
            String[] values = boxes[i].split(",");
            for (int j = 0; j < 6; j++) box[j] = Double.parseDouble(values[j]) / 16;
            set(result, i * 6, box);
        }
        return result;
    }

    private static void set(double[] result, int at, double... box) {
        for (int i = 0; i < 6; i++) result[at + i] = box[i] + (i < 3 ? -EPSILON : EPSILON);
    }
}
