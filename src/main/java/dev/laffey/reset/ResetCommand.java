package dev.laffey.reset;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.BooleanArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import java.util.Locale;

/**
 * Registers the op-only {@code /reset} command tree.
 */
public final class ResetCommand {
    private static boolean registered;

    private ResetCommand() {
    }

    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                registerCommands(dispatcher));
    }

    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("reset")
                .requires(Commands.hasPermission(CommandPermissionLevels.LEVEL_GAMEMASTERS))
                .then(Commands.literal("status")
                        .executes(ResetCommand::status))
                .then(Commands.literal("now")
                        .executes(context -> scheduleNow(context, ResetConfig.get().keepInventory))
                        .then(Commands.argument("keepInventory", BooleanArgument.bool())
                                .executes(context -> scheduleNow(
                                        context, BooleanArgument.getBool(context, "keepInventory")))))
                .then(Commands.literal("keepInventory")
                        .then(Commands.argument("value", BooleanArgument.bool())
                                .executes(ResetCommand::setKeepInventory)))
                .then(Commands.literal("periodic")
                        .then(Commands.argument("value", BooleanArgument.bool())
                                .executes(ResetCommand::setPeriodic)))
                .then(Commands.literal("interval")
                        .then(Commands.argument("seconds", IntegerArgument.integer(
                                        ResetConfig.MIN_INTERVAL_SECONDS, ResetConfig.MAX_INTERVAL_SECONDS))
                                .executes(ResetCommand::setInterval)))
                .then(Commands.literal("pauseWhenEmpty")
                        .then(Commands.argument("value", BooleanArgument.bool())
                                .executes(ResetCommand::setPauseWhenEmpty)))
                .then(Commands.literal("countdown")
                        .then(Commands.argument("value", BooleanArgument.bool())
                                .executes(ResetCommand::setCountdown)))
                .then(Commands.literal("countdownThreshold")
                        .then(Commands.argument("seconds", IntegerArgument.integer(
                                        ResetConfig.MIN_COUNTDOWN_THRESHOLD_SECONDS,
                                        ResetConfig.MAX_COUNTDOWN_THRESHOLD_SECONDS))
                                .executes(ResetCommand::setCountdownThreshold)))
                .then(Commands.literal("timer")
                        .then(Commands.literal("reset")
                                .executes(ResetCommand::resetTimer)))
                .then(Commands.literal("reload")
                        .executes(ResetCommand::reload)));
    }

    private static int status(CommandContext<CommandSourceStack> context) {
        MinecraftServer server = context.getSource().getServer();
        ResetConfig.Data config = ResetConfig.get();
        ResetWorldState state = ResetWorldState.get(server);
        long seed = server.getWorldGenSettings().options().seed();
        long remainingSeconds = state.getRemainingMillis() >= 0L
                ? (state.getRemainingMillis() + 999L) / 1000L
                : config.resetIntervalSeconds;
        String text = String.format(Locale.ROOT,
                "reset 状态: generation=%d | seed=%d | keepInventory=%s | periodic=%s | interval=%ds | remaining=%s | pauseWhenEmpty=%s | countdown=%s | countdownThreshold=%ds",
                state.getGeneration(),
                seed,
                config.keepInventory,
                config.periodicResetEnabled,
                config.resetIntervalSeconds,
                ResetManager.formatCountdown(remainingSeconds),
                config.pauseWhenEmpty,
                config.countdownEnabled,
                config.countdownDisplayThresholdSeconds);
        context.getSource().sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static int scheduleNow(CommandContext<CommandSourceStack> context, boolean keepInventory) {
        if (ResetManager.isResetting()) {
            context.getSource().sendFailure(Component.literal("世界重置正在进行中，请稍后再试"));
            return 0;
        }
        ResetManager.scheduleReset(keepInventory);
        context.getSource().sendSuccess(() -> Component.literal(
                "已安排世界重置 (keepInventory=" + keepInventory + ")，将在本 Tick 结束后执行"), true);
        return 1;
    }

    private static int setKeepInventory(CommandContext<CommandSourceStack> context) {
        boolean value = BooleanArgument.getBool(context, "value");
        ResetConfig.update(config -> config.keepInventory = value);
        context.getSource().sendSuccess(() -> Component.literal("reset.keepInventory 已设置为 " + value), true);
        return 1;
    }

    private static int setPeriodic(CommandContext<CommandSourceStack> context) {
        boolean value = BooleanArgument.getBool(context, "value");
        ResetConfig.update(config -> config.periodicResetEnabled = value);
        ResetManager.syncTimerAfterConfigChange(context.getSource().getServer());
        context.getSource().sendSuccess(() -> Component.literal("reset.periodicResetEnabled 已设置为 " + value), true);
        return 1;
    }

    private static int setInterval(CommandContext<CommandSourceStack> context) {
        int seconds = IntegerArgument.getInteger(context, "seconds");
        ResetConfig.update(config -> config.resetIntervalSeconds = seconds);
        if (ResetConfig.get().periodicResetEnabled) {
            ResetManager.resetTimerToFullInterval(context.getSource().getServer());
        } else {
            ResetManager.syncTimerAfterConfigChange(context.getSource().getServer());
        }
        context.getSource().sendSuccess(() -> Component.literal(
                "reset.resetIntervalSeconds 已设置为 " + seconds + "s"), true);
        return 1;
    }

    private static int setPauseWhenEmpty(CommandContext<CommandSourceStack> context) {
        boolean value = BooleanArgument.getBool(context, "value");
        ResetConfig.update(config -> config.pauseWhenEmpty = value);
        context.getSource().sendSuccess(() -> Component.literal("reset.pauseWhenEmpty 已设置为 " + value), true);
        return 1;
    }

    private static int setCountdown(CommandContext<CommandSourceStack> context) {
        boolean value = BooleanArgument.getBool(context, "value");
        ResetConfig.update(config -> config.countdownEnabled = value);
        ResetManager.syncTimerAfterConfigChange(context.getSource().getServer());
        context.getSource().sendSuccess(() -> Component.literal("reset.countdownEnabled 已设置为 " + value), true);
        return 1;
    }

    private static int setCountdownThreshold(CommandContext<CommandSourceStack> context) {
        int seconds = IntegerArgument.getInteger(context, "seconds");
        ResetConfig.update(config -> config.countdownDisplayThresholdSeconds = seconds);
        ResetManager.syncTimerAfterConfigChange(context.getSource().getServer());
        context.getSource().sendSuccess(() -> Component.literal(
                "reset.countdownDisplayThresholdSeconds 已设置为 " + seconds + "s"), true);
        return 1;
    }

    private static int resetTimer(CommandContext<CommandSourceStack> context) {
        ResetManager.resetTimerToFullInterval(context.getSource().getServer());
        int interval = ResetConfig.get().resetIntervalSeconds;
        context.getSource().sendSuccess(() -> Component.literal(
                "reset 倒计时已重置为 " + ResetManager.formatCountdown(interval) + " (" + interval + "s)"), true);
        return 1;
    }

    private static int reload(CommandContext<CommandSourceStack> context) {
        boolean ok = ResetConfig.reload();
        if (ok) {
            ResetManager.syncTimerAfterConfigChange(context.getSource().getServer());
            context.getSource().sendSuccess(() -> Component.literal("reset 配置已重新加载"), true);
            return 1;
        }
        context.getSource().sendFailure(Component.literal(
                "reset 配置文件损坏，已备份为 config/reset.json.broken，继续沿用当前配置，当前有效配置已写回 config/reset.json"));
        return 0;
    }
}
