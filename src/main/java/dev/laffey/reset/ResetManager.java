package dev.laffey.reset;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.Locale;

/**
 * Coordinates queued manual resets, periodic countdown timers, and ActionBar countdown updates.
 */
public final class ResetManager {
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long MAX_TICK_DELTA_MILLIS = 2_000L;
    private static final long CLAMPED_TICK_DELTA_MILLIS = 50L;
    private static final long DIRTY_SAVE_INTERVAL_NANOS = 5L * NANOS_PER_SECOND;

    private static PendingReset pendingReset;
    private static boolean resetting;
    private static long lastTickNano = -1L;
    private static long lastCountdownSecondShown = Long.MIN_VALUE;
    private static long lastCountdownSentNano = -1L;
    private static long lastDirtySaveNano = -1L;
    private static boolean countdownVisible;
    private static boolean registered;

    private ResetManager() {
    }

    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        ServerLifecycleEvents.SERVER_STARTING.register(server -> resetRuntimeState());
        ServerLifecycleEvents.SERVER_STARTED.register(NextWorldPrecomputer::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            NextWorldPrecomputer.onServerStopping();
            if (ResetConfig.get().periodicResetEnabled) {
                ResetWorldState.get(server).setDirty();
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> NextWorldPrecomputer.onServerStopping());
        ServerTickEvents.END_SERVER_TICK.register(ResetManager::onEndServerTick);
    }

    public static void scheduleReset(boolean keepInventory) {
        pendingReset = new PendingReset(keepInventory);
    }

    public static boolean isResetting() {
        return resetting;
    }

    public static void resetTimerToFullInterval(MinecraftServer server) {
        ResetConfig.Data config = ResetConfig.get();
        ResetWorldState state = ResetWorldState.get(server);
        state.setRemainingMillis(intervalMillis(config), true);
        resetCountdownTracking();
        lastTickNano = System.nanoTime();
        lastDirtySaveNano = lastTickNano;
        if (!config.periodicResetEnabled || !config.countdownEnabled) {
            clearCountdownOverlay(server);
        }
    }

    public static void syncTimerAfterConfigChange(MinecraftServer server) {
        ResetConfig.Data config = ResetConfig.get();
        ResetWorldState state = ResetWorldState.get(server);
        long maxMillis = intervalMillis(config);
        if (!config.periodicResetEnabled) {
            clearCountdownOverlay(server);
            resetCountdownTracking();
            lastTickNano = -1L;
            return;
        }

        if (state.getRemainingMillis() < 0L || state.getRemainingMillis() > maxMillis) {
            state.setRemainingMillis(maxMillis, true);
        }
        if (!config.countdownEnabled) {
            clearCountdownOverlay(server);
        } else {
            long remainingSeconds = (state.getRemainingMillis() + 999L) / 1000L;
            if (!shouldDisplayCountdown(config, remainingSeconds)) {
                clearCountdownOverlay(server);
            }
        }
        resetCountdownTracking();
        lastTickNano = System.nanoTime();
    }

    public static String formatCountdown(long totalSeconds) {
        long clamped = Math.max(0L, totalSeconds);
        long hours = clamped / 3600L;
        long minutes = (clamped % 3600L) / 60L;
        long seconds = clamped % 60L;
        if (hours > 0L) {
            return String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds);
    }

    public static long computeTickDeltaMillis(long elapsedNanos) {
        if (elapsedNanos < 0L) {
            return 0L;
        }
        long elapsedMillis = elapsedNanos / NANOS_PER_MILLI;
        if (elapsedMillis > MAX_TICK_DELTA_MILLIS) {
            return CLAMPED_TICK_DELTA_MILLIS;
        }
        return elapsedMillis;
    }

    public static boolean shouldDisplayCountdown(ResetConfig.Data config, long remainingSeconds) {
        if (!config.periodicResetEnabled || !config.countdownEnabled) {
            return false;
        }
        int threshold = config.countdownDisplayThresholdSeconds;
        return threshold <= 0 || remainingSeconds <= threshold;
    }

    public static Component buildCountdownMessage(long remainingSeconds) {
        long clamped = Math.max(0L, remainingSeconds);
        ChatFormatting color = clamped <= 10L ? ChatFormatting.RED : ChatFormatting.GOLD;
        return Component.literal("世界重置倒计时: " + formatCountdown(clamped)).withStyle(color);
    }

    private static void onEndServerTick(MinecraftServer server) {
        if (resetting) {
            return;
        }

        PendingReset queued = pendingReset;
        if (queued != null) {
            pendingReset = null;
            executeReset(server, queued.keepInventory());
            return;
        }

        ResetConfig.Data config = ResetConfig.get();
        if (!config.periodicResetEnabled) {
            clearCountdownOverlay(server);
            resetCountdownTracking();
            lastTickNano = -1L;
            return;
        }

        long nowNano = System.nanoTime();
        ResetWorldState state = ResetWorldState.get(server);
        if (state.getRemainingMillis() < 0L) {
            state.setRemainingMillis(intervalMillis(config), true);
            lastTickNano = nowNano;
            lastDirtySaveNano = nowNano;
            return;
        }

        if (server.getPlayerList().getPlayers().isEmpty() && config.pauseWhenEmpty) {
            lastTickNano = nowNano;
            return;
        }

        long deltaMillis = lastTickNano < 0L ? 0L : computeTickDeltaMillis(nowNano - lastTickNano);
        lastTickNano = nowNano;

        long remainingMillis = Math.max(0L, state.getRemainingMillis() - deltaMillis);
        if (remainingMillis <= 0L) {
            state.setRemainingMillis(0L, true);
            executeReset(server, config.keepInventory);
            return;
        }

        boolean markDirty = lastDirtySaveNano < 0L || (nowNano - lastDirtySaveNano) >= DIRTY_SAVE_INTERVAL_NANOS;
        state.setRemainingMillis(remainingMillis, markDirty);
        if (markDirty) {
            lastDirtySaveNano = nowNano;
        }

        long remainingSeconds = (remainingMillis + 999L) / 1000L;
        if (!shouldDisplayCountdown(config, remainingSeconds)) {
            clearCountdownOverlay(server);
            return;
        }

        if (remainingSeconds != lastCountdownSecondShown
                || lastCountdownSentNano < 0L
                || (nowNano - lastCountdownSentNano) >= NANOS_PER_SECOND) {
            Component message = buildCountdownMessage(remainingSeconds);
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                player.sendOverlayMessage(message);
            }
            lastCountdownSecondShown = remainingSeconds;
            lastCountdownSentNano = nowNano;
            countdownVisible = true;
        }
    }

    private static void executeReset(MinecraftServer server, boolean keepInventory) {
        resetting = true;
        try {
            clearCountdownOverlay(server);
            WorldResetService.resetWorld(server, keepInventory);
        } finally {
            resetting = false;
            resetCountdownTracking();
            lastTickNano = System.nanoTime();
            lastDirtySaveNano = lastTickNano;
        }
    }

    private static void clearCountdownOverlay(MinecraftServer server) {
        if (!countdownVisible) {
            return;
        }
        countdownVisible = false;
        Component empty = Component.empty();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            player.sendOverlayMessage(empty);
        }
    }

    private static void resetRuntimeState() {
        pendingReset = null;
        resetting = false;
        lastTickNano = -1L;
        lastDirtySaveNano = -1L;
        countdownVisible = false;
        resetCountdownTracking();
    }

    private static void resetCountdownTracking() {
        lastCountdownSecondShown = Long.MIN_VALUE;
        lastCountdownSentNano = -1L;
    }

    private static long intervalMillis(ResetConfig.Data config) {
        return Math.max(ResetConfig.MIN_INTERVAL_SECONDS, config.resetIntervalSeconds) * 1000L;
    }

    public record PendingReset(boolean keepInventory) {
    }
}
