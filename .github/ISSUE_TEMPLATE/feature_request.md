---
name: 功能建议 (Feature Request)
about: 建议新增其他模组的阻塞区块读取拦截点或调整监控统计
title: '[Feature] '
labels: enhancement
assignees: ''
---

## 需求背景
提供新的阻塞调用栈证据（例如 Spark 采样中出现新的 `getChunkBlocking` 调用链）。

## 建议方案
说明目标类、目标方法及未就绪时的安全降级返回值（`null` 或 `Blocks.AIR`）。

## 补充信息
附上相关线程栈与调用频次说明。
