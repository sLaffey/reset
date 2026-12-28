package dev.laffey.reset;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Persists world reset generation, timer state, and per-player reset generations in {@code SavedData}.
 */
public final class ResetWorldState extends SavedData {
    public static final Codec<ResetWorldState> CODEC = RecordCodecBuilder.create(
            instance -> instance.group(
                    Codec.INT.optionalFieldOf("generation", 0)
                            .forGetter(ResetWorldState::getGeneration),
                    Codec.BOOL.optionalFieldOf("lastResetKeepInventory", false)
                            .forGetter(ResetWorldState::isLastResetKeepInventory),
                    Codec.LONG.optionalFieldOf("remainingMillis", -1L)
                            .forGetter(ResetWorldState::getRemainingMillis),
                    Codec.unboundedMap(UUIDUtil.STRING_CODEC, Codec.INT)
                            .optionalFieldOf("playerGenerations", Map.of())
                            .forGetter(ResetWorldState::getPlayerGenerationsSnapshot)
            ).apply(instance, ResetWorldState::new)
    );

    public static final SavedDataType<ResetWorldState> TYPE = new SavedDataType<>(
            ResetMod.id("state"),
            ResetWorldState::new,
            CODEC,
            DataFixTypes.LEVEL
    );

    private int generation;
    private boolean lastResetKeepInventory;
    private long remainingMillis;
    private final Map<UUID, Integer> playerGenerations;

    public ResetWorldState() {
        this(0, false, -1L, Map.of());
    }

    public ResetWorldState(int generation, boolean lastResetKeepInventory, long remainingMillis, Map<UUID, Integer> playerGenerations) {
        this.generation = generation;
        this.lastResetKeepInventory = lastResetKeepInventory;
        this.remainingMillis = remainingMillis;
        this.playerGenerations = new HashMap<>(playerGenerations);
    }

    public static ResetWorldState get(MinecraftServer server) {
        return server.getDataStorage().computeIfAbsent(TYPE);
    }

    public int getGeneration() {
        return this.generation;
    }

    public boolean isLastResetKeepInventory() {
        return this.lastResetKeepInventory;
    }

    public long getRemainingMillis() {
        return this.remainingMillis;
    }

    public void setRemainingMillis(long remainingMillis, boolean markDirty) {
        this.remainingMillis = remainingMillis;
        if (markDirty) {
            setDirty();
        }
    }

    public Integer getPlayerGeneration(UUID uuid) {
        return this.playerGenerations.get(uuid);
    }

    public Map<UUID, Integer> getPlayerGenerationsSnapshot() {
        return Collections.unmodifiableMap(new HashMap<>(this.playerGenerations));
    }

    public void recordReset(boolean keepInventory, long nextRemainingMillis) {
        this.generation++;
        this.lastResetKeepInventory = keepInventory;
        this.remainingMillis = nextRemainingMillis;
        setDirty();
    }

    public void markPlayerGeneration(UUID uuid, int gen) {
        Integer previous = this.playerGenerations.put(uuid, gen);
        if (previous == null || previous != gen) {
            setDirty();
        }
    }

    public void markUnknownPlayersAsGeneration(Collection<UUID> uuids, int gen) {
        boolean changed = false;
        for (UUID uuid : uuids) {
            if (!this.playerGenerations.containsKey(uuid)) {
                this.playerGenerations.put(uuid, gen);
                changed = true;
            }
        }
        if (changed) {
            setDirty();
        }
    }
}
