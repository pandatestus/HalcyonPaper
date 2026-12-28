package org.bukkit.craftbukkit.event;

import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.event.block.BlockPhysicsEvent;

// Halcyon - faster redstone: the block data is only made for a listener that asks for it
public final class CraftBlockPhysicsEvent extends BlockPhysicsEvent {

    private final BlockState state;

    public CraftBlockPhysicsEvent(final Block block, final BlockState state, final Block source) {
        super(block, null, source);
        this.state = state;
    }

    @Override
    public Material getChangedType() {
        return this.state.getBukkitMaterial();
    }

    @Override
    public BlockData getChangedBlockData() {
        return CraftBlockData.createData(this.state);
    }

    @Override
    public String getEventName() {
        return "BlockPhysicsEvent";
    }
}
