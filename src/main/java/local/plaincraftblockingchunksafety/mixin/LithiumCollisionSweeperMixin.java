package local.plaincraftblockingchunksafety.mixin;

import local.plaincraftblockingchunksafety.NonBlockingChunkAccess;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Lithium 实体碰撞扫描的非阻塞化。
 *
 * <p><b>真机证据</b>（2026-09-19 06:42，18 帧采样中占 2 帧）：
 * <pre>
 *   ServerChunkCache.getChunkBlocking
 *     → ServerChunkCache.getChunk
 *       → Level.getChunk(int,int,ChunkStatus,boolean)         ← ★ 要替换的调用
 *         → ChunkAwareBlockCollisionSweeper.nextSection(ChunkAwareBlockCollisionSweeper.java:159)
 *           → ChunkAwareBlockCollisionSweeper.computeNext
 *             → LazyList → Entity.collide → 实体移动
 * </pre>
 *
 * <p>Lithium 为了加速实体碰撞，把「可能要碰撞的区块」延迟成一个 LazyList，
 * 在真正需要时才取区块。取区块时用了会阻塞的
 * {@code Level.getChunk(cx, cz, ChunkStatus.FULL, true)}，最后一个参数
 * {@code requireChunk=true} 意味着「必须加载」—— 于是玩家跑图冲到新区块边界时，
 * 主线程就在这里等 C2ME 生成完。</p>
 *
 * <p><b>修法</b>：把 {@code requireChunk=true} 改成 {@code false}，
 * 未就绪时返回 {@code null}（Lithium 自己的 {@code nextSection} 已能处理 null，
 * 原版 {@code Level.getChunk} 在 {@code requireChunk=false} 且未就绪时就是返回 null 的约定）。</p>
 *
 * <p>这个 redirect 不需要额外 null 兜底 —— {@code getChunk(..., false)} 的返回值语义
 * 与原方法完全一致，只是不再强制阻塞等待。</p>
 */
@Mixin(targets = "net.caffeinemc.mods.lithium.common.entity.movement.ChunkAwareBlockCollisionSweeper", remap = false)
public abstract class LithiumCollisionSweeperMixin {

    /**
     * 目标方法字节码（实证）：
     * <pre>
     *   invokevirtual class_1937.method_8402:(IILnet/minecraft/class_2806;Z)Lnet/minecraft/class_2791;
     * </pre>
     * 即 {@code Level.getChunk(int, int, ChunkStatus, boolean)}。
     * 这里把第 4 个参数（{@code requireChunk}）强制改为 {@code false}，
     * 其余参数原样透传，返回值语义与原版 {@code requireChunk=false} 路径一致。
     */
    @Redirect(
            method = "nextSection",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"
            ),
            remap = false
    )
    private ChunkAccess plaincraft$nonRequiringChunk(
            Level level,
            int chunkX,
            int chunkZ,
            ChunkStatus status,
            boolean requireChunk
    ) {
        // ★ 关键：强制 requireChunk = false，未就绪时原版会直接返回 null 而不是阻塞生成。
        ChunkAccess chunk = level.getChunk(chunkX, chunkZ, status, false);
        if (chunk == null) {
            NonBlockingChunkAccess.note();
        }
        NonBlockingChunkAccess.maybeLog("lithium-collision");
        return chunk;
    }
}
