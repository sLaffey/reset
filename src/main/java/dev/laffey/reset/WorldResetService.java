package dev.laffey.reset;

import dev.laffey.reset.mixin.MinecraftServerAccessor;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.clock.ServerClockManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.ServerLevelData;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Performs an in-place hot reset of all dimensions with a fresh random seed.
 */
public final class WorldResetService {
    private static final int MAX_CHUNK_DRAIN_TICKS = 2000;
    private static final String PLAYER_DAT_SUFFIX = ".dat";

    private WorldResetService() {
    }

    /**
     * Executes the 12-step world reset pipeline.
     *
     * @return the newly generated world seed
     */
    public static long resetWorld(MinecraftServer server, boolean keepInventory) {
        MinecraftServerAccessor accessor = (MinecraftServerAccessor) server;
        LevelStorageSource.LevelStorageAccess storageSource = accessor.reset$getStorageSource();
        ResetWorldState state = ResetWorldState.get(server);
        WorldGenSettings oldSettings = accessor.reset$getWorldGenSettings();
        long oldSeed = oldSettings.options().seed();

        // Step 1: Pick a strictly different random seed.
        long newSeed = nextDistinctSeed(oldSeed);

        // Step 2: Snapshot offline player UUIDs from playerdata so returning players are migrated.
        Set<UUID> diskUuids = scanPlayerDataUuids(storageSource.getLevelPath(LevelResource.PLAYER_DATA_DIR));
        state.markUnknownPlayersAsGeneration(diskUuids, state.getGeneration());

        // Step 3: Detach online players and snapshot inventory/XP if keepInventory is enabled.
        List<PlayerResetHelper.DetachedPlayerSnapshot> snapshots =
                PlayerResetHelper.detachOnlinePlayers(server, keepInventory);
        boolean playersDetached = true;

        try {
            // Step 4: Unload, drain chunk tasks, and close all active dimensions.
            Map<ResourceKey<Level>, ServerLevel> levels = accessor.reset$getLevels();
            Map<ResourceKey<Level>, ServerLevel> oldLevels = new LinkedHashMap<>(levels);
            List<ResourceKey<Level>> oldDimensionKeys = new ArrayList<>(oldLevels.keySet());

            for (Map.Entry<ResourceKey<Level>, ServerLevel> entry : oldLevels.entrySet()) {
                ServerLevel oldLevel = entry.getValue();
                ServerLevelEvents.UNLOAD.invoker().onLevelUnload(server, oldLevel);
                ServerChunkCache chunkSource = oldLevel.getChunkSource();
                chunkSource.deactivateTicketsOnClosing();
                drainChunkTasks(entry.getKey(), chunkSource);
                oldLevel.close();
            }
            levels.clear();

            // Step 5: Delete old dimension storage strictly under <world>/dimensions/.
            Path worldRoot = storageSource.getLevelPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path dimensionsRoot = worldRoot.resolve("dimensions").normalize();
            deleteDimensionData(storageSource, oldDimensionKeys, dimensionsRoot);

            // Step 6: Replace WorldGenSettings with the new seed and flush SavedDataStorage.
            WorldOptions newOptions = oldSettings.options().withSeed(OptionalLong.of(newSeed));
            WorldGenSettings newSettings = new WorldGenSettings(newOptions, oldSettings.dimensions());
            accessor.reset$setWorldGenSettings(newSettings);
            server.getDataStorage().set(WorldGenSettings.TYPE, newSettings);
            server.getDataStorage().saveAndJoin();

            // Step 7: Reset overworld game time and initialization flag so spawn/world re-initializes.
            ServerLevelData overworldData = server.getWorldData().overworldData();
            overworldData.setGameTime(0L);
            overworldData.setInitialized(false);

            // Step 8: Recreate levels, apply difficulty, prepare spawn chunks, and refresh respawn data.
            accessor.reset$createLevels();
            accessor.reset$forceDifficulty();
            accessor.reset$prepareLevels();
            accessor.reset$updateEffectiveRespawnData();

            // Step 9: Reset weather and all world clocks.
            server.setWeatherParameters(0, 0, false, false);
            resetWorldClocks(server);

            // Step 10: Advance reset generation and reset periodic timer.
            long nextRemaining = ResetConfig.get().periodicResetEnabled
                    ? Math.max(ResetConfig.MIN_INTERVAL_SECONDS, ResetConfig.get().resetIntervalSeconds) * 1000L
                    : -1L;
            state.recordReset(keepInventory, nextRemaining);

            // Step 11: Respawn detached players into the new overworld.
            ServerLevel newOverworld = server.overworld();
            PlayerResetHelper.respawnOnlinePlayers(
                    server, newOverworld, snapshots, keepInventory, state.getGeneration());
            playersDetached = false;

            // Step 12: Persist everything to disk.
            server.saveEverything(true, false, false);

            ResetMod.LOGGER.info(
                    "World reset complete: generation={}, seed={}, keepInventory={}, respawnedPlayers={}",
                    state.getGeneration(), newSeed, keepInventory, snapshots.size());
            return newSeed;
        } catch (IOException | RuntimeException exception) {
            if (playersDetached && !snapshots.isEmpty()) {
                ResetMod.LOGGER.error(
                        "World reset failed while {} online player(s) were detached! Server state may be inconsistent.",
                        snapshots.size(), exception);
            } else {
                ResetMod.LOGGER.error("World reset failed", exception);
            }
            if (exception instanceof IOException ioException) {
                throw new UncheckedIOException("Failed to reset world", ioException);
            }
            throw (RuntimeException) exception;
        }
    }

    private static long nextDistinctSeed(long oldSeed) {
        long candidate = WorldOptions.randomSeed();
        while (candidate == oldSeed) {
            candidate = WorldOptions.randomSeed();
        }
        return candidate;
    }

    private static Set<UUID> scanPlayerDataUuids(Path playerDataDir) {
        Set<UUID> uuids = new HashSet<>();
        if (!Files.isDirectory(playerDataDir)) {
            return uuids;
        }
        try (Stream<Path> entries = Files.list(playerDataDir)) {
            entries.forEach(entry -> {
                if (!Files.isRegularFile(entry)) {
                    return;
                }
                String name = entry.getFileName().toString();
                if (!name.endsWith(PLAYER_DAT_SUFFIX)) {
                    return;
                }
                String rawUuid = name.substring(0, name.length() - PLAYER_DAT_SUFFIX.length());
                try {
                    uuids.add(UUID.fromString(rawUuid));
                } catch (IllegalArgumentException ignored) {
                    // Ignore non-UUID .dat files.
                }
            });
        } catch (IOException exception) {
            ResetMod.LOGGER.warn("Failed to scan player data directory {}", playerDataDir, exception);
        }
        return uuids;
    }

    private static void drainChunkTasks(ResourceKey<Level> dimensionKey, ServerChunkCache chunkSource) {
        int ticks = 0;
        while (chunkSource.chunkMap.hasWork() && ticks < MAX_CHUNK_DRAIN_TICKS) {
            chunkSource.tick(() -> true, false);
            ticks++;
        }
        if (chunkSource.chunkMap.hasWork()) {
            ResetMod.LOGGER.warn(
                    "Chunk map for {} still reported pending work after {} drain ticks",
                    dimensionKey.identifier(), ticks);
        }
    }

    private static void deleteDimensionData(
            LevelStorageSource.LevelStorageAccess storageSource,
            List<ResourceKey<Level>> dimensionKeys,
            Path dimensionsRoot
    ) throws IOException {
        for (ResourceKey<Level> dimKey : dimensionKeys) {
            Path dimensionPath = storageSource.getDimensionPath(dimKey).toAbsolutePath().normalize();
            deleteIfInside(dimensionPath, dimensionsRoot);
        }
        if (Files.isDirectory(dimensionsRoot)) {
            deleteRecursively(dimensionsRoot, false);
        }
    }

    private static void deleteIfInside(Path target, Path allowedRoot) throws IOException {
        if (!target.startsWith(allowedRoot) || target.equals(allowedRoot)) {
            ResetMod.LOGGER.warn("Skipping deletion of {} because it is not strictly inside {}", target, allowedRoot);
            return;
        }
        if (Files.exists(target)) {
            deleteRecursively(target, true);
        }
    }

    private static void deleteRecursively(Path root, boolean deleteRoot) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                if (deleteRoot || !dir.equals(root)) {
                    Files.deleteIfExists(dir);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void resetWorldClocks(MinecraftServer server) {
        ServerClockManager clockManager = server.clockManager();
        server.registryAccess()
                .lookupOrThrow(Registries.WORLD_CLOCK)
                .listElements()
                .forEach(holder -> {
                    clockManager.setTotalTicks(holder, 0L);
                    clockManager.setPaused(holder, false);
                    clockManager.setRate(holder, 1.0f);
                });
    }
}
