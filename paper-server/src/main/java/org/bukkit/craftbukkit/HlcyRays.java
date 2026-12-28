package org.bukkit.craftbukkit;

import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import net.minecraft.server.MinecraftServer;

// Halcyon - the rays of a TNT explosion over a flat copy of the 16x16x16 blocks around it. ServerExplosion fills in the blocks and the power of every ray.
// Written in Rust with 16 rays at once (paper-server/native/hlcy_rays.rs). Where that does not run, the Java version below finds the same blocks in the same order.
// Only for the main thread.
public final class HlcyRays {
    public static final int RAYS = 1352; // blocks on the surface of a 16x16x16 cube
    private static final int PADDED = 1360, STEPS = 24, CELLS = 4096; // whole groups of 16, the last 8 rays have no power
    private static final float AIR = 0.22500001F;

    // one block of memory that Java and Rust share, the order is the same as in hlcy_rays.rs
    private static final ByteBuffer MEMORY = ByteBuffer.allocateDirect(PADDED * 24 + PADDED * 4 + CELLS * 16 + 64).alignedSlice(64).order(ByteOrder.nativeOrder());
    private static final DoubleBuffer STEP = part(0, PADDED * 24).asDoubleBuffer(); // x of all rays, y of all rays, z of all rays
    public static final FloatBuffer POWER = part(PADDED * 24, PADDED * 4).asFloatBuffer();
    public static final FloatBuffer RESISTANCE = part(PADDED * 28, CELLS * 4).asFloatBuffer(); // x | y << 4 | z << 8; 0 = air, negative = outside of the world
    public static final IntBuffer HITS = part(PADDED * 28 + CELLS * 4, CELLS * 4).asIntBuffer(); // blocks that get destroyed, in the order they are found
    private static final IntBuffer FIRST = part(PADDED * 28 + CELLS * 8, CELLS * 4).asIntBuffer(); // Rust: earliest ray and step of a hit block, otherwise -1. Java: round of the last hit
    private static final IntBuffer VISITED = part(PADDED * 28 + CELLS * 12, CELLS * 4).asIntBuffer(); // round in which a ray went through the block

    private static int round;
    private static long address; // 0 = Java

    private HlcyRays() {
    }

    private static ByteBuffer part(final int from, final int length) {
        return MEMORY.slice(from, length).order(ByteOrder.nativeOrder());
    }

    public static void init(final double[] rays) {
        for (int ray = 0; ray < RAYS; ray++) for (int axis = 0; axis < 3; axis++) STEP.put(axis * PADDED + ray, rays[ray * 3 + axis]);
        for (int i = 0; i < CELLS; i++) {
            RESISTANCE.put(i, Float.NaN); // out of reach, never read
            FIRST.put(i, -1);
        }
        try {
            load();
        } catch (final Throwable t) {
            address = 0;
            MinecraftServer.LOGGER.warn("TNT rays run in Java, the faster version cannot be used: {}", t.toString());
        }
    }

    /** @param visit also mark every block a ray goes through, see {@link #visited}
     *  @return number of blocks in {@link #HITS} */
    public static int run(final double x, final double y, final double z, final int originX, final int originY, final int originZ, final boolean visit) {
        round++;
        return address != 0 ? rays(address, visit ? round : 0, x, y, z, originX, originY, originZ) : java(x, y, z, originX, originY, originZ);
    }

    /** Whether a ray of the last run went through the block, only after run(..., true). */
    public static boolean visited(final int cell) {
        return VISITED.get(cell) == round;
    }

    private static int floor(final double d) {
        final int i = (int) d;
        return d < i ? i - 1 : i;
    }

    private static int java(final double centerX, final double centerY, final double centerZ, final int originX, final int originY, final int originZ) {
        final int round = HlcyRays.round;
        int count = 0;
        for (int ray = 0; ray < RAYS; ray++) {
            final double stepX = STEP.get(ray), stepY = STEP.get(PADDED + ray), stepZ = STEP.get(2 * PADDED + ray);
            double x = centerX, y = centerY, z = centerZ;
            float power = POWER.get(ray);
            do {
                final int cell = floor(x) - originX | floor(y) - originY << 4 | floor(z) - originZ << 8;
                final float resistance = RESISTANCE.get(cell);
                if (resistance < 0.0F) break;
                VISITED.put(cell, round);
                if (resistance != 0.0F) {
                    power -= resistance;
                    if (power > 0.0F && FIRST.get(cell) != round) {
                        FIRST.put(cell, round);
                        HITS.put(count++, cell);
                    }
                }
                power -= AIR;
                x += stepX;
                y += stepY;
                z += stepZ;
            } while (power > 0.0F);
        }
        return count;
    }

    private static native long address(ByteBuffer memory);

    private static native int rays(long address, int visit, double x, double y, double z, int originX, int originY, int originZ);

    private static void load() throws Exception {
        final boolean windows = System.getProperty("os.name").startsWith("Windows");
        if (!System.getProperty("os.arch").equals("amd64")) throw new UnsupportedOperationException(System.getProperty("os.arch"));
        if (windows) {
            // Java only uses level 3 itself if the CPU has AVX-512
            if (!ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class).getVMOption("UseAVX").getValue().equals("3")) throw new UnsupportedOperationException("the CPU has no AVX-512");
        } else {
            final String cpu = Files.readString(Path.of("/proc/cpuinfo"));
            for (final String flag : new String[]{"avx512f", "avx512bw", "avx512cd", "avx512dq", "avx512vl", "bmi2", "fma"})
                if (!cpu.contains(" " + flag + " ") && !cpu.contains(" " + flag + "\n")) throw new UnsupportedOperationException("the CPU has no " + flag);
        }
        final Path file = Files.createTempFile("hlcy_rays", windows ? ".dll" : ".so");
        try (InputStream in = HlcyRays.class.getResourceAsStream("/hlcy/hlcy_rays" + (windows ? ".dll" : ".so"))) {
            Files.write(file, in.readAllBytes());
            System.load(file.toAbsolutePath().toString());
        } finally {
            // shortcut: Windows cannot delete a loaded library, every start leaves 200 KB in the temp folder, clean up here if servers run on Windows for good
            if (!windows) Files.delete(file); // stays loaded
        }
        final long memory = address(MEMORY);
        selfTest(memory);
        address = memory;
        MinecraftServer.LOGGER.info("TNT rays run in Rust with 16 rays at once");
    }

    // both versions have to find the same blocks in random surroundings, otherwise the server stays with Java
    private static void selfTest(final long memory) {
        final Random random = new Random(4);
        for (int test = 0; test < 60; test++) {
            final double x = random.nextInt(-100, 100) + random.nextDouble(), y = random.nextInt(-100, 100) + random.nextInt(16) / 16.0, z = random.nextInt(-100, 100) + 0.49;
            final int originX = floor(x) - 8, originY = floor(y) - 8, originZ = floor(z) - 8, blocks = random.nextInt(4096), world = random.nextInt(16) == 0 ? 7 : 0;
            for (int cell = 0; cell < CELLS; cell++) RESISTANCE.put(cell, (cell >> 4 & 15) < world ? -1.0F : random.nextInt(4096) < blocks ? (random.nextInt(4) * random.nextInt(4) * 1.3F + 0.3F) * 0.3F : 0.0F);
            for (int ray = 0; ray < RAYS; ray++) POWER.put(ray, 4.0F * (0.7F + random.nextFloat() * 0.6F));
            round++;
            final int expected = java(x, y, z, originX, originY, originZ);
            final int[] hits = new int[expected];
            HITS.get(0, hits);
            final boolean[] visited = new boolean[CELLS];
            for (int cell = 0; cell < CELLS; cell++) {
                visited[cell] = visited(cell);
                FIRST.put(cell, -1);
            }
            round++;
            boolean same = rays(memory, round, x, y, z, originX, originY, originZ) == expected;
            for (int i = 0; i < expected; i++) same &= HITS.get(i) == hits[i];
            for (int cell = 0; cell < CELLS; cell++) same &= visited(cell) == visited[cell];
            if (!same) throw new IllegalStateException("Rust and Java find different blocks");
        }
        for (int cell = 0; cell < CELLS; cell++) RESISTANCE.put(cell, Float.NaN);
    }
}
