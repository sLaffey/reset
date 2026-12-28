package dev.laffey.reset;

import com.mojang.authlib.GameProfile;
import dev.laffey.reset.mixin.MinecraftServerAccessor;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.clock.ServerClockManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.storage.LevelData;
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
 * Performs a fast in-place hot reset of all dimensions using precomputed worldgen state
 * and two-phase player respawn.
 */
public final class WorldResetService {
    private static final String PLAYER_DAT_SUFFIX = ".dat";
    private static final ThreadLocal<Boolean> DISCARDING_OLD_LEVELS = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<NextWorldPrecomputer.PrecomputedWorld> ACTIVE_PRECOMPUTED = new ThreadLocal<>();

    private WorldResetService() {
    }

    public static boolean isDiscardingOldLevels() {
        return DISCARDING_OLD_LEVELS.get();
    }

    public static NextWorldPrecomputer.PrecomputedWorld getActivePrecomputed() {
        return ACTIVE_PRECOMPUTED.get();
    }

    /**
     * Executes the fast hot world reset pipeline.
     *
     * @return the newly generated world seed
     */
    public static long resetWorld(MinecraftServer server, boolean keepInventory) {
        long startNanos = System.nanoTime();
        MinecraftServerAccessor accessor = (MinecraftServerAccessor) server;
        LevelStorageSource.LevelStorageAccess storageSource = accessor.reset$getStorageSource();
        ResetWorldState state = ResetWorldState.get(server);
        WorldGenSettings oldSettings = accessor.reset$getWorldGenSettings();
        long oldSeed = oldSettings.options().seed();

        // Step 1-2: Reuse precomputed next world state or compute synchronously as fallback.
        NextWorldPrecomputer.PrecomputedWorld precomputed = NextWorldPrecomputer.consumeIfValid(oldSeed);
        if (precomputed == null) {
            try {
                precomputed = NextWorldPrecomputer.computeSynchronously(server, oldSeed);
            } catch (RuntimeException exception) {
                ResetMod.LOGGER.warn("Synchronous precompute fallback failed; continuing without cache", exception);
            }
        }
        long newSeed = precomputed != null ? precomputed.seed() : nextDistinctSeed(oldSeed);

        // Step 3: Snapshot offline player UUIDs from playerdata so returning players are migrated.
        Set<UUID> diskUuids = scanPlayerDataUuids(storageSource.getLevelPath(LevelResource.PLAYER_DATA_DIR));
        state.markUnknownPlayersAsGeneration(diskUuids, state.getGeneration());

        // Step 4: Phase 1 detach — flush standard "Loading terrain" screen immediately.
        List<PlayerResetHelper.DetachedPlayerSnapshot> snapshots =
                PlayerResetHelper.detachOnlinePlayers(server, keepInventory);
        boolean playersDetached = true;

        try {
            // Step 5: Close all old dimensions without flushing discarded chunks/entities/saved data.
            Map<ResourceKey<Level>, ServerLevel> levels = accessor.reset$getLevels();
            Map<ResourceKey<Level>, ServerLevel> oldLevels = new LinkedHashMap<>(levels);
            List<ResourceKey<Level>> oldDimensionKeys = new ArrayList<>(oldLevels.keySet());

            DISCARDING_OLD_LEVELS.set(true);
            try {
                for (ServerLevel oldLevel : oldLevels.values()) {
                    ServerLevelEvents.UNLOAD.invoker().onLevelUnload(server, oldLevel);
                    ServerChunkCache chunkSource = oldLevel.getChunkSource();
                    chunkSource.deactivateTicketsOnClosing();
                    oldLevel.close();
                }
            } finally {
                DISCARDING_OLD_LEVELS.set(false);
            }
            levels.clear();

            // Step 6: Delete old dimension storage strictly under <world>/dimensions/.
            Path worldRoot = storageSource.getLevelPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path dimensionsRoot = worldRoot.resolve("dimensions").normalize();
            deleteDimensionData(storageSource, oldDimensionKeys, dimensionsRoot);

            // Step 7: Replace WorldGenSettings with the new seed and flush SavedDataStorage.
            WorldOptions newOptions = oldSettings.options().withSeed(OptionalLong.of(newSeed));
            WorldGenSettings newSettings = new WorldGenSettings(newOptions, oldSettings.dimensions());
            accessor.reset$setWorldGenSettings(newSettings);
            server.getDataStorage().set(WorldGenSettings.TYPE, newSettings);
            server.getDataStorage().saveAndJoin();

            // Step 8: Reset overworld time and apply precomputed spawn if available.
            ServerLevelData overworldData = server.getWorldData().overworldData();
            overworldData.setGameTime(0L);
            if (precomputed != null) {
                overworldData.setSpawn(LevelData.RespawnData.of(
                        Level.OVERWORLD, precomputed.overworldSpawnPos(), 0.0f, 0.0f));
                overworldData.setInitialized(true);
            } else {
                overworldData.setInitialized(false);
            }

            // Step 9: Recreate levels with precomputed RandomState/StructureState active on this thread.
            ACTIVE_PRECOMPUTED.set(precomputed);
            try {
                accessor.reset$createLevels();
                accessor.reset$forceDifficulty();
                accessor.reset$prepareLevels();
                accessor.reset$updateEffectiveRespawnData();
            } finally {
                ACTIVE_PRECOMPUTED.remove();
            }

            // Step 10: Load only the spawn chunk and refine spawn Y against the real surface heightmap.
            ServerLevel newOverworld = server.overworld();
            BlockPos candidate = newOverworld.getRespawnData().pos();
            LevelChunk spawnChunk = newOverworld.getChunk(candidate.getX() >> 4, candidate.getZ() >> 4);
            BlockPos finalSpawnPos = refineSpawnPosInChunk(newOverworld, spawnChunk, candidate);
            overworldData.setSpawn(LevelData.RespawnData.of(Level.OVERWORLD, finalSpawnPos, 0.0f, 0.0f));
            accessor.reset$updateEffectiveRespawnData();

            // Step 11: Reset weather and all world clocks.
            server.setWeatherParameters(0, 0, false, false);
            resetWorldClocks(server);

            // Step 12: Advance reset generation and reset periodic timer.
            long nextRemaining = ResetConfig.get().periodicResetEnabled
                    ? Math.max(ResetConfig.MIN_INTERVAL_SECONDS, ResetConfig.get().resetIntervalSeconds) * 1000L
                    : -1L;
            state.recordReset(keepInventory, nextRemaining);

            // Step 13: Phase 2 respawn — push spawn chunk batch immediately and refresh keep-alive.
            PlayerResetHelper.respawnOnlinePlayers(
                    server, newOverworld, spawnChunk, snapshots, keepInventory, state.getGeneration());
            playersDetached = false;

            // Step 14: Lightweight metadata save without full chunk region compression.
            GameProfile spProfile = server.getSingleplayerProfile();
            storageSource.saveDataTag(server.getWorldData(), spProfile == null ? null : spProfile.id());
            server.getDataStorage().saveAndJoin();
            server.getPlayerList().saveAll();

            // Step 15: Schedule background precomputation for the following reset.
            NextWorldPrecomputer.schedulePrecompute(server, newSeed);

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            ResetMod.LOGGER.info(
                    "World reset complete: generation={}, seed={}, keepInventory={}, respawnedPlayers={}, elapsedMs={}",
                    state.getGeneration(), newSeed, keepInventory, snapshots.size(), elapsedMs);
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

    public static long nextDistinctSeed(long oldSeed) {
        long candidate = WorldOptions.randomSeed();
        while (candidate == oldSeed) {
            candidate = WorldOptions.randomSeed();
        }
        return candidate;
    }

    private static BlockPos refineSpawnPosInChunk(ServerLevel level, LevelChunk chunk, BlockPos candidate) {
        int candidateLocalX = candidate.getX() & 15;
        int candidateLocalZ = candidate.getZ() & 15;
        int candidateY = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, candidateLocalX, candidateLocalZ) + 1;
        if (isSafeStandSpot(level, chunk, candidate.getX(), candidateY, candidate.getZ())) {
            return new BlockPos(candidate.getX(), candidateY, candidate.getZ());
        }

        int minBlockX = chunk.getPos().getMinBlockX();
        int minBlockZ = chunk.getPos().getMinBlockZ();
        for (int localZ = 0; localZ < 16; localZ++) {
            for (int localX = 0; localX < 16; localX++) {
                int worldX = minBlockX + localX;
                int worldZ = minBlockZ + localZ;
                int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, localX, localZ) + 1;
                if (isSafeStandSpot(level, chunk, worldX, y, worldZ)) {
                    return new BlockPos(worldX, y, worldZ);
                }
            }
        }

        int fallbackY = Math.max(level.getSeaLevel() + 1, candidateY);
        return new BlockPos(candidate.getX(), fallbackY, candidate.getZ());
    }

    private static boolean isSafeStandSpot(
            ServerLevel level,
            LevelChunk chunk,
            int worldX,
            int y,
            int worldZ
    ) {
        int minY = level.getMinY();
        int maxExclusiveY = minY + level.getHeight();
        if (y - 1 < minY || y + 1 >= maxExclusiveY) {
            return false;
        }
        BlockPos belowPos = new BlockPos(worldX, y - 1, worldZ);
        BlockPos feetPos = new BlockPos(worldX, y, worldZ);
        BlockPos headPos = new BlockPos(worldX, y + 1, worldZ);
        BlockState below = chunk.getBlockState(belowPos);
        BlockState feet = chunk.getBlockState(feetPos);
        BlockState head = chunk.getBlockState(headPos);
        return !below.isAir()
                && below.getFluidState().isEmpty()
                && !below.getCollisionShape(level, belowPos).isEmpty()
                && feet.getFluidState().isEmpty()
                && feet.getCollisionShape(level, feetPos).isEmpty()
                && head.getFluidState().isEmpty()
                && head.getCollisionShape(level, headPos).isEmpty();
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
