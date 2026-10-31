package local.plaincraftblockingchunksafety.mixin;

import local.plaincraftblockingchunksafety.NonBlockingChunkAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 方块实体「邻居输出信号通知」的非阻塞化 —— 本组修复中占比最大的一处（8/12 帧）。
 *
 * <p><b>真机证据</b>（2026-09-19 06:42）：
 * <pre>
 *   ServerChunkCache.getChunkBlocking
 *     → Level.getChunk(int,int)              ← 阻塞
 *       → Level.getBlockState(BlockPos)      ← ★ 要替换的调用
 *         → Level.updateNeighbourForOutputSignal(BlockPos, Block)
 *           → BlockEntity.setChanged(Level, BlockPos, BlockState)   (class_2586.method_31663)
 *             → BlockEntity.setChanged()                            (class_2586.method_5431)
 *               → BaseContainerBlockEntity.setChanged()             (class_2624.method_5431)
 *                 → Container.setItem()                             (class_2624.method_5447)
 *                   → LootTable.fill() / RandomizableContainer.unpackLootTable()
 * </pre>
 *
 * <p><b>放大链</b>：{@code fabric-transfer-api-v1} 用
 * {@code wrapOperation$fgp000$fabric-transfer-api-v1$fabric_redirectMarkDirty} 包了
 * {@code BaseContainerBlockEntity.setChanged}，使得**任何容器内容变更**
 * （打开战利品箱、漏斗传输、随机容器首次解锁）都会走到
 * {@code updateNeighbourForOutputSignal} —— 而它为了通知红石比较器，
 * 会对容器周围的邻居方块调 {@code Level.getBlockState}，其中就包括**相邻区块**的位置。</p>
 *
 * <p>原版路径下这个区块必然已加载（同步生成，毫秒级）。C2ME 把生成异步化后，
 * 这个窗口被拉长到秒级 ⇒ 主线程 parkNanos 死等。</p>
 *
 * <p><b>修法</b>：把 {@code Level.getBlockState} 换成非阻塞读取。邻居区块未就绪时返回
 * {@code null}，让 {@code updateNeighbourForOutputSignal} 跳过这一次红石通知
 * —— 后果仅是「比较器输出延迟到该区块就绪后由其他事件刷新」，
 * 而比较器本身也会在区块加载完成时重新求值，不会永久错值。</p>
 *
 * <p><b>为什么要单独一个 mixin 类</b>：原方法在 {@code Level} 上，
 * 会同时影响客户端与服务端。这里用 {@code Level} 作为 owner 精确匹配
 * <b>只出现在 {@code updateNeighbourForOutputSignal} 内部</b>的那次调用，
 * 因此作用域被限制在「容器变更通知邻居」这一条路径上，不波及其他方块读取。</p>
 */
@Mixin(Level.class)
public abstract class BlockEntityNeighbourSignalMixin {

    /**
     * 目标方法：{@code Level.updateNeighbourForOutputSignal(BlockPos, Block)}
     * （实证映射：{@code class_1937.method_8455(Lclass_2338;Lclass_2248;)V}）。
     *
     * <p>其中的 {@code class_1937.method_8320(Lclass_2338;)Lclass_2680;}
     * 就是要替换的阻塞调用。</p>
     */
    @Redirect(
            method = "updateNeighbourForOutputSignal",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"
            )
    )
    private BlockState plaincraft$nonBlockingNeighbourProbe(Level level, BlockPos pos) {
        // 只有服务端才有 C2ME 的异步生成窗口，且只有 ServerLevel 才拿得到 getChunkNow。
        if (level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            BlockState state = NonBlockingChunkAccess.nonBlockingBlockState(serverLevel, pos);
            NonBlockingChunkAccess.maybeLog("block-entity-neighbour");
            return state;
        }
        return level.getBlockState(pos);
    }
}
