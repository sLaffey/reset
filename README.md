# World Reset

面向单人及多人联机的 Minecraft Fabric 模组（模组 ID：`reset`），支持 Minecraft `26.4` 及以上版本。模组逻辑由服务端驱动，原版客户端无需安装本模组即可直接加入服务器。

## 功能简介

- **在线重置世界**：在不重启服务器的情况下，使用全新的随机种子重新生成主世界、下界、末地等全部维度，并自动重置天气、游戏时间与世界时钟。
- **可选保留物品栏**：执行手动重置或定期自动重置时，可选择保留或清空玩家的物品栏、末影箱、经验等级与经验值；无论是否保留物品栏，个人重生点、末地通关状态、药水效果、火焰与坠落距离都会重置，生命值、饥饿值、饱和度与氧气值会恢复至初始满状态。
- **在线玩家无缝重生**：重置开始后，在线玩家会立即进入加载界面；重置完成后回到新主世界出生点并立即加载周围区块，不会断开连接。
- **离线玩家自动迁移**：世界重置期间不在线的玩家，在之后重新进入服务器时会自动迁移到新出生点，并按最近一次重置是否保留物品栏的设置保留或清空物品栏与经验；重置后首次加入的新玩家不会受到清空影响。
- **定期自动重置与倒计时**：支持按配置间隔自动触发世界重置，支持在服务器无在线玩家时暂停计时，并在到达显示阈值后于快捷栏上方显示倒计时提示（最后 10 秒转为红色提示，其余时间为金色提示）。

## 环境要求

- Minecraft `26.4` 及以上
- Fabric Loader `0.20.1` 及以上
- Fabric API `0.169.3+26.4` 及以上
- Java `25` 及以上

## 安装与构建

### 安装到服务器或单人游戏

1. 安装符合版本要求的 Fabric Loader 与 Fabric API。
2. 将发布的 `reset-1.0.0.jar` 放入游戏或服务器目录的 `mods/` 文件夹中。
3. 启动游戏或服务器即可加载。

### 从源码构建

确保当前环境已配置 Java 25，在项目根目录执行：

```bash
./gradlew build
```

构建完成后，模组安装包位于 `build/libs/reset-1.0.0.jar`。

## 配置文件

首次启动后会生成 `config/reset.json`，默认内容如下：

```json
{
  "keepInventory": false,
  "periodicResetEnabled": false,
  "resetIntervalSeconds": 3600,
  "pauseWhenEmpty": true,
  "countdownEnabled": true,
  "countdownDisplayThresholdSeconds": 60
}
```

| 配置项 | 类型 | 默认值 | 取值范围 | 说明 |
| --- | --- | --- | --- | --- |
| `keepInventory` | 布尔值 | `false` | `true` / `false` | 默认是否在重置时保留玩家物品栏、末影箱与经验 |
| `periodicResetEnabled` | 布尔值 | `false` | `true` / `false` | 是否启用定期自动重置 |
| `resetIntervalSeconds` | 整数 | `3600` | `10` – `31536000` | 定期重置的间隔时间（秒） |
| `pauseWhenEmpty` | 布尔值 | `true` | `true` / `false` | 服务器没有在线玩家时是否暂停定期重置计时 |
| `countdownEnabled` | 布尔值 | `true` | `true` / `false` | 是否在快捷栏上方显示重置倒计时 |
| `countdownDisplayThresholdSeconds` | 整数 | `60` | `0` – `31536000` | 倒计时显示阈值（秒）；设置为 `0` 时全程显示，大于 `0` 时仅在剩余时间不超过该值时显示 |

配置文件读取时会严格校验已有字段的类型，缺失的可选字段自动沿用默认值，超出范围的整数会自动限制在合法范围内并重新写入磁盘。

如果配置文件格式损坏、无法读取或字段类型错误，模组会在加载或执行 `/reset reload` 时将原文件备份为 `config/reset.json.broken`，继续保留当前内存中的有效配置，并将当前有效配置重新写入 `config/reset.json`。

## 管理员命令

所有命令均需要操作员权限（权限等级 `2` 及以上），修改配置项后会自动写入 `config/reset.json`。

| 命令 | 说明 |
| --- | --- |
| `/reset status` | 查看当前已重置次数、世界种子、`keepInventory`、定期重置状态、间隔、剩余时间、无在线玩家时暂停计时与倒计时设置 |
| `/reset now` | 按当前默认配置立即重置世界 |
| `/reset now <keepInventory>` | 按指定的是否保留物品栏选项立即重置世界 |
| `/reset keepInventory <true\|false>` | 设置默认是否在重置时保留物品栏、末影箱与经验 |
| `/reset periodic <true\|false>` | 开启或关闭定期自动重置 |
| `/reset interval <seconds>` | 设置定期重置间隔（秒，范围 `10` – `31536000`）并同步计时器 |
| `/reset pauseWhenEmpty <true\|false>` | 设置无在线玩家时是否暂停倒计时 |
| `/reset countdown <true\|false>` | 开启或关闭快捷栏上方倒计时提示 |
| `/reset countdownThreshold <seconds>` | 设置倒计时显示阈值（秒，范围 `0` – `31536000`；`0` 表示全程显示） |
| `/reset timer reset` | 将当前定期重置剩余时间重置为完整间隔 |
| `/reset reload` | 重新加载 `config/reset.json` 并同步计时器 |

## 相关文档

- [架构设计说明](docs/DESIGN.md)
- [测试与验证说明](docs/TESTING.md)

## 许可证

本项目基于 [MIT License](LICENSE) 开源。

## AI 使用声明

本项目的代码编写、测试与文档整理过程中使用了 AI 辅助工具。参与协助的模型包括：

- Gemini Neon / Helium
