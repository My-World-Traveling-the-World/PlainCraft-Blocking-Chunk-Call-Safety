package local.plaincraftblockingchunksafety.mixin;

import local.plaincraftblockingchunksafety.NonBlockingChunkAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Tide（潮汐）邻近方块扫描的非阻塞化。
 *
 * <p><b>真机证据</b>（2026-09-19 06:42，18 帧采样中占 3 帧）：
 * <pre>
 *   ServerChunkCache.getChunkBlocking
 *     → Level.getChunk(int,int) → Level.getBlockState
 *       → Tide FishingInfoManager.scanForNearbyInformationalBlocks(FishingInfoManager.java:127)
 *         → FishingInfoManager.addNearbyPlacedItems:105
 *           → FishingInfoManager.getActiveInformationalItems:82
 *             → FishingInfoManager.tick:39
 *               → TideEventHandler.endServerTick:29
 *                 → ServerTickEvents.onEndTick → MinecraftServer tick
 * </pre>
 *
 * <p><b>为什么这么糟</b>：Tide 的 {@code addNearbyPlacedItems} 每 20 tick（1 秒）执行一次，
 * 扫描范围 {@code radiusXZ=6, radiusY=3}，即
 * {@code 13 × 7 × 13 = 1183} 个方块，每个都调
 * {@code player.serverLevel().getBlockState(pos)}。玩家跑图进入未生成区域时，
 * 任意一个位置都可能落在未就绪区块上 ⇒ 主线程阻塞。</p>
 *
 * <p><b>修法</b>：把那次 {@code getBlockState} 换成
 * {@link NonBlockingChunkAccess#nonBlockingBlockState}。区块未就绪时返回<b>空气</b>，
 * 使紧随其后的 {@code state.is(TideTags.Blocks.INFORMATIONAL)} 判定为 false
 * —— 语义等价于「这个位置不是信息方块」，不会 NPE。</p>
 *
 * <p><b>为什么不能返回 null</b>：调用点字节码实证：
 * <pre>
 *   76: invokevirtual class_3218.method_8320:(Lnet/minecraft/class_2338;)Lnet/minecraft/class_2680;
 *   79: astore        7
 *   81: aload         7
 *   86: invokevirtual class_2680.method_26164:(Lnet/minecraft/class_6862;)Z   // ★ null 会 NPE
 * </pre></p>
 *
 * <p><b>语义代价</b>：玩家附近恰好有未生成区块时，该位置当月相日历/气象电台等
 * 信息方块可能 1 秒后才被识别（下一轮扫描补上）。不影响任何正常游玩体验。</p>
 */
@Mixin(targets = "com.li64.tide.data.informational.FishingInfoManager", remap = false)
public abstract class TideProximityScanMixin {

    /**
     * 把 {@code ServerLevel.getBlockState(BlockPos)} 换成非阻塞版本。
     *
     * <p>目标方法字节码（实证）：
     * <pre>
     *   70: aload_0
     *   71: invokevirtual class_3222.method_51469:()Lnet/minecraft/class_3218;   // player.serverLevel()
     *   74: aload 6                                                              // pos
     *   76: invokevirtual class_3218.method_8320:(Lclass_2338;)Lclass_2680;      // ★ 要替换的调用
     * </pre>
     * 所以 owner 是 {@code ServerLevel}（不是 {@code Level}）—— 正好自带 {@code getChunkNow}。</p>
     */
    @Redirect(
            method = "scanForNearbyInformationalBlocks",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"
            ),
            remap = false
    )
    private static BlockState plaincraft$nonBlockingScan(ServerLevel level, BlockPos pos) {
        BlockState state = NonBlockingChunkAccess.nonBlockingBlockState(level, pos);
        NonBlockingChunkAccess.maybeLog("tide");
        return state;
    }
}
