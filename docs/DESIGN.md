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
│   │   ├── WorldResetService.java     # 维度卸载、数据清理与新世界重建流程
│   │   ├── PlayerResetHelper.java     # 在线玩家分离/重生与离线玩家登录迁移
│   │   └── mixin/
│   │       ├── MinecraftServerAccessor.java
│   │       ├── PlayerListAccessor.java
│   │       ├── PlayerChunkSenderAccessor.java
│   │       └── ServerGamePacketListenerImplAccessor.java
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
| `WorldResetService` | 编排完整的 12 步世界重置流程，负责生成新种子、卸载并关闭旧维度、删除旧维度磁盘数据、替换 `WorldGenSettings`、重建维度与保存数据 |
| `PlayerResetHelper` | 负责在世界重置期间分离并重建在线玩家实例，以及在玩家加入服务器时对过期代数的离线玩家执行迁移 |

## 核心机制

### 1. 世界重置流程（`WorldResetService.resetWorld`）

重置操作始终在 `END_SERVER_TICK` 回调中执行，避免在命令执行栈或实体 Tick 中途销毁维度。完整流程分为 12 个步骤：

1. **生成新种子**：调用 `WorldOptions.randomSeed()`，确保新种子与当前世界种子不同。
2. **登记离线玩家 UUID**：扫描世界目录的 `players/data/*.dat`，将尚未记录代数的玩家 UUID 登记为重置前的当前代数，确保其后续重新进入服务器时会被识别为过期代数。
3. **分离在线玩家**：调用 `PlayerResetHelper.detachOnlinePlayers`，让玩家解除骑乘状态、离开床铺、关闭非背包容器、清空末影珍珠；若启用 `keepInventory` 则深拷贝主背包、末影箱、选中槽位与经验数据，否则直接清空；随后清空区块发送器队列、从旧维度移除玩家并移出 `PlayerList`。
4. **卸载并关闭旧维度**：依次触发 `ServerLevelEvents.UNLOAD`、停用区块票据、循环排空 `chunkMap` 待处理任务（最多 `2000` 次）并关闭旧的 `ServerLevel`，最后清空 `MinecraftServer.levels` 映射。
5. **清理旧世界数据**：仅删除严格位于 `<world>/dimensions/` 目录下的旧维度目录，避免越界删除其他世界文件或 `players/`。
6. **替换世界生成配置**：使用新种子构建新的 `WorldOptions` 与 `WorldGenSettings`，更新服务端字段并写入 `SavedDataStorage`（`saveAndJoin()`）。
7. **重置主世界基础状态**：将主世界 `gameTime` 归零，并将 `initialized` 设为 `false`，使新世界重新初始化出生点与相关状态。
8. **重建维度**：依次调用 `createLevels`、`forceDifficulty`、`prepareLevels` 与 `updateEffectiveRespawnData`。
9. **重置天气与世界时钟**：清除风雨雷暴状态，并将注册表中全部 `WORLD_CLOCK` 的累计 Tick 归零、取消暂停、恢复速率为 `1.0f`。
10. **更新持久化重置状态**：调用 `ResetWorldState.recordReset`，递增世界代数，记录本次 `keepInventory` 选项并重新设置定期重置剩余时间。
11. **在新主世界重建在线玩家**：调用 `PlayerResetHelper.respawnOnlinePlayers`，将分离的玩家重新创建在新主世界出生点并同步状态。
12. **写入磁盘**：调用 `server.saveEverything(true, false, false)` 保存世界与状态数据。

### 2. 在线玩家重生与维度刷新

`PlayerResetHelper.respawnOnlinePlayers` 为每个分离的玩家创建新的 `ServerPlayer` 实例，保留原有网络连接、实体 ID、游戏模式与主手设置，并重新绑定 `connection.player`：

- **同维度刷新**：如果玩家重置前已在主世界，服务端会先选择另一个可用维度（如 `minecraft:the_nether` 或 `minecraft:the_end`）发送一次中转 `ClientboundRespawnPacket`，再发送目标为新主世界的 `ClientboundRespawnPacket`，促使原版客户端彻底丢弃旧世界缓存区块。
- **跨维度刷新**：如果玩家重置前处于非主世界维度，只需直接发送一次目标为新主世界的 `ClientboundRespawnPacket`。
- **发送器与状态同步**：清空 `PlayerChunkSender` 中的 `pendingChunks` 并将 `unacknowledgedBatches` 归零，调用 `restartClientLoadTimerAfterRespawn()`，将区块追踪视图重置为空（`ChunkTrackingView.EMPTY`），由新维度在加入玩家时自动下发出生点周围区块，并依次同步传送位置、默认出生点、难度、经验、能力、药水效果、玩家列表信息与背包界面。
- **状态重置与物品还原**：无论是否保留物品栏，个人重生点都会被清除、`wonGame` 设为 `false`、末影珍珠清空、生命值/饥饿值/饱和度/氧气值恢复满状态且药水效果清除。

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
| `ServerLifecycleEvents.SERVER_STOPPING` | `ResetManager` | 在启用定期重置时将剩余时间标记为待保存 |
| `ServerTickEvents.END_SERVER_TICK` | `ResetManager` | 执行待处理重置、推进定期倒计时并刷新提示消息 |
| `ServerPlayConnectionEvents.JOIN` | `PlayerResetHelper` | 检测并迁移离线期间经历过重置的玩家 |
| `ServerLevelEvents.UNLOAD` | `WorldResetService` | 在关闭旧维度前通知其他监听器维度即将卸载 |

### Mixin 列表（`reset.mixins.json`）

| Mixin 接口 | 目标类 | 访问成员与用途 |
| --- | --- | --- |
| `MinecraftServerAccessor` | `MinecraftServer` | 读写 `levels`、`worldGenSettings`、`storageSource`，调用 `createLevels`、`forceDifficulty`、`prepareLevels`、`updateEffectiveRespawnData` |
| `PlayerListAccessor` | `PlayerList` | 访问 `players` 与 `playersByUUID`，在重置期间原地替换玩家集合 |
| `PlayerChunkSenderAccessor` | `PlayerChunkSender` | 访问 `pendingChunks` 与读写 `unacknowledgedBatches`，清理旧维度待发送区块 |
| `ServerGamePacketListenerImplAccessor` | `ServerGamePacketListenerImpl` | 调用 `restartClientLoadTimerAfterRespawn`，重置客户端重生加载计时器 |
