package org.bukkit.craftbukkit;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

// Halcyon - block recorder for fight replays: LevelChunk.setBlockState reports every changed block of the overworld here while recording is on.
// HalcyonFightSystem calls start/drain/stop/stateString via reflection (drain once per tick). Area ticks run on several threads, so add() locks.
public final class HlcyBlockRecorder {
    private static final int MAX_ENTRIES = 40_000_000;

    public static volatile boolean active;
    private static final Object LOCK = new Object();
    private static long[] buffer = new long[1 << 12]; // pairs of {BlockPos.asLong, state id}
    private static int size;

    private HlcyBlockRecorder() {
    }

    public static void start() {
        synchronized (LOCK) {
            size = 0;
            active = true;
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            active = false;
            size = 0;
            buffer = new long[1 << 12];
        }
    }

    // Called from LevelChunk.setBlockState
    public static void add(long pos, BlockState state) {
        synchronized (LOCK) {
            if (!active || size >= MAX_ENTRIES) return;
            if (size + 2 > buffer.length) buffer = java.util.Arrays.copyOf(buffer, buffer.length * 2);
            buffer[size++] = pos;
            buffer[size++] = Block.getId(state);
        }
    }

    // {pos, state id, pos, state id, ...} since the last call
    public static long[] drain() {
        synchronized (LOCK) {
            long[] result = java.util.Arrays.copyOf(buffer, size);
            size = 0;
            if (buffer.length > 1 << 16) buffer = new long[1 << 12];
            return result;
        }
    }

    public static String stateString(int id) {
        return org.bukkit.craftbukkit.block.data.CraftBlockData.createData(Block.stateById(id)).getAsString();
    }
}
