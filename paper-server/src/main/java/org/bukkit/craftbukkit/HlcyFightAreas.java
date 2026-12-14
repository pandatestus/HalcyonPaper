package org.bukkit.craftbukkit;

import com.mojang.logging.LogUtils;
import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.slf4j.Logger;

// Halcyon - fight areas: tick area and hidden regions of the fight arena per mode, read from fight-areas.yml in the server folder.
// Without the file (e.g. on Bau) nothing happens; a broken file stops the start. HalcyonFightSystem calls apply(mode)
// via reflection once it knows the mode, and reads the hidden regions with region(name).
public final class HlcyFightAreas {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final File FILE = new File("fight-areas.yml");
    public static final List<String> REGIONS = List.of("tick-area", "blue-tech", "red-tech", "blue-core", "red-core");
    private static final List<String> REQUIRED = List.of("tick-area", "blue-tech", "red-tech");

    private static Map<String, Map<String, int[]>> modes; // null without the file
    private static Map<String, int[]> active;

    private HlcyFightAreas() {
    }

    // Called before plugins load. false stops the server.
    public static boolean load() {
        if (!FILE.isFile()) return true;
        try {
            modes = parse(YamlConfiguration.loadConfiguration(FILE));
            LOGGER.info("[FightAreas] loaded modes {}", modes.keySet());
            return true;
        } catch (IllegalArgumentException e) {
            LOGGER.error("[FightAreas] {} is broken, not starting: {}", FILE, e.getMessage());
            return false;
        }
    }

    public static boolean isLoaded() {
        return modes != null;
    }

    // Makes the tick area of the mode (20 TPS) and sets the core hider; false if the mode has no entry
    public static boolean apply(String mode) {
        if (modes == null) return false;
        Map<String, int[]> regions = modes.get(mode.toLowerCase(Locale.ROOT));
        if (regions == null) return false;
        ServerLevel level = MinecraftServer.getServer().overworld();
        if (active != null && active != regions) {
            int[] old = active.get("tick-area");
            level.hlcyAreaTickRemove(old[0], old[1], old[2], old[3], old[4], old[5]);
        }
        int[] box = regions.get("tick-area");
        if (level.hlcyAreaTickRate(box[0], box[1], box[2], box[3], box[4], box[5]) < 0) {
            level.hlcyAreaTickSet(box[0], box[1], box[2], box[3], box[4], box[5], 20.0F);
        }
        int[] blue = regions.get("blue-core");
        int[] red = regions.get("red-core");
        if (blue != null && red != null) {
            CraftCoreHider hider = ((CraftServer) org.bukkit.Bukkit.getServer()).getCoreHider();
            hider.setBlue(blue[0], blue[1], blue[2], blue[3], blue[4], blue[5]);
            hider.setRed(red[0], red[1], red[2], red[3], red[4], red[5]);
        }
        active = regions;
        LOGGER.info("[FightAreas] mode {}: tick area {} {} {} to {} {} {}", mode, box[0], box[1], box[2], box[3], box[4], box[5]);
        return true;
    }

    // Absolute box {minX, minY, minZ, maxX, maxY, maxZ} of the applied mode, or null
    public static int[] region(String name) {
        if (active == null) return null;
        int[] box = active.get(name);
        return box == null ? null : box.clone();
    }

    private static Map<String, Map<String, int[]>> parse(YamlConfiguration config) {
        int[] center = point(config.getList("center", List.of(0, 100, 0)), "center");
        ConfigurationSection section = config.getConfigurationSection("modes");
        if (section == null || section.getKeys(false).isEmpty()) throw new IllegalArgumentException("no modes");
        Map<String, Map<String, int[]>> result = new HashMap<>();
        for (String mode : section.getKeys(false)) {
            ConfigurationSection entry = section.getConfigurationSection(mode);
            if (entry == null) throw new IllegalArgumentException(mode + " is not a section");
            Map<String, int[]> regions = new HashMap<>();
            for (String name : entry.getKeys(false)) {
                if (!REGIONS.contains(name)) throw new IllegalArgumentException(mode + "." + name + " is unknown, allowed: " + REGIONS);
                regions.put(name, box(entry.getList(name), mode + "." + name, center));
            }
            for (String name : REQUIRED) {
                if (!regions.containsKey(name)) throw new IllegalArgumentException(mode + "." + name + " is missing");
            }
            if (regions.containsKey("blue-core") != regions.containsKey("red-core")) {
                throw new IllegalArgumentException(mode + " needs both blue-core and red-core or neither");
            }
            result.put(mode.toLowerCase(Locale.ROOT), regions);
        }
        return result;
    }

    // [[x, y, z], [x, y, z]] relative to the center -> absolute min/max box
    private static int[] box(List<?> list, String path, int[] center) {
        if (list == null || list.size() != 2) throw new IllegalArgumentException(path + " must be [[x, y, z], [x, y, z]]");
        int[] a = point(list.get(0), path);
        int[] b = point(list.get(1), path);
        int[] box = new int[6];
        for (int i = 0; i < 3; i++) {
            box[i] = Math.min(a[i], b[i]) + center[i];
            box[i + 3] = Math.max(a[i], b[i]) + center[i];
        }
        return box;
    }

    private static int[] point(Object value, String path) {
        if (!(value instanceof List<?> list) || list.size() != 3) throw new IllegalArgumentException(path + " must contain [x, y, z]");
        int[] point = new int[3];
        for (int i = 0; i < 3; i++) {
            if (!(list.get(i) instanceof Integer number)) throw new IllegalArgumentException(path + " has a non-integer " + list.get(i));
            point[i] = number;
        }
        return point;
    }
}
