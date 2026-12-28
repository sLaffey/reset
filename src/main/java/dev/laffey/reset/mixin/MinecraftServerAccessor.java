package dev.laffey.reset.mixin;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Map;

/**
 * Exposes internal {@link MinecraftServer} fields and lifecycle methods needed for hot world resets.
 */
@Mixin(MinecraftServer.class)
public interface MinecraftServerAccessor {
    @Accessor("levels")
    Map<ResourceKey<Level>, ServerLevel> reset$getLevels();

    @Accessor("worldGenSettings")
    WorldGenSettings reset$getWorldGenSettings();

    @Mutable
    @Accessor("worldGenSettings")
    void reset$setWorldGenSettings(WorldGenSettings worldGenSettings);

    @Accessor("storageSource")
    LevelStorageSource.LevelStorageAccess reset$getStorageSource();

    @Invoker("createLevels")
    void reset$createLevels();

    @Invoker("forceDifficulty")
    void reset$forceDifficulty();

    @Invoker("prepareLevels")
    void reset$prepareLevels();

    @Invoker("updateEffectiveRespawnData")
    void reset$updateEffectiveRespawnData();
}
