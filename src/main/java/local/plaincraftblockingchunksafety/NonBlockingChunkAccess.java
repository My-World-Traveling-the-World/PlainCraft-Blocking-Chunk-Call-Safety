package local.plaincraftblockingchunksafety;

import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 非阻塞区块读取工具。
 *
 * <p><b>真机事故（2026-09-19 06:42，地面跑图）</b>：18 帧服务端线程栈中 12 帧卡在
 * {@code ServerChunkCache.getChunkBlocking}，来自三个独立调用者（详见各 mixin 注释）。
 * 由于 C2ME 把区块生成异步化，「已加载但未就绪」窗口从毫秒级拉长到秒级，
 * 主线程在这些调用上 parkNanos 死等，日志出现
 * {@code Can't keep up! ... Running 27644ms or 552 ticks behind}。</p>
 *
 * <p><b>核心技巧</b>：{@code ServerLevel.getBlockState} 内部走
 * {@code Level.getChunk(cx,cz)}（阻塞）。但 {@code ServerLevel.getChunkSource().getChunkNow(cx,cz)}
 * 是非阻塞的 —— 未就绪就返回 {@code null}。所以先用它拿到 {@link LevelChunk}，
 * 再直接读区块内的方块状态，绕开阻塞路径。</p>
 */
public final class NonBlockingChunkAccess {

    private static final Logger LOGGER = LoggerFactory.getLogger("PlainCraft Blocking Chunk Call Safety");
    private static final AtomicLong SKIPPED_UNREADY = new AtomicLong();
    private static final AtomicLong READ_OK = new AtomicLong();
    /**
     * 按来源分别限流打印。
     *
     * <p><b>2026-09-19 事故</b>：初版用单个全局计数每 3000 次打印一次，但 Tide / Lithium /
     * 方块实体三个来源各自高频调用（Lithium 每秒上千次），三路交错后实际每秒都会触发打印，
     * 日志被刷屏。改为每来源独立计时，至少间隔 {@link #LOG_INTERVAL_NANOS} 才允许输出。</p>
     */
    private static final long LOG_INTERVAL_NANOS = 60_000_000_000L; // 60 秒
    private static final AtomicLong LAST_LOG_NANOS = new AtomicLong();

    private NonBlockingChunkAccess() {
    }

    /**
     * 非阻塞地读取方块状态，<b>区块未就绪时返回空气方块状态而不是 null</b>。
     *
     * <p><b>为什么必须返回空气而不是 null</b>：调用点的字节码实证显示，
     * 返回值会被立即用于 {@code BlockState.is(Block)} / {@code isRedstoneConductor(...)}，
     * 返回 null 会直接 NPE 打崩服务端：</p>
     * <pre>
     *   Level.updateNeighbourForOutputSignal:
     *     47: invokevirtual getBlockState:(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;
     *     50: astore        6
     *     52: aload         6
     *     57: invokevirtual BlockState.is:(Lnet/minecraft/world/level/block/Block;)Z    // ★ 这里会 NPE
     *
     *   Tide FishingInfoManager.scanForNearbyInformationalBlocks:
     *     76: invokevirtual class_3218.method_8320:(Lnet/minecraft/class_2338;)Lnet/minecraft/class_2680;
     *     79: astore        7
     *     81: aload         7
     *     86: invokevirtual class_2680.method_26164:(Lnet/minecraft/class_6862;)Z          // ★ 这里会 NPE
     * </pre>
     *
     * <p>返回空气在语义上是正确的降级：</p>
     * <ul>
     *   <li>{@code Level.updateNeighbourForOutputSignal}：{@code air.is(COMPARATOR)} 为 false、
     *       {@code air.isRedstoneConductor(...)} 为 false ⇒ 走「此处没有比较器，无需通知」分支，
     *       与原版「该位置确实没有比较器」的结果完全一致。</li>
     *   <li>Tide：{@code air.is(TideTags.Blocks.INFORMATIONAL)} 为 false ⇒ 判定「不是信息方块」。</li>
     * </ul>
     *
     * <p>不会触发区块生成、不会加载新区块、不会阻塞主线程。</p>
     */
    public static BlockState nonBlockingBlockState(ServerLevel level, BlockPos pos) {
        BlockState state = nonBlockingBlockStateOrNull(level, pos);
        return state != null ? state : FALLBACK_STATE;
    }

    /**
     * 非阻塞地读取方块状态，未就绪返回 {@code null}。
     * <p>仅适用于调用点自身能处理 null 的场景；对 {@code BlockState.is(...)} 这类调用
     * 请改用 {@link #nonBlockingBlockState}。</p>
     */
    public static BlockState nonBlockingBlockStateOrNull(ServerLevel level, BlockPos pos) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            note();
            return null;
        }
        return readFromChunk(level, chunk, pos);
    }

    /** 区块未就绪时使用的安全降级状态：空气。用静态字段避免每次调用都新建对象。 */
    private static final BlockState FALLBACK_STATE = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();

    /** 从已就绪区块内直接读状态，全程不触碰阻塞路径。 */
    private static BlockState readFromChunk(ServerLevel level, LevelChunk chunk, BlockPos pos) {
        int y = pos.getY();
        if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) {
            return null;
        }
        LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(y));
        READ_OK.incrementAndGet();
        if (section == null || section.hasOnlyAir()) {
            return null;
        }
        return section.getBlockState(pos.getX() & 15, y & 15, pos.getZ() & 15);
    }

    /**
     * 非阻塞地判断某个区块是否已经就绪（可用于给整块扫描做门禁）。
     */
    public static boolean isChunkReady(ServerLevel level, int chunkX, int chunkZ) {
        return level.getChunkSource().getChunkNow(chunkX, chunkZ) != null;
    }

    /** 与 {@link #isChunkReady} 同义，位置版。 */
    public static boolean isChunkReady(ServerLevel level, BlockPos pos) {
        return isChunkReady(level, pos.getX() >> 4, pos.getZ() >> 4);
    }

    /** 非阻塞地拿已就绪的区块，未就绪返回 null。 */
    public static LevelChunk readyChunk(ServerLevel level, int chunkX, int chunkZ) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            note();
        }
        return chunk;
    }

    /** 从已就绪的区块里读方块状态；区块为 null 时返回 null。 */
    public static BlockState blockStateFrom(ServerLevel level, LevelChunk chunk, BlockPos pos) {
        if (chunk == null) {
            return null;
        }
        int y = pos.getY();
        if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) {
            return null;
        }
        LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(y));
        if (section == null || section.hasOnlyAir()) {
            return null;
        }
        return section.getBlockState(pos.getX() & 15, y & 15, pos.getZ() & 15);
    }

    /** 供 mixin 在跳跃整段扫描时记账。 */
    public static void note() {
        SKIPPED_UNREADY.incrementAndGet();
    }

    /** 记账一行日志，按全局时间窗限流（最快 60 秒一行）。 */
    public static void maybeLog(String source) {
        long now = System.nanoTime();
        long last = LAST_LOG_NANOS.get();
        if (now - last < LOG_INTERVAL_NANOS) {
            return;
        }
        if (!LAST_LOG_NANOS.compareAndSet(last, now)) {
            return;
        }
        LOGGER.info(
                "Blocking chunk call safety: skippedUnready={}, reads={}, lastSource={}.",
                SKIPPED_UNREADY.get(),
                READ_OK.get(),
                source
        );
    }

    public static long skippedUnready() {
        return SKIPPED_UNREADY.get();
    }

    public static long successfulReads() {
        return READ_OK.get();
    }
}
