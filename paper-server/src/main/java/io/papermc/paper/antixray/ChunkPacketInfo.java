package io.papermc.paper.antixray;

import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.bukkit.craftbukkit.BlockHider;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.Palette;

public class ChunkPacketInfo<T> {

    private ClientboundLevelChunkWithLightPacket chunkPacket;
    private final LevelChunk chunk;
    private final int[] bits;
    private final Object[] palettes;
    private final int[] indexes;
    private final Object[][] presetValues;
    private byte[] buffer;
    private final int[] hlcyCounts; // Halcyon - where the block and the fluid count of each section are

    public ChunkPacketInfo(LevelChunk chunk) {
        this.chunk = chunk;
        int sections = chunk.getSectionsCount();
        bits = new int[sections];
        palettes = new Object[sections];
        indexes = new int[sections];
        hlcyCounts = new int[sections];
        presetValues = new Object[sections][];
    }

    public ClientboundLevelChunkWithLightPacket getChunkPacket() {
        return chunkPacket;
    }

    public void setChunkPacket(ClientboundLevelChunkWithLightPacket chunkPacket) {
        this.chunkPacket = chunkPacket;
    }

    public LevelChunk getChunk() {
        return chunk;
    }

    public void hlcySetCounts(int chunkSectionIndex, int index) {
        hlcyCounts[chunkSectionIndex] = index;
    }

    /** The counts of what the player gets to see: the real ones would tell how much water is hidden. */
    public void hlcyWriteCounts(int chunkSectionIndex, int blocks, int fluids) {
        int index = hlcyCounts[chunkSectionIndex];
        buffer[index] = (byte) (blocks >> 8);
        buffer[index + 1] = (byte) blocks;
        buffer[index + 2] = (byte) (fluids >> 8);
        buffer[index + 3] = (byte) fluids;
    }

    public boolean hlcyOnlyAir(int chunkSectionIndex) {
        int index = hlcyCounts[chunkSectionIndex];
        return buffer[index] == 0 && buffer[index + 1] == 0;
    }

    public byte[] getBuffer() {
        return buffer;
    }

    public void setBuffer(byte[] buffer) {
        this.buffer = buffer;
    }

    public int getBits(int chunkSectionIndex) {
        return bits[chunkSectionIndex];
    }

    public void setBits(int chunkSectionIndex, int bits) {
        this.bits[chunkSectionIndex] = bits;
    }

    @SuppressWarnings("unchecked")
    public Palette<T> getPalette(int chunkSectionIndex) {
        return (Palette<T>) palettes[chunkSectionIndex];
    }

    public void setPalette(int chunkSectionIndex, Palette<T> palette) {
        palettes[chunkSectionIndex] = palette;
    }

    public int getIndex(int chunkSectionIndex) {
        return indexes[chunkSectionIndex];
    }

    public void setIndex(int chunkSectionIndex, int index) {
        indexes[chunkSectionIndex] = index;
    }

    @SuppressWarnings("unchecked")
    public T[] getPresetValues(int chunkSectionIndex) {
        return (T[]) BlockHider.getHiderPreset();
    }

    public void setPresetValues(int chunkSectionIndex, T[] presetValues) {
        if(presetValues == null) return;
        this.presetValues[chunkSectionIndex] = presetValues;
    }

    public boolean isWritten(int chunkSectionIndex) {
        return bits[chunkSectionIndex] != 0;
    }
}
