<div align="center">

# PlainCraft Blocking Chunk Call Safety

**面向 Minecraft 1.21.1 服务端主线程阻塞式区块读取（`getChunkBlocking`）的非阻塞化治理模组**

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-5D8731?style=flat-square)
![Loader](https://img.shields.io/badge/Loader-Fabric-DBD0B4?style=flat-square)
![Java](https://img.shields.io/badge/Java-21+-ED8B00?style=flat-square)
![Type](https://img.shields.io/badge/Type-Mixin-4A6FA5?style=flat-square)
![License](https://img.shields.io/badge/License-MIT-3DA639?style=flat-square)
[![GitHub Stars](https://img.shields.io/github/stars/My-World-Traveling-the-World/PlainCraft-Blocking-Chunk-Call-Safety?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Blocking-Chunk-Call-Safety/stargazers)
[![GitHub Issues](https://img.shields.io/github/issues/My-World-Traveling-the-World/PlainCraft-Blocking-Chunk-Call-Safety?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Blocking-Chunk-Call-Safety/issues)

</div>

---

## 简介

`plaincraft_blocking_chunk_call_safety`（`0.1.1-log-rate-limit`）用于消除 C2ME 异步区块生成环境下，服务端主线程在以下三个高频调用点上陷入 `ServerChunkCache.getChunkBlocking`（`parkNanos` 死等）导致的严重卡顿与 `Can't keep up!` 问题：

1. **方块实体邻居输出信号通知**（`Level.updateNeighbourForOutputSignal`）
2. **Tide（潮汐）邻近信息方块扫描**（`FishingInfoManager.scanForNearbyInformationalBlocks`）
3. **Lithium 实体碰撞区块扫描**（`ChunkAwareBlockCollisionSweeper.nextSection`）

---

## 工作原理

在 C2ME 将区块生成异步化后，「已加载但未就绪」的时间窗口由毫秒级延长至秒级。上述三处调用仍同步请求完整区块或方块状态，导致主线程被挂起等待区块就绪。

本模组通过 3 个 `@Redirect` Mixin（[`plaincraft-blocking-chunk-call-safety.mixins.json`](src/main/resources/plaincraft-blocking-chunk-call-safety.mixins.json)）将其改写为基于 `getChunkNow` / `requireChunk = false` 的非阻塞路径：

| Mixin 目标 | 拦截调用 | 非阻塞改造方式 | 语义降级影响 |
|---|---|---|---|
| `BlockEntityNeighbourSignalMixin`<br>(`Level.updateNeighbourForOutputSignal`) | `Level.getBlockState(BlockPos)` | 当 `level instanceof ServerLevel` 时改调 `NonBlockingChunkAccess.nonBlockingBlockState`，先经 `getChunkNow` 判就绪；未就绪时返回 `Blocks.AIR` | 跳过本次跨未就绪区块边界的红石比较器通知，区块加载完成后比较器会重新求值 |
| `TideProximityScanMixin`<br>(`com.li64.tide.data.informational.FishingInfoManager`) | `ServerLevel.getBlockState(BlockPos)` | 改调 `NonBlockingChunkAccess.nonBlockingBlockState`，未就绪时返回 `Blocks.AIR`（避免返回 `null` 触发 `BlockState.is(...)` 空指针） | 每 20 tick 扫描 13×7×13 范围时跳过未就绪区块，下一轮扫描自动补识别 |
| `LithiumCollisionSweeperMixin`<br>(`ChunkAwareBlockCollisionSweeper.nextSection`) | `Level.getChunk(cx, cz, status, requireChunk)` | 强制将第 4 个参数 `requireChunk` 设为 `false`，未就绪直接返回 `null`（Lithium 自身已处理 `null` 返回） | 不触发阻塞生成等待 |

```mermaid
flowchart LR
    A["服务端 Tick 区块/方块读取"] --> B{"调用来源"}
    B -- "BlockEntity / Tide" --> C["ServerChunkCache.getChunkNow(cx, cz)"]
    C -- "已就绪" --> D["直接从 LevelChunkSection 读取 BlockState"]
    C -- "未就绪 (null)" --> E["记账 skippedUnready 并返回 Blocks.AIR"]
    B -- "Lithium 碰撞扫描" --> F["Level.getChunk(..., requireChunk=false)"]
    F -- "已就绪" --> G["返回 ChunkAccess 正常碰撞"]
    F -- "未就绪" --> H["记账 skippedUnready 并返回 null"]
```

---

## 运行环境与依赖

依据 [`src/main/resources/fabric.mod.json`](src/main/resources/fabric.mod.json) 与 [`build.gradle`](build.gradle)：

| 项目 | 要求 | 说明 |
|---|---|---|
| **Minecraft** | `~1.21.1` | 源码使用 Mojang Official Mappings |
| **Fabric Loader** | `>=0.19.0` | 必填 |
| **Fabric API** | 运行期必需（构建期使用 `0.116.13+1.21.1`） | 主入口使用了 `ServerTickEvents` 与 `ServerLifecycleEvents` |
| **Java** | `>=21` | — |
| **目标模组（可选）** | `Tide`、`Lithium`、`C2ME` | Mixin `defaultRequire` 为 `0`，未安装 Tide 或 Lithium 时不会阻断启动 |

---

## 配置与日志监控

本模组**不使用**独立配置文件或 JVM `-D` 系统属性，内置两类低噪日志输出：

- **瞬时事件限流日志**（`NonBlockingChunkAccess.maybeLog`）：全局时间窗限流（最快每 **60 秒** 1 行），输出 `skippedUnready`、`reads` 与 `lastSource`。
- **周期汇总报告**（`BlockingChunkCallSafety`）：每 **1200 ticks**（约 60 秒）在服务端 Tick 结束时输出：
  `Blocking chunk call safety report: skippedUnreadyChunkReads=..., successfulReads=....`

---

## 构建

```powershell
.\gradlew.bat build
```

输出 JAR 位于 `build/libs/`。

---

## 已知限制

1. **未就绪边界的瞬时状态降级**：对于尚未进入就绪态的相邻区块，跨区块红石比较器更新或 Tide 周边信息方块检测会延后至区块就绪后刷新，不会永久错值。
2. **Fabric API 依赖声明差异**：`fabric.mod.json` 未将 `fabric-api` 写入 `depends`，但 `BlockingChunkCallSafety` 初始化类使用了 Fabric API 生命周期事件，实际运行环境中需保留 Fabric API。
3. **跨模组 Mixin 签名耦合**：`TideProximityScanMixin` 与 `LithiumCollisionSweeperMixin` 使用 `remap = false` 指向第三方模组方法名（`scanForNearbyInformationalBlocks`、`nextSection`），目标模组大版本变动时需复核签名。

---

## 许可证

`MIT`（声明于 [`src/main/resources/fabric.mod.json`](src/main/resources/fabric.mod.json)）。
---

## 🧩 云游四海生态

本项目属于 **[云游四海（PlainCraft）](https://github.com/My-World-Traveling-the-World)** Minecraft 1.21.1 Fabric 开源模组生态：

- 🌏 **[云游四海组织主页](https://github.com/My-World-Traveling-the-World)** — 全生态 44 个公开模组/组件索引与世界生成架构总览
- 🔌 **[PlainCraft-Worldgen-API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API)** — 公共世界生成与负载协同前置契约（`roadweaver_api`）
- 🌊 **[Streams-Reflowing](https://github.com/My-World-Traveling-the-World/Streams-Reflowing)** → 🏯 **[PlainCraft-Great-Wall](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall)** → 🛤️ **[Roadweaver-Remastered](https://github.com/My-World-Traveling-the-World/Roadweaver-Remastered)** — 主世界严格串行生成核心三部曲
