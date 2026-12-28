package org.bukkit.craftbukkit;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.MoonriseConstants;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.player.ChunkSystemServerPlayer;
import ca.spottedleaf.moonrise.patches.chunk_system.util.ParallelSearchRadiusIteration;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.storage.StarlightSectionData;
import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.slf4j.Logger;

/**
 * Halcyon - shows a player the chunks beyond the server's view distance, without keeping them loaded.
 * Replaces the plugin BetterView. Blocks of the tech hider are end stone there for everybody, the core hider counts as well.
 * One per player, used on the main thread only: it copies what is loaded, a single thread does the rest.
 */
public final class HlcyFarView {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int DISTANCE = Math.min(Integer.getInteger("hlcy.far-view-distance", 32), MoonriseConstants.MAX_VIEW_DISTANCE); // 0 turns it off
    // in real time, areas can run with thousands of ticks per second; a bit less than a tick at 20 TPS
    private static final long ROUND_NANOS = TimeUnit.MILLISECONDS.toNanos(40);
    private static final long RECHECK_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long NEAR_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final int CHUNKS_AT_ONCE = 128;
    private static final int UNANSWERED = 384; // chunks the client may be behind, so that slow connections do not lag
    private static final long ANSWER_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int LOADS_PER_ROUND = 3; // may have to generate terrain
    private static final int LOADS_AT_ONCE = 16;

    private static final String[] LIGHT = {"BlockLight", "SkyLight"};

    private static final int NOT_SENT = -1;
    private static final int OUTDATED = -2;

    private static final Executor WORKER = worker();

    private final ServerPlayer player;
    private final ServerLevel level;
    private final boolean enabled;

    private int centerX;
    private int centerZ;
    private int near;
    private int far;

    private final Long2IntOpenHashMap sent = new Long2IntOpenHashMap(); // what the client has from here, with the changes of the chunk back then
    private final LongOpenHashSet pending = new LongOpenHashSet();
    private final LongOpenHashSet toLoad = new LongOpenHashSet(); // neither loaded nor on the disk with light
    private final Queue<Result> results = new ConcurrentLinkedQueue<>();
    private int working;
    private int loading;
    private int next; // looks for chunks the client does not have
    private int nextOutdated; // comes after that, as the client still shows the old ones
    private long nextRound;
    private long nextRecheck;
    private long lastNear; // when the normal view distance last sent a chunk or moved

    private int total; // chunks sent, also the id of the ping after them
    private int pinged;
    private int answered;
    private volatile int pong;
    private long answerTime;

    private record Result(long chunk, int changes, Data data, boolean missing) {
    }

    private record Data(LevelChunkSection[] sections, Map<Heightmap.Types, long[]> heightmaps, byte[] blocks, ClientboundLightUpdatePacketData light) {
    }

    public HlcyFarView(ServerPlayer player, ServerLevel level) {
        this.player = player;
        this.level = level;
        this.enabled = DISTANCE > 0 && !Bukkit.getPluginManager().isPluginEnabled("BetterView");
        this.sent.defaultReturnValue(NOT_SENT);
    }

    private static Executor worker() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "Hlcy far view");
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 2);
            return thread;
        });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /** How far the client may see, at least the distance the server sends itself. */
    public int distance(int near, int client) {
        return this.enabled ? Math.max(near, Math.min(DISTANCE, client < 0 ? DISTANCE : client)) : near;
    }

    /** How many chunks per second the normal view distance may load or send: no limit, as everything further away waits for them. */
    public double rate(double configured) {
        return this.enabled ? -1 : configured;
    }

    /** Before the chunks of the normal view distance are updated. */
    public void center(int x, int z, int near, int far) {
        this.lastNear = System.nanoTime();
        this.centerX = x;
        this.centerZ = z;
        this.near = near;
        this.far = far;
        this.next = 0;
        this.nextOutdated = 0;
        for (LongIterator iterator = this.toLoad.iterator(); iterator.hasNext(); ) {
            long chunk = iterator.nextLong();
            if (this.wants(chunk)) continue;
            iterator.remove();
            this.pending.remove(chunk);
        }
    }

    /** After the chunks of the normal view distance are updated, and before the client gets the new center: takes away what is too far now. */
    public void dropOutOfRange() {
        ObjectIterator<Long2IntMap.Entry> iterator = this.sent.long2IntEntrySet().fastIterator();
        while (iterator.hasNext()) {
            long chunk = iterator.next().getLongKey();
            if (this.inRange(chunk, this.far)) continue;
            iterator.remove();
            this.player.connection.send(new ClientboundForgetLevelChunkPacket(ChunkPos.unpack(chunk)));
        }
    }

    /** A chunk leaves the normal view distance. If it returns true, the client keeps it until it gets the one from here. */
    public boolean keep(int x, int z) {
        long chunk = CoordinateUtils.getChunkKey(x, z);
        if (this.far <= this.near || !this.inRange(chunk, this.far)) return false;
        this.sent.put(chunk, OUTDATED);
        return true;
    }

    /** The normal view distance has sent the chunk, which replaces the one from here. */
    public void replaced(int x, int z) {
        this.lastNear = System.nanoTime();
        this.sent.remove(CoordinateUtils.getChunkKey(x, z));
    }

    /** What the core hider shows has changed. */
    public void resendCores() {
        for (Long2IntMap.Entry entry : this.sent.long2IntEntrySet()) {
            if (this.touchesCore(entry.getLongKey())) entry.setValue(OUTDATED);
        }
        this.nextOutdated = 0;
    }

    /** The client has worked off everything up to this ping. Called by the network thread. */
    public void pong(int id) {
        this.pong = id;
    }

    public void tick(long time) {
        if (this.far <= this.near || time - this.nextRound < 0) return;
        this.nextRound = time + ROUND_NANOS;

        for (Result result; (result = this.results.poll()) != null; ) this.finish(result);
        this.ping(time);

        for (int i = 0; i < LOADS_PER_ROUND && this.loading < LOADS_AT_ONCE && !this.toLoad.isEmpty(); i++) this.load(this.nearestToLoad());

        long[] around = ParallelSearchRadiusIteration.getSearchIteration(this.far + 1);
        while (this.hasRoom() && this.next < around.length) {
            long chunk = this.around(around[this.next]);
            if (this.comesSoon(chunk, time)) break; // chunks that are not connected with the player flicker
            this.next++;
            if (this.sent.get(chunk) == NOT_SENT) this.request(chunk);
        }
        while (this.next == around.length && this.hasRoom() && this.nextOutdated < around.length) {
            long chunk = this.around(around[this.nextOutdated++]);
            if (this.isOutdated(chunk)) this.request(chunk);
        }

        if (this.nextOutdated < around.length) {
            this.nextRecheck = time + RECHECK_NANOS;
        } else if (time - this.nextRecheck >= 0) {
            this.nextOutdated = 0;
        }
    }

    /** The client has nothing at this place yet, but the normal view distance is about to send it. */
    private boolean comesSoon(long chunk, long time) {
        return time - this.lastNear < NEAR_NANOS && this.inRange(chunk, this.near) && this.sent.get(chunk) == NOT_SENT
            && !((ChunkSystemServerPlayer) this.player).moonrise$getChunkLoader().getSentChunksRaw().contains(chunk);
    }

    private boolean hasRoom() {
        return this.working < CHUNKS_AT_ONCE && this.working + this.total - this.answered < UNANSWERED;
    }

    private long around(long offset) {
        return CoordinateUtils.getChunkKey(this.centerX + CoordinateUtils.getChunkX(offset), this.centerZ + CoordinateUtils.getChunkZ(offset));
    }

    private void ping(long time) {
        int pong = this.pong;
        if (pong > this.answered && pong <= this.total) {
            this.answered = pong;
            this.answerTime = time;
        } else if (this.answered == this.pinged) {
            this.answerTime = time;
        } else if (time - this.answerTime >= ANSWER_NANOS) {
            this.answered = this.pinged; // some clients never answer
        }
        if (this.pinged == this.total) return;
        this.pinged = this.total;
        this.player.connection.send(new ClientboundPingPacket(this.total));
    }

    private boolean inRange(long chunk, int distance) {
        return ChunkTrackingView.isWithinDistance(this.centerX, this.centerZ, distance, CoordinateUtils.getChunkX(chunk), CoordinateUtils.getChunkZ(chunk), true);
    }

    private boolean wants(long chunk) {
        return this.inRange(chunk, this.far) && !this.inRange(chunk, this.near);
    }

    private LevelChunk loaded(long chunk) {
        return this.level.moonrise$getFullChunkIfLoaded(CoordinateUtils.getChunkX(chunk), CoordinateUtils.getChunkZ(chunk));
    }

    private boolean isOutdated(long chunk) {
        int changes = this.sent.get(chunk);
        if (changes < 0) return true;
        LevelChunk loaded = this.loaded(chunk); // only loaded chunks can change
        return loaded != null && changes(loaded) != changes;
    }

    private static int changes(LevelChunk chunk) {
        return chunk.hlcyChanges & Integer.MAX_VALUE;
    }

    private void request(long chunk) {
        if (!this.wants(chunk) || !this.pending.add(chunk)) return;
        this.working++;
        LevelChunk loaded = this.loaded(chunk);
        if (loaded != null) {
            this.build(loaded);
            return;
        }
        ChunkPos pos = ChunkPos.unpack(chunk);
        this.level.getChunkSource().chunkMap.read(pos).whenCompleteAsync((tag, error) -> this.work(chunk, 0, () -> {
            if (error != null) throw new IllegalStateException(error);
            return tag.isEmpty() ? null : this.read(tag.get(), pos);
        }), WORKER);
    }

    private long nearestToLoad() {
        long chunk = 0;
        int nearest = Integer.MAX_VALUE;
        for (LongIterator iterator = this.toLoad.iterator(); iterator.hasNext(); ) {
            long candidate = iterator.nextLong();
            int x = CoordinateUtils.getChunkX(candidate) - this.centerX;
            int z = CoordinateUtils.getChunkZ(candidate) - this.centerZ;
            if (x * x + z * z >= nearest) continue;
            nearest = x * x + z * z;
            chunk = candidate;
        }
        return chunk;
    }

    private void load(long chunk) {
        this.toLoad.remove(chunk);
        this.loading++;
        ((ChunkSystemServerLevel) this.level).moonrise$getChunkTaskScheduler().scheduleChunkLoad(
            CoordinateUtils.getChunkX(chunk), CoordinateUtils.getChunkZ(chunk), ChunkStatus.FULL, true, Priority.LOW, access -> {
                this.loading--;
                this.working++;
                if (access instanceof LevelChunk loaded) this.build(loaded);
                else this.results.add(new Result(chunk, 0, null, false));
            });
    }

    // copies on the main thread, the rest is done by the worker
    private void build(LevelChunk chunk) {
        int changes = changes(chunk);
        LevelChunkSection[] sections = new LevelChunkSection[chunk.getSections().length];
        for (int i = 0; i < sections.length; i++) sections[i] = chunk.getSections()[i].copy();
        Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
        for (Map.Entry<Heightmap.Types, Heightmap> entry : chunk.getHeightmaps()) {
            if (entry.getKey().sendToClient()) heightmaps.put(entry.getKey(), entry.getValue().getRawData().clone());
        }
        SWMRNibbleArray[] sky = chunk.starlight$getSkyNibbles();
        SWMRNibbleArray[] block = chunk.starlight$getBlockNibbles();
        WORKER.execute(() -> this.work(chunk.getPos().pack(), changes, () -> prepare(sections, heightmaps, sky, block)));
    }

    private void work(long chunk, int changes, Supplier<Data> work) {
        Data data = null;
        boolean missing = false;
        try {
            data = work.get();
            missing = data == null;
        } catch (Throwable throwable) {
            LOGGER.error("Could not show the far chunk {}", ChunkPos.unpack(chunk), throwable);
        }
        this.results.add(new Result(chunk, changes, data, missing));
    }

    /** Null if the chunk is not finished or has no light. */
    private Data read(CompoundTag tag, ChunkPos pos) {
        if (!tag.contains("isLightOn") || !tag.contains(SaveUtil.STARLIGHT_VERSION_TAG)) return null;
        // upgrading takes away the light of older versions, but it is good enough from afar: to renew it, every chunk would have to be loaded
        Map<Integer, CompoundTag> light = new HashMap<>();
        tag.getListOrEmpty("sections").compoundStream().forEach(section -> {
            CompoundTag old = new CompoundTag();
            for (String key : LIGHT) if (section.contains(key)) old.put(key, section.get(key));
            light.put(section.getIntOr("Y", 0), old);
        });
        tag = this.level.getChunkSource().chunkMap.upgradeChunkTag(tag);
        tag.getListOrEmpty("sections").compoundStream().forEach(section -> section.merge(light.getOrDefault(section.getIntOr("Y", 0), new CompoundTag())));
        SerializableChunkData chunk = SerializableChunkData.parse(this.level, this.level.palettedContainerFactory(), tag);
        if (chunk == null || chunk.chunkStatus() != ChunkStatus.FULL) return null;

        LevelChunkSection[] sections = new LevelChunkSection[this.level.getSectionsCount()];
        SWMRNibbleArray[] sky = StarLightEngine.getFilledEmptyLight(this.level);
        SWMRNibbleArray[] block = StarLightEngine.getFilledEmptyLight(this.level);
        int minLight = WorldUtil.getMinLightSection(this.level);
        for (SerializableChunkData.SectionData section : chunk.sectionData()) {
            if (section.chunkSection() != null) sections[this.level.getSectionIndexFromSectionY(section.y())] = section.chunkSection();
            StarlightSectionData states = (StarlightSectionData) (Object) section;
            int skyState = states.starlight$getSkyLightState();
            int blockState = states.starlight$getBlockLightState();
            if (skyState >= 0) sky[section.y() - minLight] = new SWMRNibbleArray(section.skyLight() == null ? null : section.skyLight().getData(), skyState);
            if (blockState >= 0) block[section.y() - minLight] = new SWMRNibbleArray(section.blockLight() == null ? null : section.blockLight().getData(), blockState);
        }
        for (int i = 0; i < sections.length; i++) {
            if (sections[i] == null) sections[i] = new LevelChunkSection(this.level.palettedContainerFactory(), this.level, pos, this.level.getSectionYFromSectionIndex(i));
        }
        Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(chunk.heightmaps());
        heightmaps.keySet().removeIf(type -> !type.sendToClient());
        return prepare(sections, heightmaps, sky, block);
    }

    private static Data prepare(LevelChunkSection[] sections, Map<Heightmap.Types, long[]> heightmaps, SWMRNibbleArray[] sky, SWMRNibbleArray[] block) {
        for (LevelChunkSection section : sections) hideTech(section);
        return new Data(sections, heightmaps, write(sections), new ClientboundLightUpdatePacketData(sky, block));
    }

    private static boolean isTech(BlockState state) {
        Material material = BlockHider.getMaterial(state);
        return material != Material.MOVING_PISTON && BlockHider.getBlocks().contains(material); // worlds use moving pistons as an invisible floor
    }

    private static void hideTech(LevelChunkSection section) {
        if (section.hasOnlyAir() || !section.maybeHas(HlcyFarView::isTech)) return;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (isTech(section.getBlockState(x, y, z))) section.getStates().set(x, y, z, BlockHider.ENDSTONE);
                }
            }
        }
        section.recalcBlockCounts(); // the client gets the number of blocks with water too
    }

    private static byte[] write(LevelChunkSection[] sections) {
        int size = 0;
        for (LevelChunkSection section : sections) size += section.getSerializedSize();
        ByteBuf buffer = Unpooled.buffer(size);
        for (LevelChunkSection section : sections) section.write(new FriendlyByteBuf(buffer));
        byte[] bytes = new byte[buffer.readableBytes()];
        buffer.readBytes(bytes);
        return bytes;
    }

    private void finish(Result result) {
        long chunk = result.chunk;
        this.working--;
        if (result.missing && this.wants(chunk)) {
            this.toLoad.add(chunk); // stays pending
            return;
        }
        this.pending.remove(chunk);
        if (!this.wants(chunk)) return;

        this.sent.put(chunk, result.changes);
        if (result.data == null) return; // failed, not again until the player comes back

        int x = CoordinateUtils.getChunkX(chunk);
        int z = CoordinateUtils.getChunkZ(chunk);
        byte[] blocks = this.hideCore(x, z, result.data.sections) ? write(result.data.sections) : result.data.blocks;
        this.total++;
        // block entities are left out
        this.player.connection.send(new ClientboundLevelChunkWithLightPacket(x, z, new ClientboundLevelChunkPacketData(result.data.heightmaps, blocks), result.data.light));
    }

    private static CraftCoreHider coreHider() {
        return ((CraftServer) Bukkit.getServer()).getCoreHider();
    }

    private boolean touchesCore(long chunk) {
        int x = CoordinateUtils.getChunkX(chunk) << 4;
        int z = CoordinateUtils.getChunkZ(chunk) << 4;
        CraftCoreHider hider = coreHider();
        return hider.hasRegions() && hider.touches(x, this.level.getMinY(), z, x + 15, this.level.getMaxY(), z + 15);
    }

    // on the main thread, as the hider changes there
    private boolean hideCore(int chunkX, int chunkZ, LevelChunkSection[] sections) {
        if (!this.touchesCore(CoordinateUtils.getChunkKey(chunkX, chunkZ))) return false;
        CraftCoreHider hider = coreHider();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        boolean hidden = false;
        for (int i = 0; i < sections.length; i++) {
            int minX = chunkX << 4, minY = this.level.getSectionYFromSectionIndex(i) << 4, minZ = chunkZ << 4;
            if (!hider.touches(minX, minY, minZ, minX + 15, minY + 15, minZ + 15)) continue;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        if (hider.shouldHideCore(pos.set(minX + x, minY + y, minZ + z), this.player.getUUID())) sections[i].getStates().set(x, y, z, BlockHider.ENDSTONE);
                    }
                }
            }
            sections[i].recalcBlockCounts(); // hidden air counts now, the client leaves out sections with nothing but air
            hidden = true;
        }
        return hidden;
    }
}
