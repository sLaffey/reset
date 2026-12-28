# World Reset 架构设计说明

本文档面向项目维护者与开发者，介绍 `reset` 模组的运行形态、目录结构、核心模块职责、关键机制以及事件与 Mixin 列表。

## 运行形态

- **服务端主导**：所有重置逻辑、计时控制、玩家迁移与命令处理均在服务端执行，不依赖客户端模组代码。
- **原版客户端直连**：客户端只需正常接收原版协议数据包（如 `ClientboundRespawnPacket`、位置同步、默认出生点、难度、经验与快捷栏上方消息）即可完成世界重置后的画面刷新。
- **环境兼容**：同时支持单人集成服务器与多人专用服务器（`fabric.mod.json` 中 `environment` 为 `*`，仅注册服务端通用入口 `main`）。

## 目录结构

```text
src/
├── main/
│   ├── java/dev/laffey/reset/
│   │   ├── ResetMod.java              # 模组入口与初始化注册
│   │   ├── ResetConfig.java           # 配置文件读取、校验、原子写入与损坏备份
│   │   ├── ResetCommand.java          # /reset 命令树注册与处理
│   │   ├── ResetManager.java          # 定期重置计时、倒计时提示与重置调度
│   │   ├── ResetWorldState.java       # 存档级 SavedData 持久化状态
│   │   ├── NextWorldPrecomputer.java  # 后台预计算下一次重置所需的生成参数与候选出生点
│   │   ├── WorldResetService.java     # 维度卸载、数据清理与新世界重建流程
│   │   ├── PlayerResetHelper.java     # 在线玩家两阶段分离/重生与离线玩家登录迁移
│   │   └── mixin/
│   │       ├── MinecraftServerAccessor.java
│   │       ├── PlayerListAccessor.java
│   │       ├── PlayerChunkSenderAccessor.java
│   │       ├── ServerGamePacketListenerImplAccessor.java
│   │       ├── ServerCommonPacketListenerImplAccessor.java
│   │       ├── ServerChunkCacheMixin.java
│   │       ├── PersistentEntitySectionManagerMixin.java
│   │       ├── SavedDataStorageMixin.java
│   │       └── ChunkMapMixin.java
│   └── resources/
│       ├── fabric.mod.json
│       └── reset.mixins.json
└── gametest/
    ├── java/dev/laffey/reset/gametest/
    │   └── ResetGameTests.java        # 自动化 GameTest 测试集
    └── resources/
        └── fabric.mod.json
scripts/
└── verify-server.sh                   # 专用服务器双轮验收脚本
```

## 核心模块职责

| 模块 | 主要职责 |
| --- | --- |
| `ResetMod` | 定义模组 ID（`reset`）、日志器与命名空间辅助方法，在 `onInitialize()` 中依次加载配置、注册命令、生命周期与 Tick 监听、玩家加入事件 |
| `ResetConfig` | 管理 `config/reset.json` 的不可变快照；提供严格类型校验、取值范围限制、临时文件原子替换写入、损坏文件备份（`config/reset.json.broken`）以及运行时更新/还原接口 |
| `ResetCommand` | 使用 Brigadier 注册需要 `LEVEL_GAMEMASTERS` 权限的 `/reset` 子命令树，协调配置修改与计时器同步 |
| `ResetManager` | 维护待执行重置队列、重入保护标记与单调时钟计时；在服务端每个 Tick 结束时驱动手动重置或定期重置，并向在线玩家发送快捷栏上方倒计时提示 |
| `ResetWorldState` | 继承 `SavedData`，通过 Codec 持久化当前世界代数（`generation`）、最近一次重置的 `keepInventory` 标记、剩余毫秒数（`remainingMillis`）以及各玩家 UUID 对应的代数映射 |
| `NextWorldPrecomputer` | 在低优先级后台守护线程（`reset-precompute`）上预先计算下一次重置新种子对应的各维度 `RandomState`、`ChunkGeneratorStructureState` 与主世界候选干燥出生点，供重置时一次消费；支持服务端启动时调度、停止时取消以及超时同步回退 |
| `WorldResetService` | 编排完整的 15 步世界重置流程，负责消费预计算结果、跳过旧维度存盘并卸载删除旧数据、复用预计算参数重建维度、仅加载并校准唯一出生点区块、轻量保存元数据并启动下一次后台预计算 |
| `PlayerResetHelper` | 负责在世界重置期间以两阶段协议分离并重建在线玩家实例，以及在玩家加入服务器时对过期代数的离线玩家执行迁移 |

## 核心机制

### 1. 世界重置流程（`WorldResetService.resetWorld`）

重置操作始终在 `END_SERVER_TICK` 回调中执行，避免在命令执行栈或实体 Tick 中途销毁维度。完整流程分为 15 个步骤：

1. **消费预计算结果**：调用 `NextWorldPrecomputer.consumeIfValid(oldSeed)` 尝试获取后台预计算结果（最多等待 `1500ms`）；若无可用结果或已超时，则回退调用 `computeSynchronously` 同步计算。
2. **确定新种子**：优先使用预计算结果中的新种子；若预计算失败则调用 `nextDistinctSeed(oldSeed)` 生成与当前世界不同的新种子。
3. **登记离线玩家 UUID**：扫描世界目录的 `players/data/*.dat`，将尚未记录代数的玩家 UUID 登记为重置前的当前代数，确保其后续重新进入服务器时会被识别为过期代数。
4. **阶段 1 分离在线玩家**：调用 `PlayerResetHelper.detachOnlinePlayers`，让玩家立即进入标准 `Loading terrain` 加载界面并刷新网络通道，同时分离玩家并记录快照。
5. **跳过旧维度存盘并关闭**：将线程局部标记 `DISCARDING_OLD_LEVELS` 设为 `true`，依次触发 `ServerLevelEvents.UNLOAD`、停用区块票据并关闭旧的 `ServerLevel`（由 Mixin 跳过旧区块、旧实体与维度 `SavedData` 的写入保存），最后清空 `MinecraftServer.levels` 映射。
6. **清理旧世界数据**：仅删除严格位于 `<world>/dimensions/` 目录下的旧维度目录，避免越界删除其他世界文件或 `players/`。
7. **替换世界生成配置**：使用新种子构建新的 `WorldOptions` 与 `WorldGenSettings`，更新服务端字段并写入 `SavedDataStorage`（`saveAndJoin()`）。
8. **重置主世界基础状态**：将主世界 `gameTime` 归零；若存在预计算结果，则先写入候选出生点并将 `initialized` 设为 `true`，否则将 `initialized` 设为 `false`。
9. **复用预计算参数重建维度**：将当前预计算结果放入线程局部 `ACTIVE_PRECOMPUTED`，依次调用 `createLevels`、`forceDifficulty`、`prepareLevels` 与 `updateEffectiveRespawnData`；`ChunkMapMixin` 在构建各维度 `ChunkMap` 时直接复用对应的 `RandomState` 与 `ChunkGeneratorStructureState`。
10. **仅加载并校准唯一出生点区块**：调用 `newOverworld.getChunk(...)` 仅加载候选出生点所在区块，依据 `MOTION_BLOCKING` 高度图与安全站立条件修正最终出生点坐标，更新主世界出生点并再次调用 `updateEffectiveRespawnData`。
11. **重置天气与世界时钟**：清除风雨雷暴状态，并将注册表中全部 `WORLD_CLOCK` 的累计 Tick 归零、取消暂停、恢复速率为 `1.0f`。
12. **更新持久化重置状态**：调用 `ResetWorldState.recordReset`，递增世界代数，记录本次 `keepInventory` 选项并重新设置定期重置剩余时间。
13. **阶段 2 重建在线玩家**：调用 `PlayerResetHelper.respawnOnlinePlayers`，将分离的玩家重新创建在新主世界出生点，立即下发出生点区块批次并刷新连接心跳状态。
14. **轻量保存元数据**：依次调用 `storageSource.saveDataTag(...)`、`server.getDataStorage().saveAndJoin()` 与 `server.getPlayerList().saveAll()`，避免执行全量区块区域压缩保存。
15. **启动下一次后台预计算**：调用 `NextWorldPrecomputer.schedulePrecompute(server, newSeed)`，在后台为下一次重置预先计算参数与候选出生点。

### 2. 在线玩家重生与维度刷新（两阶段协议）

在线玩家迁移拆分为两个阶段，缩短玩家停留在旧画面的等待时间，并保证客户端在重置完成后立即看到新出生点区块：

- **阶段 1（`detachOnlinePlayers`）**：
  - 让玩家解除骑乘状态、离开床铺、关闭非背包容器、清空末影珍珠；若启用 `keepInventory` 则深拷贝主背包、末影箱、选中槽位与经验数据，否则直接清空。
  - **立即进入加载界面**：向客户端发送 `ClientboundRespawnPacket` 并调用 `flushChannel()` 刷新网络通道，使客户端在服务端销毁旧维度前就进入标准的 `Loading terrain` 界面并丢弃旧世界缓存区块。
    - 同维度玩家（重置前位于主世界）：依次发送非主世界中转维度、`Level.OVERWORLD`、再次 `Level.OVERWORLD` 共 **3** 个重生包（末尾同维度重生包使原版客户端切换到 `Reason.OTHER` 的 `Loading terrain` 画面）。
    - 跨维度玩家（重置前位于非主世界维度）：依次发送 `Level.OVERWORLD`、再次 `Level.OVERWORLD` 共 **2** 个重生包。
  - 清空 `PlayerChunkSender` 中待发送区块并将 `unacknowledgedBatches` 归零，随后从旧维度移除玩家并移出 `PlayerList`。
- **阶段 2（`respawnOnlinePlayers`）**：
  - **不再重复发送 `ClientboundRespawnPacket`**，避免客户端再次重建世界或闪烁。
  - 为每个分离的玩家创建新的 `ServerPlayer` 实例，保留原有网络连接、实体 ID、游戏模式与主手设置，并重新绑定 `connection.player`；清除个人重生点、`wonGame` 设为 `false`、清空末影珍珠、恢复生命值/饥饿值/饱和度/氧气值并清除药水效果；按 `keepInventory` 还原或清空物品栏与经验。
  - 清空发送器、调用 `restartClientLoadTimerAfterRespawn()`，将区块追踪视图重置为空（`ChunkTrackingView.EMPTY`），依次同步传送位置、默认出生点、难度、经验、能力、药水效果、玩家列表信息与背包界面，再将玩家加入新主世界与 `PlayerList`。
  - **立即下发出生点区块与刷新心跳**：直接通过 `ClientboundChunkBatchStartPacket`、`ClientboundLevelChunkWithLightPacket`、`ClientboundChunkBatchFinishedPacket(1)` 下发已加载的出生点区块（从 `pendingChunks` 中移除该区块并使 `unacknowledgedBatches` 加 `1`），随后重置 `keepAliveTime` 为当前时间、`keepAlivePending` 设为 `false` 并调用 `flushChannel()`。

### 3. 离线玩家登录迁移

玩家触发 `ServerPlayConnectionEvents.JOIN` 时，`PlayerResetHelper.migratePlayerIfOutdated` 会根据 `ResetWorldState` 判断处理策略：

- **当前世界代数为 `0`**：尚未发生过重置，仅记录玩家代数为 `0`，不作修改。
- **玩家无历史代数记录**：属于重置后首次加入的新玩家，直接登记为当前代数，不清空物品栏与经验。
- **玩家代数小于当前世界代数**：属于重置前加入过但重置时离线的玩家，执行迁移：
  - 关闭容器并解除骑乘状态、离开床铺，清空个人重生点、`wonGame` 与末影珍珠，恢复生命/饥饿/饱和度/氧气并清除药水效果；
  - 若 `lastResetKeepInventory` 为 `false`，清空主背包、末影箱与经验；
  - 将玩家传送至新主世界出生点，重新同步经验、状态效果、玩家列表与背包界面；
  - 更新玩家代数为当前世界代数并发送系统提示消息。
- **玩家代数等于或大于当前世界代数**：已是最新世界状态，跳过迁移。

### 4. 定期重置计时与倒计时提示

- **计时来源**：使用 `System.nanoTime()` 计算相邻 Tick 的时间差。若单次时间差超过 `2000ms`（例如服务器卡顿或暂停），会被限制为 `50ms`，避免恢复后一次性扣除大量时间。
- **无在线玩家时暂停**：当 `pauseWhenEmpty` 为 `true` 且在线玩家列表为空时，仅刷新基准时间而不扣减剩余时间。
- **周期变更**：通过 `/reset interval` 调整周期时，若定期重置已开启，会按新周期重新计算剩余时间。
- **周期性持久化**：每隔 `5` 秒以及服务端触发 `SERVER_STOPPING` 时，将 `ResetWorldState` 标记为待保存，确保重启后能接续剩余时间。
- **倒计时展示**：当 `periodicResetEnabled` 与 `countdownEnabled` 同时为 `true`，且剩余秒数不超过 `countdownDisplayThresholdSeconds`（或阈值为 `0`）时，通过 `ServerPlayer.sendOverlayMessage` 在快捷栏上方显示倒计时文本。剩余时间小于等于 `10` 秒时使用红色（`ChatFormatting.RED`），大于 `10` 秒时使用金色（`ChatFormatting.GOLD`）；关闭或离开阈值范围时发送空消息清除提示。

### 5. 配置与存档状态持久化

- **`ResetConfig`**：内存中的 `data` 引用使用 `volatile` 修饰，每次更新都基于旧快照复制并校验后再替换引用，保证读取方看到一致快照。写入时先写到 `config/reset.json.tmp`，再尝试通过 `ATOMIC_MOVE` 覆盖 `config/reset.json`（不支持原子移动时退回普通替换移动）。
- **`ResetWorldState`**：通过 `SavedDataType<ResetWorldState>`（标识 `reset:state`）保存在世界 `SavedDataStorage` 中，使用 `RecordCodecBuilder` 序列化 `generation`、`lastResetKeepInventory`、`remainingMillis` 和 `playerGenerations`。

## 事件与 Mixin 清单

### Fabric 事件

| 事件 | 注册位置 | 用途 |
| --- | --- | --- |
| `CommandRegistrationCallback.EVENT` | `ResetCommand` | 注册 `/reset` 命令树 |
| `ServerLifecycleEvents.SERVER_STARTING` | `ResetManager` | 重置内存中的计时与调度状态 |
| `ServerLifecycleEvents.SERVER_STARTED` | `ResetManager` | 启动下一次世界重置的后台预计算（`NextWorldPrecomputer.onServerStarted`） |
| `ServerLifecycleEvents.SERVER_STOPPING` | `ResetManager` | 取消后台预计算并在启用定期重置时将剩余时间标记为待保存 |
| `ServerLifecycleEvents.SERVER_STOPPED` | `ResetManager` | 清理并取消后台预计算任务与缓存 |
| `ServerTickEvents.END_SERVER_TICK` | `ResetManager` | 执行待处理重置、推进定期倒计时并刷新提示消息 |
| `ServerPlayConnectionEvents.JOIN` | `PlayerResetHelper` | 检测并迁移离线期间经历过重置的玩家 |
| `ServerLevelEvents.UNLOAD` | `WorldResetService` | 在关闭旧维度前通知其他监听器维度即将卸载 |

### Mixin 列表（`reset.mixins.json`）

共包含 **9** 个 Mixin：

| Mixin | 目标类 | 访问成员与用途 |
| --- | --- | --- |
| `MinecraftServerAccessor` | `MinecraftServer` | 读写 `levels`、`worldGenSettings`、`storageSource`，调用 `createLevels`、`forceDifficulty`、`prepareLevels`、`updateEffectiveRespawnData` |
| `PlayerListAccessor` | `PlayerList` | 访问 `players` 与 `playersByUUID`，在重置期间原地替换玩家集合 |
| `PlayerChunkSenderAccessor` | `PlayerChunkSender` | 访问 `pendingChunks` 与读写 `unacknowledgedBatches`，清理旧维度待发送区块并在阶段 2 更新出生点区块批次计数 |
| `ServerGamePacketListenerImplAccessor` | `ServerGamePacketListenerImpl` | 调用 `restartClientLoadTimerAfterRespawn`，重置客户端重生加载计时器 |
| `ServerCommonPacketListenerImplAccessor` | `ServerCommonPacketListenerImpl` | 访问底层 `connection` 并写入 `keepAliveTime`、`keepAlivePending`，用于立即刷新网络通道与重置连接心跳状态 |
| `ServerChunkCacheMixin` | `ServerChunkCache` | 拦截 `close()` 中的 `save(boolean)`，在丢弃旧维度时跳过旧区块写入保存 |
| `PersistentEntitySectionManagerMixin` | `PersistentEntitySectionManager` | 拦截 `close()` 中的 `saveAll()`，在丢弃旧维度时跳过旧实体保存 |
| `SavedDataStorageMixin` | `SavedDataStorage` | 拦截 `close()` 中的 `saveAndJoin()`，在丢弃旧维度时跳过维度 `SavedData` 写入保存 |
| `ChunkMapMixin` | `ChunkMap` | 拦截构造方法中的 `RandomState.createForGenerator` 与 `ChunkGenerator.createState`，在重置期间直接复用预计算实例 |
