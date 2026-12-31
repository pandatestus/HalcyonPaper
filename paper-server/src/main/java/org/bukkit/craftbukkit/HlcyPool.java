package org.bukkit.craftbukkit;

import com.mojang.serialization.Dynamic;
import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Platform;
import io.papermc.paper.configuration.PaperConfigurations;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.minecraft.SharedConstants;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.gamerules.GameRules;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.plugin.Plugin;
import org.spigotmc.SpigotWorldConfig;

/**
 * Halcyon - servers in reserve: started by the proxy with HLCY_POOL, a server waits as soon as everything is loaded that is the same for every
 * server. The proxy then replaces its folder with a link to the real one and sends the path, from there on it is a normal start.
 * <p>
 * HLCY_POOL=2: the folder is a copy of the CloneServer without its regions. The server waits after FAWE is enabled ({@link #awaitLate}), what differs
 * between servers is read again afterwards. Otherwise it waits before anything of the folder is read except for the plugin jars ({@link #await}).
 */
public final class HlcyPool {

    /** the proxy (ServerPool) waits for these lines. Without the second one it starts a server of its own */
    private static final String WAITING = "[HlcyPool] waiting", RUNNING = "[HlcyPool] running";

    /** the rehearsal is running: what it loads is thrown away and must not get into the API or the blocks and items */
    public static volatile boolean rehearsing;

    private static final Path START = Path.of("").toAbsolutePath();
    private static Function chdir;
    private static boolean late;

    private HlcyPool() {
    }

    /** this server waits, or has waited, in {@link #awaitLate} */
    public static boolean isLate() {
        return late;
    }

    public static void await() throws IOException {
        String pool = System.getenv("HLCY_POOL");
        // the server that trains the class cache inherits the variable
        if (pool == null || System.getenv("HLCY_TRAINING") != null) return;

        // now and not later: without it this server is useless
        chdir = NativeLibrary.getInstance(Platform.C_LIBRARY_NAME).getFunction(Platform.isWindows() ? "_chdir" : "chdir");
        if (chdir.invokeInt(new Object[]{START.toString()}) != 0) exit("can not change the folder");

        // without the world there are no dimensions
        late = pool.equals("2") && new File("world/level.dat").isFile() && new File("world/dimensions/minecraft/overworld/data/minecraft/world_gen_settings.dat").isFile();
        try {
            if (!late) rehearse();
            warmUp();
        } catch (Throwable e) {
            // a class that failed once stays broken. The proxy starts normal servers then
            e.printStackTrace();
            exit("the rehearsal failed");
        }
        if (!late) waitForFolder();
    }

    /** the plugins are loaded, but only FAWE may be enabled by now: the others read the folder and the database */
    public static void awaitLate(CraftServer server) throws IOException {
        try {
            for (Plugin plugin : server.getPluginManager().getPlugins()) {
                if (plugin.getName().equals("FastAsyncWorldEdit")) {
                    server.enablePlugin(plugin);
                    if (!plugin.isEnabled()) exit("FAWE does not start");
                    // its table of all blocks
                    Class<?> adapter = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter", true, plugin.getClass().getClassLoader());
                    Object stone = adapter.getMethod("adapt", BlockData.class).invoke(null, Material.STONE.createBlockData());
                    stone.getClass().getMethod("toBaseBlock").invoke(stone);
                } else loadClasses(plugin);
            }
            // the config of a world, only so that Java has the code ready
            DedicatedServer minecraft = server.getServer();
            minecraft.paperConfigurations.createWorldConfig(PaperConfigurations.createWorldContextMap(minecraft.storageSource.getDimensionPath(Level.OVERWORLD), Level.OVERWORLD.identifier(),
                new SpigotWorldConfig("world", net.kyori.adventure.key.Key.key("overworld")), minecraft.registryAccess(), new GameRules(FeatureFlags.DEFAULT_FLAGS)));
        } catch (Throwable e) {
            e.printStackTrace();
            exit("the plugins can not be prepared");
        }
        waitForFolder();
    }

    // loaded and verified (getDeclaredMethods does that), not initialized. Classes for plugins or versions that are not here fail
    private static void loadClasses(Plugin plugin) throws Exception {
        ClassLoader loader = plugin.getClass().getClassLoader();
        try (JarFile jar = new JarFile(new File(plugin.getClass().getProtectionDomain().getCodeSource().getLocation().toURI()))) {
            for (JarEntry entry : java.util.Collections.list(jar.entries())) {
                String name = entry.getName();
                if (!name.endsWith(".class") || name.startsWith("META-INF/")) continue;
                try {
                    Class.forName(name.substring(0, name.length() - 6).replace('/', '.'), false, loader).getDeclaredMethods();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void waitForFolder() throws IOException {
        System.out.println(WAITING);
        String line = readLine();
        // the proxy is gone or does not need this server anymore
        if (line == null || line.equals("stop")) Runtime.getRuntime().halt(0);

        // Java remembers the path of the start, the link there leads to the same folder as the new working directory
        Path folder = Path.of(line);
        if (chdir.invokeInt(new Object[]{folder.toString()}) != 0 || !Files.isSameFile(Path.of("."), folder) || !Files.isSameFile(START, folder)
            || !new File("server.properties").isFile()) { // not in the folder of the start
            exit("the folder is not " + folder);
        }
        System.out.println(RUNNING);
    }

    /**
     * Loads the data of Minecraft once like every start does. The real start does it again with the packs of its world, but Java has the code ready
     * by then. Nothing in here may read or write the folder.
     */
    private static void rehearse() throws Exception {
        rehearsing = true;
        WorldLoader.InitConfig config = new WorldLoader.InitConfig(
            new WorldLoader.PackConfig(ServerPacksSource.createVanillaTrustedRepository(), WorldDataConfiguration.DEFAULT, false, true),
            Commands.CommandSelection.DEDICATED, LevelBasedPermissionSet.GAMEMASTER);
        Util.<CloseableResourceManager>blockUntilDone(executor -> WorldLoader.load(config,
            context -> new WorldLoader.DataLoadOutput<>(null, context.datapackDimensions()),
            (resources, data, registries, nothing) -> resources, Util.backgroundExecutor(), executor)).get().close();
        rehearsing = false;
    }

    private static void warmUp() throws Exception {
        // big tables that do not need a server
        for (String name : new String[]{"net.minecraft.world.entity.SpawnPlacements", "io.papermc.paper.adventure.AdventureCodecs", "net.minecraft.util.profiling.jfr.JvmProfiler"}) Class.forName(name);
        ServerExplosion.hlcyLoad();
        // for spark and the motd
        java.lang.management.ManagementFactory.getPlatformMBeanServer();
        net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection().deserialize("a");

        // FAWE and Core turn the text of every block into its state
        for (Block block : BuiltInRegistries.BLOCK) {
            CraftBlockData.createData(BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, BlockStateParser.serialize(block.defaultBlockState()), false).blockState());
        }
        // FAWE updates its old names with this
        int version = SharedConstants.getCurrentVersion().dataVersion().version();
        CompoundTag stone = new CompoundTag();
        stone.putString("Name", "minecraft:stone");
        DataFixers.getDataFixer().update(References.BLOCK_STATE, new Dynamic<Tag>(NbtOps.INSTANCE, stone), 1631, version);
        DataFixers.getDataFixer().update(References.ITEM_NAME, new Dynamic<Tag>(NbtOps.INSTANCE, StringTag.valueOf("minecraft:stone")), 1631, version);
    }

    // byte by byte: what comes after this line belongs to the console
    private static String readLine() throws IOException {
        java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
        int b;
        while ((b = System.in.read()) != '\n') {
            if (b == -1) return null;
            if (b != '\r') line.write(b);
        }
        return line.toString(StandardCharsets.UTF_8);
    }

    private static void exit(String problem) {
        System.out.println("[HlcyPool] " + problem + ", stopping");
        org.apache.logging.log4j.LogManager.shutdown(); // writes what is still in the queue
        Runtime.getRuntime().halt(1);
    }
}
