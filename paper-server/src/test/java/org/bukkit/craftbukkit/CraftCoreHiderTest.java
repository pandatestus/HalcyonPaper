package org.bukkit.craftbukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@Normal
public class CraftCoreHiderTest {

    private static final int MAX = 20; // blue is 0 to 20 in every direction
    private static final BlockPos ROOM = new BlockPos(10, 10, 10);

    private final Map<BlockPos, BlockState> blocks = new HashMap<>();
    private final CraftCoreHider hider = new CraftCoreHider();
    private final ServerLevel level = mock(ServerLevel.class);
    private final CraftWorld world = mock(CraftWorld.class);

    @BeforeEach
    public void setUp() {
        when(this.level.getBlockState(any())).thenAnswer(call -> this.blocks.getOrDefault(call.getArgument(0, BlockPos.class), Blocks.AIR.defaultBlockState()));
        when(this.level.dimension()).thenReturn(Level.OVERWORLD);
        when(this.world.getHandle()).thenReturn(this.level);
        when(this.world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(call -> CraftBlock.at(this.level, new BlockPos(call.getArgument(0), call.getArgument(1), call.getArgument(2))));
        this.hider.setBlue(0, 0, 0, MAX, MAX, MAX);
        this.hider.setRed(100, 0, 100, 101, 1, 101);
    }

    private void build(Predicate<BlockPos> solid) {
        for (BlockPos pos : BlockPos.betweenClosed(0, 0, 0, MAX, MAX, MAX)) if (solid.test(pos)) this.blocks.put(pos.immutable(), Blocks.END_STONE.defaultBlockState());
        this.hider.calculateBlue(this.world);
    }

    // a room with a hull that is this thick
    private void buildRoom(int hull) {
        this.build(pos -> Math.min(Math.min(pos.getX(), pos.getY()), pos.getZ()) < hull || Math.max(Math.max(pos.getX(), pos.getY()), pos.getZ()) > MAX - hull);
    }

    private boolean hidden(BlockPos pos) {
        return this.hider.shouldHideCore(pos, UUID.randomUUID());
    }

    // like a TNT whose rays do not get through any block
    private void explode(double x, double y, double z) {
        ServerExplosion.hlcyLoad();
        BlockPos origin = BlockPos.containing(x, y, z).offset(-8, -8, -8);
        List<BlockPos> cells = new ArrayList<>();
        for (int cell = 0; cell < 4096; cell++) cells.add(origin.offset(cell & 15, cell >> 4 & 15, cell >> 8));
        for (int cell = 0; cell < 4096; cell++) HlcyRays.RESISTANCE.put(cell, this.level.getBlockState(cells.get(cell)).isAir() ? 0.0F : 100.0F);
        for (int ray = 0; ray < HlcyRays.RAYS; ray++) HlcyRays.POWER.put(ray, 5.0F);
        HlcyRays.run(x, y, z, origin.getX(), origin.getY(), origin.getZ(), true);
        List<BlockPos> visited = new ArrayList<>();
        for (int cell = 0; cell < 4096; cell++) if (HlcyRays.visited(cell)) visited.add(cells.get(cell));
        this.hider.notifyExplosion(this.world, visited);
    }

    @Test
    public void closedRoomBehindThinHullIsHidden() {
        this.buildRoom(1);
        assertFalse(this.hidden(new BlockPos(0, 10, 10)), "the hull is shown");
        assertTrue(this.hidden(ROOM));
    }

    @Test
    public void openRoomIsShown() {
        this.buildRoom(1);
        for (BlockPos pos : BlockPos.betweenClosed(0, 8, 8, 0, 12, 12)) this.blocks.remove(pos);
        this.hider.calculateBlue(this.world);
        assertFalse(this.hidden(new BlockPos(15, 15, 15)));
    }

    @Test
    public void explosionInWaterShowsNothing() {
        this.buildRoom(3);
        BlockPos water = new BlockPos(10, 2, 10); // below the room
        this.blocks.put(water, Blocks.WATER.defaultBlockState());
        this.hider.calculateBlue(this.world);
        this.explode(10.5, 2.06, 10.5);
        assertTrue(this.hidden(water));
        assertTrue(this.hidden(ROOM));
    }

    @Test
    public void explosionInClosedRoomShowsNothing() {
        this.buildRoom(3);
        this.explode(10.5, 10.06, 10.5);
        assertTrue(this.hidden(ROOM));
    }

    @Test
    public void raysThroughTheEdgeOfTwoBlocksShowNothing() {
        // the hull runs diagonally, its blocks only touch at their edges
        this.build(pos -> pos.getX() + pos.getZ() == 20 || pos.getX() + pos.getZ() > 20 && (pos.getX() == MAX || pos.getZ() == MAX || pos.getY() == 0 || pos.getY() == MAX));
        BlockPos behind = new BlockPos(12, 10, 12);
        assertTrue(this.hidden(behind));
        this.explode(9.3, 10.06, 9.3);
        assertTrue(this.hidden(behind));
        assertEquals(0, BlockPos.betweenClosedStream(0, 0, 0, MAX, MAX, MAX).filter(pos -> pos.getX() + pos.getZ() > 20 && this.level.getBlockState(pos).isAir() && !this.hidden(pos)).count());
    }

    @Test
    public void explosionInTheHullShowsTheRoom() {
        this.buildRoom(2);
        assertTrue(this.hidden(ROOM));
        this.blocks.remove(new BlockPos(0, 10, 10));
        this.blocks.remove(new BlockPos(1, 10, 10));
        this.explode(-0.5, 10.06, 10.5);
        assertFalse(this.hidden(new BlockPos(1, 10, 10)));
        assertFalse(this.hidden(ROOM));
    }

    @Test
    public void playerIsHiddenOnlyWithFeetAndHead() {
        this.buildRoom(2);
        for (int x = 0; x < 2; x++) this.blocks.remove(new BlockPos(x, 11, 10));
        this.hider.calculateBlue(this.world); // shows the row at y = 11, the room is too big for it
        ServerPlayer viewer = mock(ServerPlayer.class);
        when(viewer.getUUID()).thenReturn(UUID.randomUUID());
        assertTrue(this.hidden(new BlockPos(10, 10, 10)) && !this.hidden(new BlockPos(10, 11, 10)) && this.hidden(new BlockPos(10, 12, 10)));

        assertFalse(this.hider.shouldHideEntity(this.entity(ServerPlayer.class, 10), viewer), "head is shown");
        assertFalse(this.hider.shouldHideEntity(this.entity(ServerPlayer.class, 11), viewer), "feet are shown");
        assertTrue(this.hider.shouldHideEntity(this.entity(ServerPlayer.class, 12), viewer));
        assertTrue(this.hider.shouldHideEntity(this.entity(PrimedTnt.class, 10), viewer), "only players have two halves");
    }

    private <T extends Entity> T entity(Class<T> type, int y) {
        T entity = mock(type);
        when(entity.level()).thenReturn(this.level);
        when(entity.blockPosition()).thenReturn(new BlockPos(10, y, 10));
        when(entity.getEyePosition()).thenReturn(new Vec3(10.5, y + 1.62, 10.5));
        return entity;
    }
}
