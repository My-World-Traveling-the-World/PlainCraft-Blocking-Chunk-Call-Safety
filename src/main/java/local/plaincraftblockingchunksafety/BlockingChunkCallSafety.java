package local.plaincraftblockingchunksafety;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 服务端阻塞式区块读取的统一治理。
 *
 * <p>修复三处真机日志实证的阻塞源（2026-09-19 06:42，地面跑图，12/18 帧服务端栈顶为
 * {@code getChunkBlocking}）：</p>
 * <ol>
 *   <li><b>Tide 潮汐</b>：每 20 tick 扫玩家周围 13×9×13 个方块，全走阻塞的
 *       {@code ServerLevel.getBlockState}。</li>
 *   <li><b>Lithium</b>：实体移动碰撞扫描 {@code ChunkAwareBlockCollisionSweeper.nextSection}
 *       用 {@code Level.getChunk} 阻塞取区块。</li>
 *   <li><b>方块实体邻居通知</b>：{@code BlockEntity.setChanged} →
 *       {@code Level.updateNeighbourForOutputSignal} → {@code Level.getBlockState} → 阻塞。
 *       被 fabric-transfer-api-v1 的 {@code redirectMarkDirty} 挂钩放大。</li>
 * </ol>
 */
public final class BlockingChunkCallSafety implements ModInitializer {

    private static final Logger LOGGER = LoggerFactory.getLogger("PlainCraft Blocking Chunk Call Safety");
    private static final int REPORT_INTERVAL_TICKS = 1200;
    private static int ticks;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> ticks = 0);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks < REPORT_INTERVAL_TICKS) {
                return;
            }
            ticks = 0;
            LOGGER.info(
                    "Blocking chunk call safety report: skippedUnreadyChunkReads={}, successfulReads={}.",
                    NonBlockingChunkAccess.skippedUnready(),
                    NonBlockingChunkAccess.successfulReads()
            );
        });
        LOGGER.info("Blocking chunk call safety active: Tide proximity scan, Lithium collision sweep, and block entity neighbour signal are now non-blocking.");
    }
}
