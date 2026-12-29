package org.bukkit.craftbukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.netty.buffer.Unpooled;
import io.papermc.paper.antixray.ChunkPacketBlockController;
import io.papermc.paper.antixray.ChunkPacketInfo;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.HlcyRegion;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.phys.Vec3;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@Normal
public class CraftCoreHiderTest {

    private static final int MAX = 20; // blue is 0 to 20 in every direction
    private static final BlockPos ROOM = new BlockPos(10, 10, 10);

    private final Map<BlockPos, BlockState> blocks = new HashMap<>();
    private final CraftCoreHider hider = new CraftCoreHider();
    private final ServerLevel level = mock(ServerLevel.class, withSettings().stubOnly()); // recording every call takes minutes
    private final CraftWorld world = mock(CraftWorld.class, withSettings().stubOnly());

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
    public void windowOfTrapdoorsShowsTheRoom() {
        this.buildRoom(1);
        for (BlockPos pos : BlockPos.betweenClosed(0, 8, 8, 0, 12, 12)) this.blocks.put(pos.immutable(), Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true).setValue(TrapDoorBlock.FACING, Direction.EAST));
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
    public void explosionNextToAStairInTheHullShowsNothing() {
        this.buildRoom(1);
        BlockPos stair = new BlockPos(0, 10, 10);
        this.blocks.put(stair, Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST));
        this.hider.calculateBlue(this.world);
        assertTrue(this.hidden(ROOM));
        this.explode(-1.5, 10.06, 10.5);
        this.hider.notifyExplosion(this.world, new ArrayList<>(List.of(stair, stair.east()))); // rays that got into the stair
        assertFalse(this.hidden(stair));
        assertTrue(this.hidden(stair.east()));
        assertTrue(this.hidden(ROOM));
    }

    @Test
    public void explosionShowsWhatIsBehindASpawner() {
        this.buildRoom(1);
        BlockPos spawner = new BlockPos(0, 10, 10);
        this.blocks.put(spawner, Blocks.SPAWNER.defaultBlockState());
        this.hider.notifyExplosion(this.world, new ArrayList<>(List.of(spawner, spawner.east())));
        assertFalse(this.hidden(spawner.east()));
        assertFalse(this.hidden(ROOM));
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

    // everything is solid, except a hole in the hull and a room behind it
    private void buildHole(BlockState hole) {
        this.build(pos -> true);
        for (BlockPos pos : BlockPos.betweenClosed(1, 8, 8, 6, 12, 12)) this.blocks.remove(pos);
        this.blocks.put(new BlockPos(0, 10, 10), hole);
        this.hider.calculateBlue(this.world);
    }

    @Test
    public void holeShowsWhatIsVisibleAtAnAngle() {
        this.buildHole(Blocks.AIR.defaultBlockState());
        assertFalse(this.hidden(new BlockPos(7, 10, 10)), "straight");
        assertFalse(this.hidden(new BlockPos(5, 12, 12)), "at an angle");
        assertFalse(this.hidden(new BlockPos(7, 12, 12)), "wall at an angle");
        assertTrue(this.hidden(new BlockPos(1, 12, 12)), "beside the hole");
        assertTrue(this.hidden(new BlockPos(8, 10, 10)), "behind the wall");
    }

    @Test
    public void realShapesOfBlocksCount() {
        BlockPos up = new BlockPos(6, 12, 10), down = new BlockPos(6, 9, 10);
        this.buildHole(Blocks.STONE_SLAB.defaultBlockState()); // only the upper half is open
        assertFalse(this.hidden(up));
        assertFalse(this.hidden(down));
        this.buildHole(Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.DOUBLE));
        assertTrue(this.hidden(new BlockPos(1, 10, 10)));
        this.buildHole(Blocks.STONE_STAIRS.defaultBlockState()); // closed to the north, open to the east and west
        assertFalse(this.hidden(up));
        this.buildHole(Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST)); // the high half closes the hole
        assertTrue(this.hidden(new BlockPos(1, 10, 10)));
        this.buildHole(Blocks.GLASS.defaultBlockState());
        assertFalse(this.hidden(up));
        this.buildHole(Blocks.CONCRETE_POWDER.pick(DyeColor.WHITE).defaultBlockState());
        assertFalse(this.hidden(up));
        this.buildHole(Blocks.CONCRETE.pick(DyeColor.WHITE).defaultBlockState());
        assertTrue(this.hidden(new BlockPos(1, 10, 10)));
        this.buildHole(Blocks.LEVER.defaultBlockState()); // the tech hider shows a full block
        assertTrue(this.hidden(new BlockPos(1, 10, 10)));
    }

    // whether something in the room is shown through this block in the hull
    private boolean shows(BlockState hole) {
        this.buildHole(hole);
        return !this.hidden(new BlockPos(1, 10, 10));
    }

    @Test
    public void onlyRealGapsAreSeeThrough() {
        assertTrue(this.shows(Blocks.SPAWNER.defaultBlockState()), "has holes");
        assertTrue(this.shows(Blocks.IRON_BARS.defaultBlockState()));
        assertTrue(this.shows(Blocks.STAINED_GLASS.pick(DyeColor.WHITE).defaultBlockState()));
        assertFalse(this.shows(Blocks.DYED_SHULKER_BOX.pick(DyeColor.WHITE).defaultBlockState()));
        assertFalse(this.shows(Blocks.POWDER_SNOW.defaultBlockState()));
        assertTrue(this.shows(Blocks.SPRUCE_TRAPDOOR.defaultBlockState()), "lies on the ground");
        // stands in the hole, closed on the side to the room or outside
        for (Direction facing : new Direction[]{Direction.EAST, Direction.WEST}) {
            assertFalse(this.shows(Blocks.SPRUCE_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true).setValue(TrapDoorBlock.FACING, facing)), "no holes");
            assertTrue(this.shows(Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true).setValue(TrapDoorBlock.FACING, facing)), "holes");
            BlockState door = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.FACING, facing);
            assertFalse(this.shows(door));
            assertTrue(this.shows(door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER)), "window");
            assertTrue(this.shows(door.setValue(DoorBlock.OPEN, true)), "open door");
        }
    }

    @Test
    public void slabsAboveEachOtherLeaveNoGap() {
        // one block of the hull is missing, two slabs behind it cover the same height
        this.build(pos -> !pos.equals(new BlockPos(0, 10, 10)) && (pos.getX() < 3 || pos.getX() > 8 || pos.getY() < 8 || pos.getY() > 12 || pos.getZ() < 8 || pos.getZ() > 12));
        this.blocks.put(new BlockPos(1, 10, 10), Blocks.STONE_SLAB.defaultBlockState());
        this.blocks.put(new BlockPos(2, 10, 10), Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP));
        this.hider.calculateBlue(this.world);
        assertFalse(this.hidden(new BlockPos(2, 10, 10)));
        assertTrue(this.hidden(new BlockPos(3, 10, 10)));
    }

    @Test
    public void brokenBlockShowsWhatIsBehindIt() {
        this.buildHole(Blocks.STONE.defaultBlockState());
        assertTrue(this.hidden(new BlockPos(5, 12, 12)));
        BlockPos hole = new BlockPos(0, 10, 10);
        this.blocks.remove(hole);
        List<BlockPos> through = new ArrayList<>();
        new HlcySight(this.level, new HlcyRegion(0, 0, 0, MAX, MAX, MAX), HlcyOpaque::boxes).visibleThrough(hole, pos -> true, through::add);
        assertTrue(through.contains(new BlockPos(5, 12, 12)));
        assertTrue(through.contains(new BlockPos(7, 10, 10)));
        assertFalse(through.contains(new BlockPos(8, 10, 10)));
    }

    @Test
    public void playerIsHiddenOnlyWithFeetAndHead() {
        this.build(pos -> pos.getX() != 10 || pos.getZ() != 10 || pos.getY() < 10 || pos.getY() > 14);
        BlockPos shown = new BlockPos(10, 11, 10);
        this.hider.notifyBlocksDestroyed(this.world, shown, new ArrayList<>(List.of(shown)));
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

    @Test
    public void signIsGoneOnceItsPlaceIsShown() {
        this.buildRoom(3);
        BlockPos sign = this.hider.getBlueSignPos();
        assertTrue(this.hidden(sign));
        this.blocks.remove(sign);
        this.hider.notifyBlocksDestroyed(this.world, sign, new ArrayList<>());
        assertNull(this.hider.getBlueSignPos());
    }

    @Test
    public void chunkPacketShowsOnlyEndStoneInTheCore() throws ReflectiveOperationException {
        for (boolean disguise : new boolean[]{true, false}) { // with and without end stone in the palette
            for (boolean empty : new boolean[]{true, false}) {
                PalettedContainer<BlockState> states = CraftCoreHiderTest.container(disguise);
                if (!empty) for (int x = 0; x < 16; x++) states.set(x, 3, 5, Blocks.STONE.defaultBlockState());
                this.assertShown(states, UUID.randomUUID(), pos -> Blocks.END_STONE.defaultBlockState());
                UUID member = UUID.randomUUID();
                CraftPlayer blue = mock(CraftPlayer.class, withSettings().stubOnly());
                when(blue.getUniqueId()).thenReturn(member);
                this.hider.addBluePlayer(blue);
                this.assertShown(states, member, pos -> states.get(pos.getX(), pos.getY(), pos.getZ()));
            }
        }
    }

    private static PalettedContainer<BlockState> container(boolean disguise) {
        return new PalettedContainer<>(Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), disguise ? BlockHider.getHiderPreset() : null);
    }

    // reads the packet like a client: the section and its number of blocks, then the updates that come after it
    @SuppressWarnings("unchecked")
    private void assertShown(PalettedContainer<BlockState> states, UUID viewer, java.util.function.Function<BlockPos, BlockState> expected) throws ReflectiveOperationException {
        LevelChunkSection section = new LevelChunkSection(states, mock(PalettedContainer.class, withSettings().stubOnly()));
        LevelChunk chunk = mock(LevelChunk.class, withSettings().stubOnly());
        when(chunk.getSections()).thenReturn(new LevelChunkSection[]{section});
        when(chunk.getSectionsCount()).thenReturn(1);
        when(chunk.getSectionYFromSectionIndex(0)).thenReturn(0);
        when(chunk.getPos()).thenReturn(new ChunkPos(0, 0));
        ServerPlayer player = mock(ServerPlayer.class, withSettings().stubOnly());
        CraftPlayer bukkit = mock(CraftPlayer.class, withSettings().stubOnly());
        when(player.getUUID()).thenReturn(viewer);
        when(player.getBukkitEntity()).thenReturn(bukkit);
        ClientboundLevelChunkWithLightPacket packet = mock(ClientboundLevelChunkWithLightPacket.class, withSettings().stubOnly());
        List<Packet<?>> after = new ArrayList<>();
        when(packet.getExtraPackets()).thenReturn(after);

        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        ChunkPacketInfo<BlockState> info = new ChunkPacketInfo<>(chunk);
        info.setChunkPacket(packet);
        section.write(buffer, info, 0);
        byte[] bytes = new byte[buffer.readableBytes()];
        buffer.getBytes(0, bytes);
        info.setBuffer(bytes);

        Field running = MinecraftServer.class.getDeclaredField("SERVER");
        running.setAccessible(true);
        Object before = running.get(null);
        MinecraftServer server = mock(MinecraftServer.class, withSettings().stubOnly());
        server.server = mock(CraftServer.class, withSettings().stubOnly());
        when(server.server.getCoreHider()).thenReturn(this.hider);
        running.set(null, server);
        try {
            ChunkPacketBlockController.NO_OPERATION_INSTANCE.obfuscate(info, player);
        } finally {
            running.set(null, before);
        }

        FriendlyByteBuf client = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes));
        int count = client.readShort();
        client.readShort(); // fluids
        PalettedContainer<BlockState> shown = CraftCoreHiderTest.container(false);
        shown.read(client);
        for (Packet<?> extra : after) {
            ClientboundSectionBlocksUpdatePacket update = (ClientboundSectionBlocksUpdatePacket) extra;
            for (int i = 0; i < update.getPositions().length; i++) {
                int pos = update.getPositions()[i];
                BlockState old = shown.getAndSet(pos >> 8 & 15, pos & 15, pos >> 4 & 15, update.getStates()[i]);
                count += (old.isAir() ? 1 : 0) - (update.getStates()[i].isAir() ? 1 : 0);
            }
        }
        int blocks = 0;
        for (BlockPos pos : BlockPos.betweenClosed(0, 0, 0, 15, 15, 15)) {
            BlockState state = shown.get(pos.getX(), pos.getY(), pos.getZ());
            assertEquals(expected.apply(pos), state);
            if (!state.isAir()) blocks++;
        }
        assertEquals(blocks, count);
    }
}
