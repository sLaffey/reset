package dev.laffey.reset;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseColumn;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Precomputes noise states, structure placement states, and a candidate dry overworld spawn
 * for the next world reset seed on a low-priority background daemon thread.
 */
public final class NextWorldPrecomputer {
    private static final int SPAWN_SEARCH_STEP = 16;
    private static final int SPAWN_SEARCH_MAX_RING = 8; // 8 * 16 = 128 blocks radius
    private static final long CONSUME_TIMEOUT_MILLIS = 1_500L;

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "reset-precompute");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });

    private static final AtomicLong EPOCH = new AtomicLong();
    private static final AtomicReference<PrecomputedWorld> READY = new AtomicReference<>();
    private static final AtomicReference<CompletableFuture<PrecomputedWorld>> IN_FLIGHT = new AtomicReference<>();

    private NextWorldPrecomputer() {
    }

    public static void onServerStarted(MinecraftServer server) {
        EPOCH.incrementAndGet();
        schedulePrecompute(server, server.getWorldGenSettings().options().seed());
    }

    public static void onServerStopping() {
        EPOCH.incrementAndGet();
        CompletableFuture<PrecomputedWorld> previous = IN_FLIGHT.getAndSet(null);
        if (previous != null) {
            previous.cancel(true);
        }
        READY.set(null);
    }

    public static void schedulePrecompute(MinecraftServer server, long currentSeed) {
        CompletableFuture<PrecomputedWorld> previous = IN_FLIGHT.getAndSet(null);
        if (previous != null) {
            previous.cancel(true);
        }
        READY.set(null);

        long myEpoch = EPOCH.incrementAndGet();
        RegistryAccess registryAccess = server.registryAccess();
        WorldDimensions worldDimensions = server.getWorldGenSettings().dimensions();
        long nextSeed = WorldResetService.nextDistinctSeed(currentSeed);

        CompletableFuture<PrecomputedWorld> future = CompletableFuture.supplyAsync(() -> {
            if (EPOCH.get() != myEpoch || Thread.currentThread().isInterrupted()) {
                return null;
            }
            long startNanos = System.nanoTime();
            try {
                PrecomputedWorld result = compute(registryAccess, worldDimensions, nextSeed);
                if (EPOCH.get() == myEpoch) {
                    READY.set(result);
                    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
                    ResetMod.LOGGER.info(
                            "Precomputed next world (seed={}, spawn={}) in {} ms",
                            result.seed(), result.overworldSpawnPos(), elapsedMs);
                }
                return result;
            } catch (Throwable throwable) {
                ResetMod.LOGGER.warn("Failed to precompute next world (seed={})", nextSeed, throwable);
                return null;
            }
        }, EXECUTOR);

        if (EPOCH.get() == myEpoch) {
            IN_FLIGHT.set(future);
            future.whenComplete((ignored, error) -> IN_FLIGHT.compareAndSet(future, null));
        } else {
            future.cancel(true);
        }
    }

    public static PrecomputedWorld computeSynchronously(MinecraftServer server, long currentSeed) {
        long nextSeed = WorldResetService.nextDistinctSeed(currentSeed);
        return compute(server.registryAccess(), server.getWorldGenSettings().dimensions(), nextSeed);
    }

    public static PrecomputedWorld consumeIfValid(long currentSeed) {
        PrecomputedWorld cached = READY.getAndSet(null);
        if (cached != null && cached.seed() != currentSeed) {
            return cached;
        }

        CompletableFuture<PrecomputedWorld> future = IN_FLIGHT.get();
        if (future != null && !future.isCancelled()) {
            try {
                PrecomputedWorld awaited = future.get(CONSUME_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                if (awaited != null && awaited.seed() != currentSeed) {
                    READY.set(null);
                    return awaited;
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (TimeoutException | ExecutionException | CancellationException exception) {
                ResetMod.LOGGER.warn("Timed out or failed while waiting for precomputed next world", exception);
            }
        }
        return null;
    }

    public static PrecomputedWorld compute(
            RegistryAccess registryAccess,
            WorldDimensions worldDimensions,
            long seed
    ) {
        HolderGetter<NormalNoise> noiseGetter = registryAccess.lookupOrThrow(Registries.NOISE);
        HolderLookup<StructureSet> structureSetLookup = registryAccess.lookupOrThrow(Registries.STRUCTURE_SET);

        Map<ResourceKey<Level>, PrecomputedDimension> dimensionsMap = new LinkedHashMap<>();
        ChunkGenerator overworldGenerator = null;
        RandomState overworldRandomState = null;
        LevelHeightAccessor overworldHeightAccessor = null;

        for (Map.Entry<ResourceKey<LevelStem>, LevelStem> entry : worldDimensions.dimensions().entrySet()) {
            ResourceKey<LevelStem> stemKey = entry.getKey();
            LevelStem stem = entry.getValue();
            ResourceKey<Level> levelKey = ResourceKey.create(Registries.DIMENSION, stemKey.identifier());

            DimensionType dimType = stem.type().value();
            LevelHeightAccessor heightAccessor = LevelHeightAccessor.create(dimType.minY(), dimType.height());
            RandomState randomState = RandomState.createForGenerator(
                    noiseGetter, seed, stem.generator(), heightAccessor);
            ChunkGeneratorStructureState structureState = stem.generator().createState(
                    structureSetLookup, randomState, seed);

            dimensionsMap.put(levelKey, new PrecomputedDimension(randomState, structureState));

            if (Level.OVERWORLD.equals(levelKey)) {
                overworldGenerator = stem.generator();
                overworldRandomState = randomState;
                overworldHeightAccessor = heightAccessor;
            }
        }

        BlockPos spawnPos = BlockPos.ZERO;
        if (overworldGenerator != null && overworldRandomState != null && overworldHeightAccessor != null) {
            spawnPos = findCandidateOverworldSpawn(
                    overworldGenerator, overworldRandomState, overworldHeightAccessor);
        }

        return new PrecomputedWorld(seed, Map.copyOf(dimensionsMap), spawnPos);
    }

    private static BlockPos findCandidateOverworldSpawn(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor
    ) {
        ChunkPos origin = generator.getOrigin(randomState);
        int centerX = origin.getMiddleBlockX();
        int centerZ = origin.getMiddleBlockZ();
        int seaLevel = generator.getSeaLevel();
        int minDryY = seaLevel - 2;

        int centerTopY = generator.getFirstOccupiedHeight(
                centerX, centerZ, Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, randomState);
        if (isDryLandColumn(generator, randomState, heightAccessor, centerX, centerZ, centerTopY, minDryY)) {
            return new BlockPos(centerX, centerTopY + 1, centerZ);
        }

        for (int ring = 1; ring <= SPAWN_SEARCH_MAX_RING; ring++) {
            for (int dz = -ring; dz <= ring; dz++) {
                for (int dx = -ring; dx <= ring; dx++) {
                    if (Math.abs(dx) != ring && Math.abs(dz) != ring) {
                        continue;
                    }
                    int x = centerX + dx * SPAWN_SEARCH_STEP;
                    int z = centerZ + dz * SPAWN_SEARCH_STEP;
                    int topY = generator.getFirstOccupiedHeight(
                            x, z, Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, randomState);
                    if (isDryLandColumn(generator, randomState, heightAccessor, x, z, topY, minDryY)) {
                        return new BlockPos(x, topY + 1, z);
                    }
                }
            }
        }

        return new BlockPos(centerX, Math.max(seaLevel + 1, centerTopY + 1), centerZ);
    }

    private static boolean isDryLandColumn(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            int x,
            int z,
            int topY,
            int minDryY
    ) {
        if (topY < minDryY) {
            return false;
        }
        NoiseColumn column = generator.getBaseColumn(x, z, heightAccessor, randomState);
        BlockState state = column.getBlock(topY);
        return state != null && !state.isAir() && state.getFluidState().isEmpty();
    }

    public record PrecomputedDimension(
            RandomState randomState,
            ChunkGeneratorStructureState structureState
    ) {
    }

    public record PrecomputedWorld(
            long seed,
            Map<ResourceKey<Level>, PrecomputedDimension> dimensions,
            BlockPos overworldSpawnPos
    ) {
    }
}
