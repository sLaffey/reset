package dev.laffey.reset.gametest;

import com.mojang.authlib.GameProfile;
import com.mojang.serialization.DataResult;
import dev.laffey.reset.NextWorldPrecomputer;
import dev.laffey.reset.PlayerResetHelper;
import dev.laffey.reset.ResetConfig;
import dev.laffey.reset.ResetManager;
import dev.laffey.reset.ResetWorldState;
import dev.laffey.reset.WorldResetService;
import dev.laffey.reset.mixin.PlayerChunkSenderAccessor;
import dev.laffey.reset.mixin.ServerCommonPacketListenerImplAccessor;
import io.netty.channel.embedded.EmbeddedChannel;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelData;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Headless Fabric game tests covering config persistence, world state codecs,
 * timer/countdown logic, commands, offline player migration, and online player
 * detach/respawn packet flow without invoking destructive world resets.
 */
public class ResetGameTests {
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("reset.json");
    private static final Path BROKEN_CONFIG_PATH = CONFIG_PATH.resolveSibling("reset.json.broken");

    // ------------------------------------------------------------------
    // 1. ResetConfig
    // ------------------------------------------------------------------

    @GameTest(maxTicks = 20)
    public void config_defaults(GameTestHelper helper) {
        ResetConfig.Data defaults = new ResetConfig.Data();
        helper.assertFalse(defaults.keepInventory, "keepInventory 默认值应为 false");
        helper.assertFalse(defaults.periodicResetEnabled, "periodicResetEnabled 默认值应为 false");
        helper.assertValueEqual(defaults.resetIntervalSeconds, 3600, "resetIntervalSeconds 默认值应为 3600");
        helper.assertTrue(defaults.pauseWhenEmpty, "pauseWhenEmpty 默认值应为 true");
        helper.assertTrue(defaults.countdownEnabled, "countdownEnabled 默认值应为 true");
        helper.assertValueEqual(defaults.countdownDisplayThresholdSeconds, 60,
                "countdownDisplayThresholdSeconds 默认值应为 60");
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void config_update_and_reload_roundtrip(GameTestHelper helper) {
        ConfigBackup backup = ConfigBackup.capture();
        try {
            ResetConfig.Data previous = ResetConfig.get();
            boolean prevKeep = previous.keepInventory;
            int prevInterval = previous.resetIntervalSeconds;

            ResetConfig.update(cfg -> {
                cfg.keepInventory = true;
                cfg.periodicResetEnabled = true;
                cfg.resetIntervalSeconds = 240;
                cfg.pauseWhenEmpty = false;
                cfg.countdownEnabled = false;
                cfg.countdownDisplayThresholdSeconds = 45;
            });

            ResetConfig.Data updated = ResetConfig.get();
            helper.assertTrue(updated != previous, "update 应发布新的配置快照实例");
            helper.assertTrue(previous.keepInventory == prevKeep, "旧快照 keepInventory 不应被原地修改");
            helper.assertValueEqual(previous.resetIntervalSeconds, prevInterval,
                    "旧快照 resetIntervalSeconds 不应被原地修改");

            helper.assertTrue(ResetConfig.reload(), "reload 合法配置文件应返回 true");
            ResetConfig.Data reloaded = ResetConfig.get();
            helper.assertTrue(reloaded.keepInventory, "keepInventory 应往返一致");
            helper.assertTrue(reloaded.periodicResetEnabled, "periodicResetEnabled 应往返一致");
            helper.assertValueEqual(reloaded.resetIntervalSeconds, 240, "resetIntervalSeconds 应往返一致");
            helper.assertFalse(reloaded.pauseWhenEmpty, "pauseWhenEmpty 应往返一致");
            helper.assertFalse(reloaded.countdownEnabled, "countdownEnabled 应往返一致");
            helper.assertValueEqual(reloaded.countdownDisplayThresholdSeconds, 45,
                    "countdownDisplayThresholdSeconds 应往返一致");
        } finally {
            backup.restore();
        }
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void config_broken_json_creates_backup_and_preserves_current(GameTestHelper helper) {
        ConfigBackup backup = ConfigBackup.capture();
        try {
            ResetConfig.update(cfg -> {
                cfg.keepInventory = true;
                cfg.periodicResetEnabled = true;
                cfg.resetIntervalSeconds = 300;
                cfg.pauseWhenEmpty = false;
                cfg.countdownEnabled = true;
                cfg.countdownDisplayThresholdSeconds = 25;
            });

            List<String> brokenPayloads = List.of(
                    "{not-valid-json",
                    "{\"keepInventory\": \"true\"}",
                    "{\"resetIntervalSeconds\": 120.5}"
            );

            for (String payload : brokenPayloads) {
                deleteIfExists(BROKEN_CONFIG_PATH);
                writeString(CONFIG_PATH, payload);

                boolean ok = ResetConfig.reload();
                helper.assertFalse(ok, "损坏或类型错误 JSON 应使 reload 返回 false: " + payload);
                helper.assertTrue(Files.isRegularFile(BROKEN_CONFIG_PATH),
                        "损坏配置应备份到 reset.json.broken: " + payload);
                helper.assertTrue(readString(BROKEN_CONFIG_PATH).equals(payload),
                        "备份文件内容应与原损坏文件一致: " + payload);

                ResetConfig.Data current = ResetConfig.get();
                helper.assertTrue(current.keepInventory, "损坏配置 reload 后应保留 keepInventory");
                helper.assertTrue(current.periodicResetEnabled, "损坏配置 reload 后应保留 periodicResetEnabled");
                helper.assertValueEqual(current.resetIntervalSeconds, 300, "损坏配置 reload 后应保留 resetIntervalSeconds");
                helper.assertFalse(current.pauseWhenEmpty, "损坏配置 reload 后应保留 pauseWhenEmpty");
                helper.assertTrue(current.countdownEnabled, "损坏配置 reload 后应保留 countdownEnabled");
                helper.assertValueEqual(current.countdownDisplayThresholdSeconds, 25,
                        "损坏配置 reload 后应保留 countdownDisplayThresholdSeconds");
                helper.assertTrue(Files.isRegularFile(CONFIG_PATH),
                        "损坏配置备份后应重新写回有效 reset.json");
            }
        } finally {
            backup.restore();
        }
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void config_missing_fields_and_out_of_range_clamping(GameTestHelper helper) {
        ConfigBackup backup = ConfigBackup.capture();
        try {
            writeString(CONFIG_PATH, "{\"resetIntervalSeconds\": 1, \"countdownDisplayThresholdSeconds\": 99999999}");

            helper.assertTrue(ResetConfig.reload(), "缺少可选字段且含越界数值的配置应成功加载并钳制");
            ResetConfig.Data loaded = ResetConfig.get();
            helper.assertFalse(loaded.keepInventory, "缺失 keepInventory 应继承默认值 false");
            helper.assertFalse(loaded.periodicResetEnabled, "缺失 periodicResetEnabled 应继承默认值 false");
            helper.assertTrue(loaded.pauseWhenEmpty, "缺失 pauseWhenEmpty 应继承默认值 true");
            helper.assertTrue(loaded.countdownEnabled, "缺失 countdownEnabled 应继承默认值 true");
            helper.assertValueEqual(loaded.resetIntervalSeconds, ResetConfig.MIN_INTERVAL_SECONDS,
                    "interval=1 应被钳制为最小值 10");
            helper.assertValueEqual(loaded.countdownDisplayThresholdSeconds,
                    ResetConfig.MAX_COUNTDOWN_THRESHOLD_SECONDS,
                    "越界 countdownDisplayThresholdSeconds 应被钳制为最大值");

            String rewritten = readString(CONFIG_PATH);
            helper.assertTrue(rewritten.contains("\"resetIntervalSeconds\": " + ResetConfig.MIN_INTERVAL_SECONDS),
                    "钳制后的 resetIntervalSeconds 应回写到磁盘");
            helper.assertTrue(rewritten.contains(
                    "\"countdownDisplayThresholdSeconds\": " + ResetConfig.MAX_COUNTDOWN_THRESHOLD_SECONDS),
                    "钳制后的 countdownDisplayThresholdSeconds 应回写到磁盘");
        } finally {
            backup.restore();
        }
        helper.succeed();
    }

    // ------------------------------------------------------------------
    // 2. ResetWorldState
    // ------------------------------------------------------------------

    @GameTest(maxTicks = 20)
    public void world_state_codec_roundtrip(GameTestHelper helper) {
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        Map<UUID, Integer> gens = Map.of(u1, 2, u2, 5);
        ResetWorldState original = new ResetWorldState(5, true, 123_456L, gens);

        DataResult<Tag> encoded = ResetWorldState.CODEC.encodeStart(NbtOps.INSTANCE, original);
        helper.assertTrue(encoded.isSuccess(), "ResetWorldState CODEC 编码应成功: " + encoded.error());

        DataResult<ResetWorldState> decodedResult = ResetWorldState.CODEC.parse(NbtOps.INSTANCE, encoded.getOrThrow());
        helper.assertTrue(decodedResult.isSuccess(), "ResetWorldState CODEC 解码应成功: " + decodedResult.error());

        ResetWorldState decoded = decodedResult.getOrThrow();
        helper.assertValueEqual(decoded.getGeneration(), 5, "generation 应往返一致");
        helper.assertTrue(decoded.isLastResetKeepInventory(), "lastResetKeepInventory 应往返一致");
        helper.assertTrue(decoded.getRemainingMillis() == 123_456L, "remainingMillis 应往返一致");
        helper.assertTrue(decoded.getPlayerGenerationsSnapshot().equals(gens), "playerGenerations 应往返一致");
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void world_state_record_reset_increments_generation(GameTestHelper helper) {
        ResetWorldState state = new ResetWorldState();
        helper.assertValueEqual(state.getGeneration(), 0, "初始 generation 应为 0");
        helper.assertFalse(state.isLastResetKeepInventory(), "初始 lastResetKeepInventory 应为 false");
        helper.assertTrue(state.getRemainingMillis() == -1L, "初始 remainingMillis 应为 -1");

        state.recordReset(true, 90_000L);
        helper.assertValueEqual(state.getGeneration(), 1, "首次 recordReset 后 generation 应为 1");
        helper.assertTrue(state.isLastResetKeepInventory(), "recordReset 应更新 lastResetKeepInventory=true");
        helper.assertTrue(state.getRemainingMillis() == 90_000L, "recordReset 应更新 remainingMillis=90000");

        state.recordReset(false, 60_000L);
        helper.assertValueEqual(state.getGeneration(), 2, "第二次 recordReset 后 generation 应为 2");
        helper.assertFalse(state.isLastResetKeepInventory(), "recordReset 应更新 lastResetKeepInventory=false");
        helper.assertTrue(state.getRemainingMillis() == 60_000L, "recordReset 应更新 remainingMillis=60000");
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void world_state_mark_unknown_players_does_not_overwrite(GameTestHelper helper) {
        UUID existingLow = UUID.randomUUID();
        UUID existingHigh = UUID.randomUUID();
        UUID unknown = UUID.randomUUID();
        ResetWorldState state = new ResetWorldState(3, false, 10_000L,
                Map.of(existingLow, 1, existingHigh, 5));

        state.markUnknownPlayersAsGeneration(List.of(existingLow, existingHigh, unknown), 3);

        helper.assertValueEqual(state.getPlayerGeneration(existingLow), 1, "已有低代数玩家不应被覆盖");
        helper.assertValueEqual(state.getPlayerGeneration(existingHigh), 5, "已有高代数玩家不应被覆盖");
        helper.assertValueEqual(state.getPlayerGeneration(unknown), 3, "未知 UUID 应被登记为指定代数");
        helper.succeed();
    }

    // ------------------------------------------------------------------
    // 3. ResetManager pure timer & countdown logic
    // ------------------------------------------------------------------

    @GameTest(maxTicks = 20)
    public void timer_compute_tick_delta_millis(GameTestHelper helper) {
        helper.assertTrue(ResetManager.computeTickDeltaMillis(-1L) == 0L, "负值应归 0");
        helper.assertTrue(ResetManager.computeTickDeltaMillis(-500_000_000L) == 0L, "大负值应归 0");
        helper.assertTrue(ResetManager.computeTickDeltaMillis(0L) == 0L, "0 应返回 0");
        helper.assertTrue(ResetManager.computeTickDeltaMillis(50_000_000L) == 50L, "50ms 应原样返回");
        helper.assertTrue(ResetManager.computeTickDeltaMillis(2_000_000_000L) == 2_000L, "2000ms 边界应原样返回");
        helper.assertTrue(ResetManager.computeTickDeltaMillis(2_001_000_000L) == 50L, "超过 2000ms 应钳制为 50ms");
        helper.assertTrue(ResetManager.computeTickDeltaMillis(60_000_000_000L) == 50L, "长时间暂停应钳制为 50ms");
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void countdown_format(GameTestHelper helper) {
        helper.assertTrue("00:00".equals(ResetManager.formatCountdown(0)), "0s 应格式化为 00:00");
        helper.assertTrue("00:59".equals(ResetManager.formatCountdown(59)), "59s 应格式化为 00:59");
        helper.assertTrue("01:00".equals(ResetManager.formatCountdown(60)), "60s 应格式化为 01:00");
        helper.assertTrue("01:01:01".equals(ResetManager.formatCountdown(3661)), "3661s 应格式化为 01:01:01");
        helper.assertTrue("00:00".equals(ResetManager.formatCountdown(-5)), "负数应钳制为 00:00");
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void countdown_should_display(GameTestHelper helper) {
        ResetConfig.Data cfg = new ResetConfig.Data();
        cfg.periodicResetEnabled = false;
        cfg.countdownEnabled = true;
        cfg.countdownDisplayThresholdSeconds = 60;
        helper.assertFalse(ResetManager.shouldDisplayCountdown(cfg, 10), "关闭定期重置时不应显示倒计时");

        cfg.periodicResetEnabled = true;
        cfg.countdownEnabled = false;
        helper.assertFalse(ResetManager.shouldDisplayCountdown(cfg, 10), "关闭倒计时开关时不应显示倒计时");

        cfg.countdownEnabled = true;
        cfg.countdownDisplayThresholdSeconds = 0;
        helper.assertTrue(ResetManager.shouldDisplayCountdown(cfg, 3600), "阈值为 0 时应全程显示");
        helper.assertTrue(ResetManager.shouldDisplayCountdown(cfg, 1), "阈值为 0 时 1s 应显示");

        cfg.countdownDisplayThresholdSeconds = 60;
        helper.assertFalse(ResetManager.shouldDisplayCountdown(cfg, 61), "阈值 60 时 61s 不应显示");
        helper.assertTrue(ResetManager.shouldDisplayCountdown(cfg, 60), "阈值 60 时 60s 应显示");
        helper.assertTrue(ResetManager.shouldDisplayCountdown(cfg, 1), "阈值 60 时 1s 应显示");
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void countdown_build_message_text_and_color(GameTestHelper helper) {
        Component msg60 = ResetManager.buildCountdownMessage(60);
        Component msg11 = ResetManager.buildCountdownMessage(11);
        Component msg10 = ResetManager.buildCountdownMessage(10);
        Component msg1 = ResetManager.buildCountdownMessage(1);

        helper.assertTrue(msg60.getString().contains("01:00"), "60s 文案应包含 01:00");
        helper.assertTrue(msg10.getString().contains("00:10"), "10s 文案应包含 00:10");
        helper.assertTrue(msg1.getString().contains("00:01"), "1s 文案应包含 00:01");

        TextColor gold = TextColor.fromLegacyFormat(ChatFormatting.GOLD);
        TextColor red = TextColor.fromLegacyFormat(ChatFormatting.RED);
        helper.assertTrue(gold.equals(msg60.getStyle().getColor()), "60s 倒计时颜色应为 GOLD");
        helper.assertTrue(gold.equals(msg11.getStyle().getColor()), "11s 倒计时颜色应为 GOLD");
        helper.assertTrue(red.equals(msg10.getStyle().getColor()), "10s 倒计时颜色应为 RED");
        helper.assertTrue(red.equals(msg1.getStyle().getColor()), "1s 倒计时颜色应为 RED");
        helper.assertFalse(msg10.getStyle().getColor().equals(msg11.getStyle().getColor()),
                "最后 10 秒颜色应与大于 10 秒不同");
        helper.succeed();
    }

    // ------------------------------------------------------------------
    // 4. ResetCommand (/reset)
    // ------------------------------------------------------------------

    @GameTest(maxTicks = 20)
    public void commands_configure_status_timer_reload_and_reject_invalid(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ConfigBackup configBackup = ConfigBackup.capture();
        ResetWorldState stateBackup = snapshotWorldState(server);
        try {
            CommandCapture status = runCommand(server, "/reset status");
            helper.assertTrue(status.success(), "/reset status 应执行成功");
            helper.assertValueEqual(status.result(), 1, "/reset status 返回值应为 1");
            helper.assertTrue(status.joinedMessages().contains("generation="),
                    "status 输出应包含 generation=");

            helper.assertTrue(runCommand(server, "/reset keepInventory true").success(), "keepInventory true 应成功");
            helper.assertTrue(ResetConfig.get().keepInventory, "keepInventory 应更新为 true");

            helper.assertTrue(runCommand(server, "/reset periodic true").success(), "periodic true 应成功");
            helper.assertTrue(ResetConfig.get().periodicResetEnabled, "periodicResetEnabled 应更新为 true");

            helper.assertTrue(runCommand(server, "/reset interval 120").success(), "interval 120 应成功");
            helper.assertValueEqual(ResetConfig.get().resetIntervalSeconds, 120, "resetIntervalSeconds 应更新为 120");

            helper.assertTrue(runCommand(server, "/reset pauseWhenEmpty false").success(), "pauseWhenEmpty false 应成功");
            helper.assertFalse(ResetConfig.get().pauseWhenEmpty, "pauseWhenEmpty 应更新为 false");

            helper.assertTrue(runCommand(server, "/reset countdown false").success(), "countdown false 应成功");
            helper.assertFalse(ResetConfig.get().countdownEnabled, "countdownEnabled 应更新为 false");

            helper.assertTrue(runCommand(server, "/reset countdownThreshold 30").success(),
                    "countdownThreshold 30 应成功");
            helper.assertValueEqual(ResetConfig.get().countdownDisplayThresholdSeconds, 30,
                    "countdownDisplayThresholdSeconds 应更新为 30");

            // Invalid boundary values must fail without mutating config.
            CommandCapture badInterval = runCommand(server, "/reset interval 9");
            helper.assertFalse(badInterval.success(), "/reset interval 9 应被拒绝");
            helper.assertValueEqual(ResetConfig.get().resetIntervalSeconds, 120,
                    "非法 interval 不应修改当前配置");

            CommandCapture badThreshold = runCommand(server, "/reset countdownThreshold -1");
            helper.assertFalse(badThreshold.success(), "/reset countdownThreshold -1 应被拒绝");
            helper.assertValueEqual(ResetConfig.get().countdownDisplayThresholdSeconds, 30,
                    "非法 countdownThreshold 不应修改当前配置");

            // Timer reset must restore remainingMillis to full current interval (120s).
            ResetWorldState.get(server).setRemainingMillis(15_000L, false);
            CommandCapture timerReset = runCommand(server, "/reset timer reset");
            helper.assertTrue(timerReset.success(), "/reset timer reset 应成功");
            helper.assertTrue(ResetWorldState.get(server).getRemainingMillis() == 120_000L,
                    "timer reset 后 remainingMillis 应重置为 120000ms");

            // Raising interval while periodic is enabled resets remainingMillis immediately.
            ResetWorldState.get(server).setRemainingMillis(15_000L, false);
            CommandCapture raiseInterval = runCommand(server, "/reset interval 600");
            helper.assertTrue(raiseInterval.success(), "/reset interval 600 应成功");
            helper.assertValueEqual(ResetConfig.get().resetIntervalSeconds, 600,
                    "resetIntervalSeconds 应更新为 600");
            helper.assertTrue(ResetWorldState.get(server).getRemainingMillis() == 600_000L,
                    "调大 interval 后 remainingMillis 应立即重置为 600000ms");

            // Modify disk config and verify /reset reload applies it.
            writeString(CONFIG_PATH, """
                    {
                      "keepInventory": false,
                      "periodicResetEnabled": true,
                      "resetIntervalSeconds": 180,
                      "pauseWhenEmpty": true,
                      "countdownEnabled": true,
                      "countdownDisplayThresholdSeconds": 15
                    }
                    """);
            CommandCapture reload = runCommand(server, "/reset reload");
            helper.assertTrue(reload.success(), "/reset reload 应成功");
            ResetConfig.Data reloaded = ResetConfig.get();
            helper.assertFalse(reloaded.keepInventory, "reload 后 keepInventory 应为 false");
            helper.assertValueEqual(reloaded.resetIntervalSeconds, 180, "reload 后 interval 应为 180");
            helper.assertTrue(reloaded.pauseWhenEmpty, "reload 后 pauseWhenEmpty 应为 true");
            helper.assertTrue(reloaded.countdownEnabled, "reload 后 countdownEnabled 应为 true");
            helper.assertValueEqual(reloaded.countdownDisplayThresholdSeconds, 15,
                    "reload 后 countdownThreshold 应为 15");
        } finally {
            restoreWorldState(server, stateBackup);
            configBackup.restore();
            ResetManager.syncTimerAfterConfigChange(server);
        }
        helper.succeed();
    }

    // ------------------------------------------------------------------
    // 5. Offline player migration (PlayerResetHelper.migratePlayerIfOutdated)
    // ------------------------------------------------------------------

    @GameTest(maxTicks = 20)
    public void offline_migration_new_player_keeps_inventory(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ResetWorldState stateBackup = snapshotWorldState(server);
        List<ServerPlayer> spawned = new ArrayList<>();
        try {
            restoreWorldState(server, new ResetWorldState(0, false, -1L, Map.of()));
            SpawnedPlayer sp = spawnTestPlayer(helper, "RstNewPl");
            ServerPlayer player = sp.player();
            spawned.add(player);

            populatePlayerItemsAndXp(player);
            ResetWorldState state = new ResetWorldState(2, false, -1L, Map.of());
            restoreWorldState(server, state);

            boolean migrated = PlayerResetHelper.migratePlayerIfOutdated(server, player, state);
            helper.assertFalse(migrated, "新玩家（无历史代数）不应触发迁移清空");
            helper.assertValueEqual(state.getPlayerGeneration(player.getUUID()), 2, "新玩家应被登记为最新代数 2");
            assertExpectedItemsAndXpPresent(helper, player, "新玩家");
        } finally {
            cleanupPlayersAndState(server, spawned, stateBackup);
        }
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void offline_migration_outdated_player_wipes_when_keep_inventory_false(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ResetWorldState stateBackup = snapshotWorldState(server);
        List<ServerPlayer> spawned = new ArrayList<>();
        try {
            restoreWorldState(server, new ResetWorldState(0, false, -1L, Map.of()));
            SpawnedPlayer sp = spawnTestPlayer(helper, "RstOldWp");
            ServerPlayer player = sp.player();
            spawned.add(player);

            populatePlayerItemsAndXp(player);
            setPersonalRespawnAndDirtyVitals(player, helper.absolutePos(new BlockPos(10, 65, 10)));
            ResetWorldState state = new ResetWorldState(2, false, -1L, Map.of(player.getUUID(), 1));
            restoreWorldState(server, state);

            boolean migrated = PlayerResetHelper.migratePlayerIfOutdated(server, player, state);
            helper.assertTrue(migrated, "旧代数玩家应触发迁移");
            assertInventoryEnderAndXpCleared(helper, player, "旧玩家不保留物品栏");
            helper.assertTrue(player.getRespawnConfig() == null, "个人重生点应被清除");
            helper.assertFalse(player.wonGame, "wonGame 应被重置为 false");
            assertVitalsRestored(helper, player, "旧玩家不保留物品栏");
            helper.assertValueEqual(state.getPlayerGeneration(player.getUUID()), 2, "迁移后代数应更新为最新 2");
        } finally {
            cleanupPlayersAndState(server, spawned, stateBackup);
        }
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void offline_migration_outdated_player_preserves_when_keep_inventory_true(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ResetWorldState stateBackup = snapshotWorldState(server);
        List<ServerPlayer> spawned = new ArrayList<>();
        try {
            restoreWorldState(server, new ResetWorldState(0, false, -1L, Map.of()));
            SpawnedPlayer sp = spawnTestPlayer(helper, "RstOldKp");
            ServerPlayer player = sp.player();
            spawned.add(player);

            populatePlayerItemsAndXp(player);
            setPersonalRespawnAndDirtyVitals(player, helper.absolutePos(new BlockPos(12, 65, 12)));
            ResetWorldState state = new ResetWorldState(3, true, -1L, Map.of(player.getUUID(), 1));
            restoreWorldState(server, state);

            boolean migrated = PlayerResetHelper.migratePlayerIfOutdated(server, player, state);
            helper.assertTrue(migrated, "旧代数玩家应触发迁移");
            assertExpectedItemsAndXpPresent(helper, player, "旧玩家保留物品栏");
            helper.assertTrue(player.getRespawnConfig() == null, "保留物品栏时个人重生点仍应被清除");
            helper.assertFalse(player.wonGame, "wonGame 应被重置为 false");
            assertVitalsRestored(helper, player, "旧玩家保留物品栏");
            helper.assertValueEqual(state.getPlayerGeneration(player.getUUID()), 3, "迁移后代数应更新为最新 3");
        } finally {
            cleanupPlayersAndState(server, spawned, stateBackup);
        }
        helper.succeed();
    }

    // ------------------------------------------------------------------
    // 6. Online player detach & respawn packets
    // ------------------------------------------------------------------

    @GameTest(maxTicks = 20)
    public void online_detach_and_respawn_same_dimension_wipe(GameTestHelper helper) {
        ServerLevel overworld = helper.getLevel().getServer().overworld();
        MinecraftServer server = overworld.getServer();
        PlayerList playerList = server.getPlayerList();
        ResetWorldState stateBackup = snapshotWorldState(server);
        List<ServerPlayer> trackedPlayers = new ArrayList<>();
        try {
            restoreWorldState(server, new ResetWorldState(0, false, -1L, Map.of()));
            SpawnedPlayer sp = spawnTestPlayer(helper, "RstSameD");
            ServerPlayer oldPlayer = sp.player();
            EmbeddedChannel channel = sp.channel();
            UUID uuid = oldPlayer.getUUID();
            trackedPlayers.add(oldPlayer);

            populatePlayerItemsAndXp(oldPlayer);
            setPersonalRespawnAndDirtyVitals(oldPlayer, helper.absolutePos(new BlockPos(8, 65, 8)));
            ChestMenu chestMenu = ChestMenu.threeRows(1, oldPlayer.getInventory(), new SimpleContainer(27));
            oldPlayer.containerMenu = chestMenu;

            PlayerChunkSenderAccessor chunkSender = (PlayerChunkSenderAccessor) oldPlayer.connection.chunkSender;
            chunkSender.reset$getPendingChunks().add(ChunkPos.pack(0, 0));
            chunkSender.reset$getPendingChunks().add(ChunkPos.pack(1, 0));
            chunkSender.reset$setUnacknowledgedBatches(3);

            // Drain outbound packets generated during spawn before measuring Phase 1 detach packets.
            channel.outboundMessages().clear();

            List<PlayerResetHelper.DetachedPlayerSnapshot> snapshots =
                    PlayerResetHelper.detachOnlinePlayers(server, false);

            helper.assertTrue(playerList.getPlayer(uuid) == null, "detach 后玩家应已从 playerList 移除");
            helper.assertFalse(playerList.getPlayers().contains(oldPlayer), "detach 后 players 列表不应包含旧玩家");
            helper.assertTrue(chunkSender.reset$getPendingChunks().isEmpty(), "detach 后 pendingChunks 应被清空");
            helper.assertValueEqual(chunkSender.reset$getUnacknowledgedBatches(), 0,
                    "detach 后 unacknowledgedBatches 应归零");
            helper.assertTrue(oldPlayer.containerMenu == oldPlayer.inventoryMenu, "detach 后非背包容器应已关闭");

            List<ClientboundRespawnPacket> detachRespawns = drainRespawnPackets(channel);
            helper.assertValueEqual(detachRespawns.size(), 3,
                    "同维度 detach 应立即发出 3 个 ClientboundRespawnPacket（中转 + 主世界 + 主世界）");
            helper.assertFalse(Level.OVERWORLD.equals(detachRespawns.get(0).commonPlayerSpawnInfo().dimension()),
                    "第 1 个 respawn 包应为非主世界中转维度");
            helper.assertTrue(Level.OVERWORLD.equals(detachRespawns.get(1).commonPlayerSpawnInfo().dimension()),
                    "第 2 个 respawn 包目标应为 Level.OVERWORLD");
            ClientboundRespawnPacket lastDetachRespawn = detachRespawns.get(2);
            helper.assertTrue(Level.OVERWORLD.equals(lastDetachRespawn.commonPlayerSpawnInfo().dimension()),
                    "第 3 个 respawn 包目标应为 Level.OVERWORLD");
            helper.assertTrue(lastDetachRespawn.commonPlayerSpawnInfo().lastDeathLocation().equals(Optional.empty()),
                    "末个 respawn 包的 lastDeathLocation 应为空");

            LevelChunk spawnChunk = overworld.getChunk(
                    overworld.getRespawnData().pos().getX() >> 4,
                    overworld.getRespawnData().pos().getZ() >> 4);
            ((ServerCommonPacketListenerImplAccessor) oldPlayer.connection).reset$setKeepAlivePending(true);
            channel.outboundMessages().clear();

            PlayerResetHelper.respawnOnlinePlayers(server, overworld, spawnChunk, snapshots, false, 4);

            List<Object> respawnOutbound = drainOutboundPackets(channel);
            List<ClientboundRespawnPacket> respawnPackets = filterPackets(respawnOutbound, ClientboundRespawnPacket.class);
            helper.assertValueEqual(respawnPackets.size(), 0, "阶段 2 respawn 不应再发送 ClientboundRespawnPacket");
            assertSpawnChunkBatchSent(helper, respawnOutbound, "同维度阶段 2 respawn");
            helper.assertValueEqual(chunkSender.reset$getUnacknowledgedBatches(), 1,
                    "阶段 2 立即下发出生点区块后 unacknowledgedBatches 应为 1");
            helper.assertFalse(chunkSender.reset$getPendingChunks().contains(spawnChunk.getPos().pack()),
                    "pendingChunks 不应包含已立即下发的出生点区块");
            helper.assertFalse(readKeepAlivePending(oldPlayer.connection),
                    "阶段 2 respawn 后 keepAlivePending 应被重置为 false");

            ServerPlayer newPlayer = oldPlayer.connection.player;
            trackedPlayers.clear();
            trackedPlayers.add(newPlayer);

            helper.assertTrue(newPlayer != oldPlayer, "connection.player 应重新绑定为新 ServerPlayer 实例");
            helper.assertTrue(playerList.getPlayer(uuid) == newPlayer, "新玩家应已加入 playerList");
            helper.assertFalse(newPlayer.getChunkTrackingView().equals(ChunkTrackingView.EMPTY),
                    "addRespawnedPlayer 应为新玩家分配非空的 ChunkTrackingView");
            assertInventoryEnderAndXpCleared(helper, newPlayer, "同维度重生不保留物品栏");
            helper.assertTrue(newPlayer.getRespawnConfig() == null, "新玩家个人重生点应为 null");
            helper.assertFalse(newPlayer.wonGame, "新玩家 wonGame 应为 false");
            assertVitalsRestored(helper, newPlayer, "同维度重生不保留物品栏");
            helper.assertValueEqual(ResetWorldState.get(server).getPlayerGeneration(uuid), 4,
                    "新玩家代数应更新为 4");
        } finally {
            cleanupPlayersAndState(server, trackedPlayers, stateBackup);
        }
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void online_detach_and_respawn_cross_dimension_keep_inventory(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerLevel overworld = server.overworld();
        ServerLevel nether = server.getLevel(Level.NETHER);
        helper.assertTrue(nether != null, "GameTestServer 应加载下界维度");

        PlayerList playerList = server.getPlayerList();
        ResetWorldState stateBackup = snapshotWorldState(server);
        List<ServerPlayer> trackedPlayers = new ArrayList<>();
        try {
            restoreWorldState(server, new ResetWorldState(0, false, -1L, Map.of()));
            SpawnedPlayer sp = spawnTestPlayer(helper, "RstCross");
            ServerPlayer oldPlayer = sp.player();
            EmbeddedChannel channel = sp.channel();
            UUID uuid = oldPlayer.getUUID();
            trackedPlayers.add(oldPlayer);

            oldPlayer.teleportTo(nether, 0.5, 64.0, 0.5, Set.of(), 0.0f, 0.0f, true);
            helper.assertTrue(Level.NETHER.equals(oldPlayer.level().dimension()), "测试玩家应已进入下界");

            populatePlayerItemsAndXp(oldPlayer);
            oldPlayer.getInventory().setSelectedSlot(4);
            setPersonalRespawnAndDirtyVitals(oldPlayer, helper.absolutePos(new BlockPos(6, 65, 6)));

            // Drain outbound packets generated during spawn/teleport before measuring Phase 1 detach packets.
            channel.outboundMessages().clear();

            List<PlayerResetHelper.DetachedPlayerSnapshot> snapshots =
                    PlayerResetHelper.detachOnlinePlayers(server, true);

            List<ClientboundRespawnPacket> detachRespawns = drainRespawnPackets(channel);
            helper.assertValueEqual(detachRespawns.size(), 2,
                    "跨维度 detach 应立即发出 2 个 ClientboundRespawnPacket（主世界 + 主世界）");
            for (int i = 0; i < detachRespawns.size(); i++) {
                ClientboundRespawnPacket packet = detachRespawns.get(i);
                helper.assertTrue(Level.OVERWORLD.equals(packet.commonPlayerSpawnInfo().dimension()),
                        "跨维度 detach 第 " + (i + 1) + " 个 respawn 包目标应为 Level.OVERWORLD");
                helper.assertTrue(packet.commonPlayerSpawnInfo().lastDeathLocation().equals(Optional.empty()),
                        "跨维度 detach 第 " + (i + 1) + " 个 respawn 包 lastDeathLocation 应为空");
            }

            // Mutate oldPlayer inventory after detach to verify snapshot deep copy isolation.
            oldPlayer.getInventory().setItem(0, new ItemStack(Items.DIRT, 1));
            oldPlayer.getEnderChestInventory().setItem(0, ItemStack.EMPTY);

            LevelChunk spawnChunk = overworld.getChunk(
                    overworld.getRespawnData().pos().getX() >> 4,
                    overworld.getRespawnData().pos().getZ() >> 4);
            channel.outboundMessages().clear();

            PlayerResetHelper.respawnOnlinePlayers(server, overworld, spawnChunk, snapshots, true, 5);

            List<Object> respawnOutbound = drainOutboundPackets(channel);
            List<ClientboundRespawnPacket> respawnPackets = filterPackets(respawnOutbound, ClientboundRespawnPacket.class);
            helper.assertValueEqual(respawnPackets.size(), 0, "跨维度阶段 2 respawn 不应再发送 ClientboundRespawnPacket");
            assertSpawnChunkBatchSent(helper, respawnOutbound, "跨维度阶段 2 respawn");

            ServerPlayer newPlayer = oldPlayer.connection.player;
            trackedPlayers.clear();
            trackedPlayers.add(newPlayer);

            helper.assertTrue(newPlayer != oldPlayer, "connection.player 应重新绑定为新 ServerPlayer 实例");
            helper.assertTrue(playerList.getPlayer(uuid) == newPlayer, "新玩家应已加入 playerList");
            helper.assertTrue(Level.OVERWORLD.equals(newPlayer.level().dimension()), "新玩家应位于主世界");
            helper.assertValueEqual(newPlayer.getInventory().getSelectedSlot(), 4, "选中槽位应被保留");
            assertExpectedItemsAndXpPresent(helper, newPlayer, "跨维度保留物品栏");
            helper.assertTrue(newPlayer.getRespawnConfig() == null, "新玩家个人重生点应为 null");
            helper.assertFalse(newPlayer.wonGame, "新玩家 wonGame 应为 false");
            assertVitalsRestored(helper, newPlayer, "跨维度保留物品栏");
            helper.assertValueEqual(ResetWorldState.get(server).getPlayerGeneration(uuid), 5,
                    "新玩家代数应更新为 5");

            // Mutate restored stack and confirm snapshot copy remains untouched.
            PlayerResetHelper.DetachedPlayerSnapshot ownSnapshot = snapshots.stream()
                    .filter(s -> s.profile().id().equals(uuid))
                    .findFirst()
                    .orElseThrow();
            newPlayer.getInventory().getItem(0).setCount(1);
            helper.assertValueEqual(ownSnapshot.savedInventory()[0].getCount(), 3,
                    "修改新玩家物品不应影响快照中的深拷贝");
        } finally {
            cleanupPlayersAndState(server, trackedPlayers, stateBackup);
        }
        helper.succeed();
    }

    // ------------------------------------------------------------------
    // 7. NextWorldPrecomputer & WorldResetService flags
    // ------------------------------------------------------------------

    @GameTest(maxTicks = 40)
    public void precomputer_computes_valid_world_and_consumes_once(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerLevel overworld = server.overworld();
        long currentSeed = server.getWorldGenSettings().options().seed();
        try {
            NextWorldPrecomputer.onServerStopping();

            NextWorldPrecomputer.PrecomputedWorld precomputed =
                    NextWorldPrecomputer.computeSynchronously(server, currentSeed);
            helper.assertTrue(precomputed != null, "computeSynchronously 应返回非空结果");
            helper.assertTrue(precomputed.seed() != currentSeed, "预计算种子应与当前种子不同");

            Map<ResourceKey<Level>, NextWorldPrecomputer.PrecomputedDimension> dims = precomputed.dimensions();
            helper.assertTrue(dims.containsKey(Level.OVERWORLD), "预计算维度应包含主世界");
            helper.assertTrue(dims.containsKey(Level.NETHER), "预计算维度应包含下界");
            helper.assertTrue(dims.containsKey(Level.END), "预计算维度应包含末地");
            for (Map.Entry<ResourceKey<Level>, NextWorldPrecomputer.PrecomputedDimension> entry : dims.entrySet()) {
                NextWorldPrecomputer.PrecomputedDimension dim = entry.getValue();
                helper.assertTrue(dim.randomState() != null, entry.getKey() + " 的 randomState 应非空");
                helper.assertTrue(dim.structureState() != null, entry.getKey() + " 的 structureState 应非空");
            }

            BlockPos spawnPos = precomputed.overworldSpawnPos();
            helper.assertTrue(spawnPos != null, "overworldSpawnPos 应非空");
            int minY = overworld.getMinY();
            int maxExclusiveY = minY + overworld.getHeight();
            helper.assertTrue(spawnPos.getY() >= minY && spawnPos.getY() < maxExclusiveY,
                    "overworldSpawnPos Y=" + spawnPos.getY() + " 应在主世界高度范围 [" + minY + ", " + maxExclusiveY + ") 内");

            NextWorldPrecomputer.schedulePrecompute(server, currentSeed);
            NextWorldPrecomputer.PrecomputedWorld consumed = NextWorldPrecomputer.consumeIfValid(currentSeed);
            helper.assertTrue(consumed != null, "schedulePrecompute 后首次 consumeIfValid 应返回非空结果");
            helper.assertTrue(consumed.seed() != currentSeed, "消费到的预计算种子应与当前种子不同");
            helper.assertTrue(NextWorldPrecomputer.consumeIfValid(currentSeed) == null,
                    "预计算结果被消费后再次调用 consumeIfValid 应返回 null");

            NextWorldPrecomputer.schedulePrecompute(server, currentSeed);
            NextWorldPrecomputer.onServerStopping();
            helper.assertTrue(NextWorldPrecomputer.consumeIfValid(currentSeed) == null,
                    "onServerStopping 后 consumeIfValid 应返回 null");
        } finally {
            NextWorldPrecomputer.onServerStopping();
        }
        helper.succeed();
    }

    @GameTest(maxTicks = 20)
    public void world_reset_discarding_flag_defaults_false(GameTestHelper helper) {
        helper.assertFalse(WorldResetService.isDiscardingOldLevels(),
                "isDiscardingOldLevels 默认值应为 false");
        helper.assertTrue(WorldResetService.getActivePrecomputed() == null,
                "getActivePrecomputed 默认值应为 null");
        helper.succeed();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static SpawnedPlayer spawnTestPlayer(GameTestHelper helper, String name) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        CommonListenerCookie cookie = CommonListenerCookie.createInitial(
                new GameProfile(UUID.randomUUID(), name), false);
        ServerPlayer player = new ServerPlayer(server, level, cookie.gameProfile(), cookie.clientInformation());
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        server.getPlayerList().placeNewPlayer(connection, player, cookie);
        player.gameMode.changeGameModeForPlayer(GameType.SURVIVAL);
        return new SpawnedPlayer(player, channel);
    }

    private static void populatePlayerItemsAndXp(ServerPlayer player) {
        Inventory inv = player.getInventory();
        inv.clearContent();
        inv.setItem(0, new ItemStack(Items.DIAMOND, 3));
        inv.setItem(9, new ItemStack(Items.IRON_INGOT, 12));
        player.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET));
        player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));
        player.getEnderChestInventory().clearContent();
        player.getEnderChestInventory().setItem(0, new ItemStack(Items.EMERALD, 7));
        player.experienceLevel = 15;
        player.experienceProgress = 0.5f;
        player.totalExperience = 315;
    }

    private static void setPersonalRespawnAndDirtyVitals(ServerPlayer player, BlockPos pos) {
        LevelData.RespawnData respawnData = new LevelData.RespawnData(
                GlobalPos.of(Level.OVERWORLD, pos), 90.0f, 0.0f);
        player.setRespawnPosition(new ServerPlayer.RespawnConfig(respawnData, true), false);
        player.wonGame = true;
        player.setHealth(5.0f);
        player.getFoodData().setFoodLevel(6);
        player.getFoodData().setSaturation(0.0f);
        player.addEffect(new MobEffectInstance(MobEffects.SPEED, 600, 1));
    }

    private static void assertExpectedItemsAndXpPresent(
            GameTestHelper helper, ServerPlayer player, String label) {
        Inventory inv = player.getInventory();
        helper.assertTrue(inv.getItem(0).is(Items.DIAMOND) && inv.getItem(0).getCount() == 3,
                label + ": 主背包槽 0 钻石应保留");
        helper.assertTrue(inv.getItem(9).is(Items.IRON_INGOT) && inv.getItem(9).getCount() == 12,
                label + ": 主背包槽 9 铁锭应保留");
        helper.assertTrue(player.getItemBySlot(EquipmentSlot.HEAD).is(Items.IRON_HELMET),
                label + ": 头盔装备应保留");
        helper.assertTrue(player.getItemBySlot(EquipmentSlot.OFFHAND).is(Items.SHIELD),
                label + ": 副手盾牌应保留");
        ItemStack ender0 = player.getEnderChestInventory().getItem(0);
        helper.assertTrue(ender0.is(Items.EMERALD) && ender0.getCount() == 7,
                label + ": 末影箱绿宝石应保留");
        helper.assertValueEqual(player.experienceLevel, 15, label + ": 经验等级应保留");
        helper.assertValueEqual(player.totalExperience, 315, label + ": 总经验应保留");
        helper.assertTrue(Math.abs(player.experienceProgress - 0.5f) < 1.0e-5f,
                label + ": 经验条进度应保留");
    }

    private static void assertInventoryEnderAndXpCleared(
            GameTestHelper helper, ServerPlayer player, String label) {
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            helper.assertTrue(inv.getItem(i).isEmpty(), label + ": 背包槽位 " + i + " 应为空");
        }
        helper.assertTrue(player.getItemBySlot(EquipmentSlot.HEAD).isEmpty(), label + ": 头盔应被清空");
        helper.assertTrue(player.getItemBySlot(EquipmentSlot.OFFHAND).isEmpty(), label + ": 副手应被清空");
        for (int i = 0; i < player.getEnderChestInventory().getContainerSize(); i++) {
            helper.assertTrue(player.getEnderChestInventory().getItem(i).isEmpty(),
                    label + ": 末影箱槽位 " + i + " 应为空");
        }
        helper.assertValueEqual(player.experienceLevel, 0, label + ": 经验等级应归零");
        helper.assertValueEqual(player.totalExperience, 0, label + ": 总经验应归零");
        helper.assertTrue(player.experienceProgress == 0.0f, label + ": 经验进度应归零");
    }

    private static void assertVitalsRestored(GameTestHelper helper, ServerPlayer player, String label) {
        helper.assertTrue(player.getHealth() == player.getMaxHealth(), label + ": 生命值应恢复满血");
        helper.assertValueEqual(player.getFoodData().getFoodLevel(), 20, label + ": 饥饿值应恢复为 20");
        helper.assertTrue(player.getFoodData().getSaturationLevel() == 5.0f, label + ": 饱和度应恢复为 5.0f");
        helper.assertTrue(player.getActiveEffects().isEmpty(), label + ": 药水效果应被清除");
    }

    private static List<Object> drainOutboundPackets(EmbeddedChannel channel) {
        List<Object> packets = new ArrayList<>();
        Object msg;
        while ((msg = channel.outboundMessages().poll()) != null) {
            packets.add(msg);
        }
        return packets;
    }

    private static List<ClientboundRespawnPacket> drainRespawnPackets(EmbeddedChannel channel) {
        return filterPackets(drainOutboundPackets(channel), ClientboundRespawnPacket.class);
    }

    private static <T> List<T> filterPackets(List<Object> packets, Class<T> type) {
        List<T> matched = new ArrayList<>();
        for (Object packet : packets) {
            if (type.isInstance(packet)) {
                matched.add(type.cast(packet));
            }
        }
        return matched;
    }

    private static void assertSpawnChunkBatchSent(GameTestHelper helper, List<Object> packets, String label) {
        int startIndex = -1;
        int chunkIndex = -1;
        int finishIndex = -1;
        ClientboundChunkBatchFinishedPacket finishedPacket = null;
        for (int i = 0; i < packets.size(); i++) {
            Object packet = packets.get(i);
            if (packet instanceof ClientboundChunkBatchStartPacket && startIndex == -1) {
                startIndex = i;
            } else if (packet instanceof ClientboundLevelChunkWithLightPacket && chunkIndex == -1) {
                chunkIndex = i;
            } else if (packet instanceof ClientboundChunkBatchFinishedPacket finished && finishIndex == -1) {
                finishIndex = i;
                finishedPacket = finished;
            }
        }
        helper.assertTrue(startIndex >= 0, label + ": 应发送 ClientboundChunkBatchStartPacket");
        helper.assertTrue(chunkIndex >= 0, label + ": 应发送 ClientboundLevelChunkWithLightPacket");
        helper.assertTrue(finishIndex >= 0, label + ": 应发送 ClientboundChunkBatchFinishedPacket");
        helper.assertTrue(startIndex < chunkIndex && chunkIndex < finishIndex,
                label + ": 区块批次包顺序应为 Start -> ChunkWithLight -> Finished");
        helper.assertValueEqual(finishedPacket.batchSize(), 1,
                label + ": ClientboundChunkBatchFinishedPacket batchSize 应为 1");
    }

    private static boolean readKeepAlivePending(ServerCommonPacketListenerImpl listener) {
        try {
            Field field = ServerCommonPacketListenerImpl.class.getDeclaredField("keepAlivePending");
            field.setAccessible(true);
            return field.getBoolean(listener);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError("Failed to read keepAlivePending field", exception);
        }
    }

    private static CommandCapture runCommand(MinecraftServer server, String command) {
        List<String> messages = new ArrayList<>();
        AtomicBoolean success = new AtomicBoolean(false);
        AtomicInteger result = new AtomicInteger(0);
        CommandSource capturingSource = new CommandSource() {
            @Override
            public void sendSystemMessage(Component component) {
                messages.add(component.getString());
            }

            @Override
            public boolean acceptsSuccess() {
                return true;
            }

            @Override
            public boolean acceptsFailure() {
                return true;
            }

            @Override
            public boolean shouldInformAdmins() {
                return false;
            }
        };
        CommandSourceStack source = server.createCommandSourceStack()
                .withSource(capturingSource)
                .withCallback((ok, value) -> {
                    success.set(ok);
                    result.set(value);
                });
        server.getCommands().performPrefixedCommand(source, command);
        return new CommandCapture(success.get(), result.get(), messages);
    }

    private static ResetWorldState snapshotWorldState(MinecraftServer server) {
        ResetWorldState current = ResetWorldState.get(server);
        return new ResetWorldState(
                current.getGeneration(),
                current.isLastResetKeepInventory(),
                current.getRemainingMillis(),
                new HashMap<>(current.getPlayerGenerationsSnapshot())
        );
    }

    private static void restoreWorldState(MinecraftServer server, ResetWorldState snapshot) {
        server.getDataStorage().set(ResetWorldState.TYPE, new ResetWorldState(
                snapshot.getGeneration(),
                snapshot.isLastResetKeepInventory(),
                snapshot.getRemainingMillis(),
                new HashMap<>(snapshot.getPlayerGenerationsSnapshot())
        ));
    }

    private static void cleanupPlayersAndState(
            MinecraftServer server, List<ServerPlayer> spawned, ResetWorldState stateBackup) {
        PlayerList playerList = server.getPlayerList();
        for (ServerPlayer player : spawned) {
            if (player.containerMenu != null && player.containerMenu != player.inventoryMenu) {
                player.containerMenu = player.inventoryMenu;
            }
            if (playerList.getPlayers().contains(player) && !player.hasDisconnected()) {
                playerList.remove(player);
            }
        }
        spawned.clear();
        restoreWorldState(server, stateBackup);
    }

    private static void writeString(Path path, String content) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content, StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new AssertionError("Failed to write test file " + path, exception);
        }
    }

    private static String readString(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new AssertionError("Failed to read test file " + path, exception);
        }
    }

    private static void deleteIfExists(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException exception) {
            throw new AssertionError("Failed to delete test file " + path, exception);
        }
    }

    private record SpawnedPlayer(ServerPlayer player, EmbeddedChannel channel) {
    }

    private record CommandCapture(boolean success, int result, List<String> messages) {
        String joinedMessages() {
            return String.join("\n", messages);
        }
    }

    private record ConfigBackup(
            ResetConfig.Data data,
            boolean configExists,
            byte[] configBytes,
            boolean brokenExists,
            byte[] brokenBytes
    ) {
        static ConfigBackup capture() {
            try {
                boolean cfgExists = Files.exists(CONFIG_PATH);
                byte[] cfgBytes = cfgExists ? Files.readAllBytes(CONFIG_PATH) : null;
                boolean brkExists = Files.exists(BROKEN_CONFIG_PATH);
                byte[] brkBytes = brkExists ? Files.readAllBytes(BROKEN_CONFIG_PATH) : null;
                return new ConfigBackup(ResetConfig.snapshot(), cfgExists, cfgBytes, brkExists, brkBytes);
            } catch (IOException exception) {
                throw new AssertionError("Failed to snapshot config files", exception);
            }
        }

        void restore() {
            ResetConfig.restore(data);
            try {
                if (configExists) {
                    Files.createDirectories(CONFIG_PATH.getParent());
                    Files.write(CONFIG_PATH, configBytes);
                } else {
                    Files.deleteIfExists(CONFIG_PATH);
                }
                if (brokenExists) {
                    Files.createDirectories(BROKEN_CONFIG_PATH.getParent());
                    Files.write(BROKEN_CONFIG_PATH, brokenBytes);
                } else {
                    Files.deleteIfExists(BROKEN_CONFIG_PATH);
                }
            } catch (IOException exception) {
                throw new AssertionError("Failed to restore config files", exception);
            }
        }
    }
}
