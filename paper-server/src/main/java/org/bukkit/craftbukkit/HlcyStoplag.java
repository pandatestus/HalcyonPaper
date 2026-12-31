package org.bukkit.craftbukkit;

import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.apache.commons.lang3.ArrayUtils;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.RegisteredListener;

// Halcyon - HlcyCore's stoplag listener ignores blocks outside the plots with a stoplag, so it is not asked about them.
// HlcyCore calls set via reflection whenever a stoplag goes on or off.
public final class HlcyStoplag {
    private static final RegisteredListener[] NONE = {};
    private static volatile Active active = new Active(null, new BoundingBox[0]);

    private record Active(Listener listener, BoundingBox[] boxes) {
    }

    private HlcyStoplag() {
    }

    public static void set(Listener listener, BoundingBox[] boxes) {
        active = new Active(listener, boxes);
    }

    // Whether there are none to ask about any block of the section with this lowest corner
    public static boolean nobodyIn(HandlerList handlers, int x, int y, int z) {
        RegisteredListener[] all = handlers.getRegisteredListeners();
        if (all.length == 0) return true;
        Active stoplag = active;
        if (all.length > 1 || all[0].getListener() != stoplag.listener) return false;
        for (BoundingBox box : stoplag.boxes) {
            if (box.intersects(x, z, x + 15, z + 15) && box.minY() <= y + 15 && box.maxY() >= y) return false;
        }
        return true;
    }

    // The same for any block of the box or so many blocks around it
    public static boolean nobodyIn(HandlerList handlers, BoundingBox area, int margin) {
        RegisteredListener[] all = handlers.getRegisteredListeners();
        if (all.length == 0) return true;
        Active stoplag = active;
        if (all.length > 1 || all[0].getListener() != stoplag.listener) return false;
        for (BoundingBox box : stoplag.boxes) {
            if (box.intersects(area.inflatedBy(margin))) return false;
        }
        return true;
    }

    // The listeners to ask about the block there, only for events the stoplag judges by their block
    public static RegisteredListener[] listeners(HandlerList handlers, int x, int y, int z) {
        RegisteredListener[] all = handlers.getRegisteredListeners();
        if (all.length == 0) return all;
        Active stoplag = active;
        for (BoundingBox box : stoplag.boxes) {
            if (box.isInside(x, y, z)) return all;
        }
        for (int i = 0; i < all.length; i++) {
            if (all[i].getListener() == stoplag.listener) return all.length == 1 ? NONE : ArrayUtils.remove(all, i);
        }
        return all;
    }
}
