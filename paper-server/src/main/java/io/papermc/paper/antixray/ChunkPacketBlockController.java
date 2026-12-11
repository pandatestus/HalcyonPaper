package io.papermc.paper.antixray;

import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.bukkit.Material;
import org.bukkit.craftbukkit.BlockHider;
import org.bukkit.craftbukkit.CraftCoreHider;
import org.bukkit.craftbukkit.SignHider;
import org.bukkit.craftbukkit.entity.CraftPlayer;

public class ChunkPacketBlockController {

    public static final ChunkPacketBlockController NO_OPERATION_INSTANCE = new ChunkPacketBlockController();
    private static final Palette<BlockState> GLOBAL_BLOCKSTATE_PALETTE = new GlobalPalette<>(Block.BLOCK_STATE_REGISTRY);

    protected ChunkPacketBlockController() {
    }

    public BlockState[] getPresetBlockStates(Level level, ChunkPos chunkPos, int chunkSectionY) {
        return new BlockState[]{Blocks.END_STONE.defaultBlockState(), Blocks.STRUCTURE_VOID.defaultBlockState()};
    }

    public boolean shouldModify(ServerPlayer player, LevelChunk chunk) {
        return true;
    }

    public ChunkPacketInfo<BlockState> getChunkPacketInfo(ClientboundLevelChunkWithLightPacket chunkPacket, LevelChunk chunk) {
        return new ChunkPacketInfo<>(chunkPacket, chunk);
    }

    public void modifyBlocks(ClientboundLevelChunkWithLightPacket chunkPacket, ChunkPacketInfo<BlockState> chunkPacketInfo) {
        net.minecraft.server.MinecraftServer.LOGGER.info("skipped");
        chunkPacket.setReady(true);
    }

    public void modifyBlocks(ClientboundLevelChunkWithLightPacket chunkPacket, ChunkPacketInfo<BlockState> chunkPacketInfo, ServerPlayer player) {
        obfuscate(chunkPacketInfo, player);
        chunkPacketInfo.getChunkPacket().setReady(true);
    }

    public void obfuscate(ChunkPacketInfo<BlockState> chunkPacketInfo, ServerPlayer player) {
        if (chunkPacketInfo == null || player == null) {
            MinecraftServer.LOGGER.info("chunk or player null");
            return;
        }

        CraftCoreHider coreHider = MinecraftServer.getServer().server.getCoreHider();

        BitStorageReader bitStorageReader = new BitStorageReader();
        BitStorageWriter bitStorageWriter = new BitStorageWriter();
        LevelChunk chunk = chunkPacketInfo.getChunk();

        // if(!techhider.shouldHideChunk(chunk)) return;

        int maxChunkSectionIndex = chunk.getSectionsCount() - 1;

        bitStorageReader.setBuffer(chunkPacketInfo.getBuffer());
        bitStorageWriter.setBuffer(chunkPacketInfo.getBuffer());

        BlockState disguiseState = BlockHider.getState(player.getBukkitEntity());
        BlockPos blueSign = coreHider.isTeamBlue(player.getUUID()) ? null : coreHider.getBlueSignPos();
        BlockPos redSign = coreHider.isTeamRed(player.getUUID()) ? null : coreHider.getRedSignPos();
        BlockPos.MutableBlockPos worldPos = new BlockPos.MutableBlockPos();

        for (int chunkSectionIndex = 0; chunkSectionIndex <= maxChunkSectionIndex; chunkSectionIndex++) {

            LevelChunkSection section = chunk.getSections()[chunkSectionIndex];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }

            // a custom predicate may hide any block, so only the default one can be ruled out by the palette
            int sectionMinY = chunk.getSectionYFromSectionIndex(chunkSectionIndex) << 4;
            if (player.getBukkitEntity().getHideTechIf() == null
                && !coreHider.touches(chunk, sectionMinY)
                && !section.maybeHas(state -> BlockHider.getBlocks().contains(BlockHider.getMaterial(state)))) {
                continue;
            }

            PalettedContainer<BlockState> states = section.getStates();

            int disguiseIndex = -1;

            Palette<BlockState> palette = states.data.palette();
            int paletteSize = palette.getSize();

            for (int disguiseI = 0; disguiseI < paletteSize; disguiseI++) {
                if (palette.valueFor(disguiseI) == disguiseState) {
                    disguiseIndex = disguiseI;
                    break;
                }
            }

            if (disguiseIndex == -1) {
                ShortArrayList positions = new ShortArrayList();
                BlockState[] newStates = collectHiddenBlocksInSection(player.getBukkitEntity(), coreHider, chunk, chunkSectionIndex, section, disguiseState, positions);

                if (!positions.isEmpty()) {
                    SectionPos sectionPos = SectionPos.of(chunk.getPos(), chunk.getSectionYFromSectionIndex(chunkSectionIndex));

                    ClientboundSectionBlocksUpdatePacket updatePacket = new ClientboundSectionBlocksUpdatePacket(sectionPos, positions.toShortArray(), newStates);

                    chunkPacketInfo.getChunkPacket().getExtraPackets().add(updatePacket);
                }
                disguiseIndex = 0;
            }

            bitStorageReader.setBits(chunkPacketInfo.getBits(chunkSectionIndex));
            bitStorageWriter.setBits(chunkPacketInfo.getBits(chunkSectionIndex));
            bitStorageReader.setIndex(chunkPacketInfo.getIndex(chunkSectionIndex));
            bitStorageWriter.setIndex(chunkPacketInfo.getIndex(chunkSectionIndex));

            for (int idx = 0; idx < 4096; idx++) {
                int originalIndex = bitStorageReader.read();
                BlockState state = palette.valueFor(originalIndex);

                int localX = idx & 15;
                int localZ = (idx >> 4) & 15;
                int localY = (idx >> 8) & 15;

                worldPos.set(chunk.getPos().getMinBlockX() + localX, sectionMinY + localY, chunk.getPos().getMinBlockZ() + localZ);

                int newIndex;
                if (worldPos.equals(blueSign) || worldPos.equals(redSign)) {
                    int signIndex = -1;
                    for (int pi = 0; pi < paletteSize; pi++) {
                        if (palette.valueFor(pi).getBlock() == Blocks.OAK_WALL_SIGN) {
                            signIndex = pi;
                            break;
                        }
                    }

                    newIndex = signIndex != -1 ? signIndex : disguiseIndex;

                    if (signIndex == -1) {
                        BlockPos signPos = worldPos.immutable();
                        List<Packet<?>> extraPackets = chunkPacketInfo.getChunkPacket().getExtraPackets();
                        extraPackets.add(new ClientboundBlockUpdatePacket(signPos, BlockHider.OAK_WALL_SIGN));
                        extraPackets.add(SignHider.stolenSignData(player, signPos));
                    }
                } else if (BlockHider.shouldHide(player.getBukkitEntity(), BlockHider.getMaterial(state), worldPos) || coreHider.shouldHideCore(worldPos, player.getUUID())) {
                    newIndex = disguiseIndex;
                } else {
                    newIndex = originalIndex;
                }

                bitStorageWriter.write(newIndex);
            }

            bitStorageWriter.flush();
        }
    }

    private BlockState[] collectHiddenBlocksInSection(CraftPlayer player, CraftCoreHider coreHider, LevelChunk chunk, int chunkSectionIndex, LevelChunkSection section, BlockState disguise, ShortArrayList positions) {
        List<BlockState> states = new ArrayList<>();

        int baseX = chunk.getPos().x << 4;
        int baseZ = chunk.getPos().z << 4;
        int baseY = chunk.getSectionYFromSectionIndex(chunkSectionIndex) << 4;

        for (int x = 0; x < 16; x++) {
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    BlockState state = section.getBlockState(x, y, z);
                    BlockPos pos = new BlockPos(baseX + x, baseY + y, baseZ + z);
                    Material material = BlockHider.getMaterial(state);
                    if (BlockHider.shouldHide(player, material, pos) || coreHider.shouldHideCore(pos, player.getUniqueId())) {
                        states.add(disguise);
                        positions.add((short) ((x << 8) | (z << 4) | y));
                    }
                }
            }
        }

        return states.toArray(new BlockState[0]);
    }

    public void onBlockChange(Level level, BlockPos blockPos, BlockState newBlockState, BlockState oldBlockState, int flags, int maxUpdateDepth) {
    }

    public void onPlayerLeftClickBlock(ServerPlayerGameMode serverPlayerGameMode, BlockPos blockPos, ServerboundPlayerActionPacket.Action action, Direction direction, int worldHeight, int sequence) {
    }
}

