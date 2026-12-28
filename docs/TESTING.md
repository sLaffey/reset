# World Reset 测试与验证说明

本文档面向贡献者与测试人员，介绍项目构建、自动化 GameTest 测试、专用服务器验收脚本以及手动联机检查步骤。

## 环境准备

- Java `25` 及以上（确保 `JAVA_HOME` 或系统 `PATH` 中的 `java` 为 Java 25+）
- 项目自带 Gradle Wrapper（`./gradlew`）
- 运行专用服务器验收脚本 `./scripts/verify-server.sh` 需要 Bash 环境及 `setsid` 命令

## 构建与自动化 GameTest

### 编译与打包

```bash
./gradlew compileJava
./gradlew build
```

### 运行 GameTest

```bash
./gradlew runGametest
```

自动化测试集位于 `src/gametest/java/dev/laffey/reset/gametest/ResetGameTests.java`，共包含 **19** 项自动化服务端测试用例：

| 模块 | 数量 | 测试用例 |
| --- | --- | --- |
| 配置持久化（`ResetConfig`） | 4 | `config_defaults`、`config_update_and_reload_roundtrip`、`config_broken_json_creates_backup_and_preserves_current`、`config_missing_fields_and_out_of_range_clamping` |
| 存档状态（`ResetWorldState`） | 3 | `world_state_codec_roundtrip`、`world_state_record_reset_increments_generation`、`world_state_mark_unknown_players_does_not_overwrite` |
| 计时与倒计时（`ResetManager`） | 4 | `timer_compute_tick_delta_millis`、`countdown_format`、`countdown_should_display`、`countdown_build_message_text_and_color` |
| 管理员命令（`ResetCommand`） | 1 | `commands_configure_status_timer_reload_and_reject_invalid` |
| 离线玩家迁移（`PlayerResetHelper`） | 3 | `offline_migration_new_player_keeps_inventory`、`offline_migration_outdated_player_wipes_when_keep_inventory_false`、`offline_migration_outdated_player_preserves_when_keep_inventory_true` |
| 在线玩家分离与重生（`PlayerResetHelper`） | 2 | `online_detach_and_respawn_same_dimension_wipe`、`online_detach_and_respawn_cross_dimension_keep_inventory` |
| 预计算与重置标记（`NextWorldPrecomputer` / `WorldResetService`） | 2 | `precomputer_computes_valid_world_and_consumes_once`、`world_reset_discarding_flag_defaults_false` |

> 说明：GameTest 覆盖配置读写、状态序列化、计时与倒计时逻辑、命令校验、离线迁移以及在线玩家分离/重生数据包流程，不会直接调用破坏性的全维度重建；完整世界重置流程由下方专用服务器验收脚本验证。

## 专用服务器验收脚本

在项目根目录执行：

```bash
./scripts/verify-server.sh
```

脚本会优先按以下顺序查找 Java 25+：

1. 环境变量 `RESET_JAVA_HOME`（可选；若设置但版本低于 Java 25，脚本会报错退出）
2. 环境变量 `JAVA_HOME`
3. 系统 `PATH` 中的 `java`

如需指定特定 JDK 25 安装目录，可按如下方式运行：

```bash
RESET_JAVA_HOME=<Java 25 目录> ./scripts/verify-server.sh
```

### 两轮验证流程

脚本会自动向 `run/eula.txt` 写入 `eula=true`，并将完整日志输出到 `build/verify-server.log`：

- **第一轮（全新世界与默认配置）**：
  1. 清理 `run/world`、`run/config/reset.json` 与 `run/config/reset.json.broken`，启动专用服务器。
  2. 执行 `/reset status`，确认初始 `generation=0` 并记录种子 `S0`。
  3. 执行 `/reset now`，等待 `World reset complete: generation=1,` 日志，再次查询 `/reset status` 确认 `generation=1` 且种子 `S1 != S0`。
  4. 配置 `keepInventory=true`、`pauseWhenEmpty=false`、`countdown=true`、`countdownThreshold=10`、`interval=10` 并开启 `periodic=true`。
  5. 等待定期自动重置触发并完成，确认 `generation=2`、`keepInventory=true` 且种子 `S2 != S1`。
  6. 在停止服务器前将间隔调回 `3600` 秒，避免第二轮启动期间再次触发重置，随后正常执行 `stop`。
- **第二轮（已有世界与配置重启）**：
  1. 保留 `run/world` 与 `run/config/reset.json` 再次启动服务器。
  2. 执行 `/reset status`，校验 `generation=2`、种子等于 `S2`，且全部配置项均完整保留。
  3. 正常执行 `stop` 并确保没有残留的 `KnotServer` 进程。

### 通过标准

- 两轮日志中均包含 `World Reset initialized`；
- 两轮日志中均未出现 Mixin 应用失败（`Mixin apply.*fail`）、`InjectionError` 或 `Encountered an unexpected exception`；
- 第一轮日志中包含后台预计算完成记录，并成功完成手动重置（`generation=1`）与定期自动重置（`generation=2`），每次种子均发生变化且日志记录重置耗时（`elapsedMs`）；
- 第二轮重启后 `generation=2`、种子及全部配置项与第一轮保存结果一致；
- 脚本退出码为 `0`，输出 `verify-server: PASS`，且无残留服务端进程。

## 手动验证建议

由于自动化测试和控制台脚本不包含真实客户端渲染过程，建议在发布前使用原版客户端进行一次手动检查：

1. **单人世界验证**：
   - 在单人集成服务器中执行 `/reset now false`，确认触发后立即进入标准 `Loading terrain` 加载界面，完成后玩家回到新主世界出生点、出生点区块立即加载且无旧区块残留画面、物品栏与经验已清空、生命值与饥饿值已恢复。
   - 携带物品与经验后执行 `/reset now true`，确认立即进入加载界面，完成后玩家位于新世界出生点且物品栏、末影箱、选中槽位与经验均完整保留。
2. **多人服务器与维度切换验证**：
   - 使用原版客户端连接专用服务器，分别在主世界与下界触发重置，确认客户端立即进入加载界面、完成后出生点区块立即加载、画面正常刷新且不断开连接。
   - 在倒计时阈值内观察快捷栏上方提示文案，确认大于 `10` 秒为金色、最后 `10` 秒为红色。
   - 让一名玩家在重置前离线、另一名玩家在线触发重置，随后让离线玩家重新进入服务器，确认其被传送至新出生点并按最近一次重置的 `keepInventory` 设置处理物品栏与经验。
   - 重置完成后确认新加入的玩家物品栏未被误清空。
3. **无在线玩家时暂停与损坏配置验证**：
   - 开启 `periodic=true` 与 `pauseWhenEmpty=true` 后退出所有玩家，等待一段时间后重新进入，确认倒计时未在无在线玩家期间继续扣减。
   - 手动损坏 `config/reset.json` 后执行 `/reset reload`，确认原文件被备份为 `config/reset.json.broken`、当前配置未丢失，且 `config/reset.json` 被重新写回有效内容。

## 发布包检查

执行 `./gradlew build` 后，检查生成的 `build/libs/reset-1.0.0.jar`：

- 确认包含 `fabric.mod.json`、`reset.mixins.json` 及模组版本信息（`1.0.0`）；
- 确认包含 `LICENSE_reset`；
- 确认仅包含模组自身代码，未包含测试代码或运行期临时文件。
