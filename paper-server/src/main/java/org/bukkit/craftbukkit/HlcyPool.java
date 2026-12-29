package org.bukkit.craftbukkit;

import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Platform;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Halcyon - servers in reserve: started by the proxy with HLCY_POOL, a server stops here as soon as everything is loaded that is the same for every
 * server. Nothing of its folder was read by then except for the plugin jars. The proxy then replaces the folder with a link to the real one
 * and sends its path, from there on it is a normal start.
 */
public final class HlcyPool {

    /** the proxy (ServerPool) waits for these lines. Without the second one it starts a server of its own */
    private static final String WAITING = "[HlcyPool] waiting", RUNNING = "[HlcyPool] running";

    private HlcyPool() {
    }

    public static void await() throws IOException {
        // the server that trains the class cache inherits the variable
        if (System.getenv("HLCY_POOL") == null || System.getenv("HLCY_TRAINING") != null) return;

        // now and not later: without it this server is useless
        Function chdir = NativeLibrary.getInstance(Platform.C_LIBRARY_NAME).getFunction(Platform.isWindows() ? "_chdir" : "chdir");
        Path start = Path.of("").toAbsolutePath();
        if (chdir.invokeInt(new Object[]{start.toString()}) != 0) exit("can not change the folder");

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
        System.out.flush();
        Runtime.getRuntime().halt(1);
    }
}
