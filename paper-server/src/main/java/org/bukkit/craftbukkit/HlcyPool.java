package org.bukkit.craftbukkit;

import com.mojang.serialization.Dynamic;
import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Platform;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.SharedConstants;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Block;
import org.bukkit.craftbukkit.block.data.CraftBlockData;

/**
 * Halcyon - servers in reserve: started by the proxy with HLCY_POOL, a server stops here as soon as everything is loaded that is the same for every
 * server. Nothing of its folder was read by then except for the plugin jars. The proxy then replaces the folder with a link to the real one
 * and sends its path, from there on it is a normal start.
 */
public final class HlcyPool {

    /** the proxy (ServerPool) waits for these lines. Without the second one it starts a server of its own */
    private static final String WAITING = "[HlcyPool] waiting", RUNNING = "[HlcyPool] running";

    /** the rehearsal is running: what it loads is thrown away and must not get into the API or the blocks and items */
    public static volatile boolean rehearsing;

    private HlcyPool() {
    }

    public static void await() throws IOException {
        // the server that trains the class cache inherits the variable
        if (System.getenv("HLCY_POOL") == null || System.getenv("HLCY_TRAINING") != null) return;

        // now and not later: without it this server is useless
        Function chdir = NativeLibrary.getInstance(Platform.C_LIBRARY_NAME).getFunction(Platform.isWindows() ? "_chdir" : "chdir");
        Path start = Path.of("").toAbsolutePath();
        if (chdir.invokeInt(new Object[]{start.toString()}) != 0) exit("can not change the folder");

        try {
            rehearse();
        } catch (Throwable e) {
            // a class that failed once stays broken. The proxy starts normal servers then
            e.printStackTrace();
            exit("the rehearsal failed");
        }

        System.out.println(WAITING);
        String line = readLine();
        // the proxy is gone or does not need this server anymore
        if (line == null || line.equals("stop")) Runtime.getRuntime().halt(0);

        // Java remembers the path of the start, the link there leads to the same folder as the new working directory
        Path folder = Path.of(line);
        if (chdir.invokeInt(new Object[]{folder.toString()}) != 0 || !Files.isSameFile(Path.of("."), folder) || !Files.isSameFile(start, folder)
            || !new File("server.properties").isFile()) { // not in the folder of the start
            exit("the folder is not " + folder);
        }
        System.out.println(RUNNING);
    }

    /**
     * Loads the data of Minecraft once like every start does, and what else is slow only the first time. The real start does it again with the
     * packs of its world, but Java has the code ready by then. Nothing in here may read or write the folder.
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

        // big tables that do not need a server
        for (String name : new String[]{"net.minecraft.world.entity.SpawnPlacements", "io.papermc.paper.adventure.AdventureCodecs"}) Class.forName(name);
        ServerExplosion.hlcyLoad();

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
