package dev.laffey.reset.mixin;

import dev.laffey.reset.NextWorldPrecomputer;
import dev.laffey.reset.WorldResetService;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Reuses precomputed {@link RandomState} and {@link ChunkGeneratorStructureState} instances during hot resets.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow
    @Final
    private ServerLevel level;

    @Redirect(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/RandomState;createForGenerator(Lnet/minecraft/core/HolderGetter;JLnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/world/level/LevelHeightAccessor;)Lnet/minecraft/world/level/levelgen/RandomState;"
            )
    )
    private RandomState reset$usePrecomputedRandomState(
            HolderGetter<NormalNoise> noiseGetter,
            long seed,
            ChunkGenerator generator,
            LevelHeightAccessor heightAccessor
    ) {
        NextWorldPrecomputer.PrecomputedWorld precomputed = WorldResetService.getActivePrecomputed();
        if (precomputed != null && precomputed.seed() == seed) {
            NextWorldPrecomputer.PrecomputedDimension dim = precomputed.dimensions().get(this.level.dimension());
            if (dim != null && dim.randomState() != null) {
                return dim.randomState();
            }
        }
        return RandomState.createForGenerator(noiseGetter, seed, generator, heightAccessor);
    }

    @Redirect(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/ChunkGenerator;createState(Lnet/minecraft/core/HolderLookup;Lnet/minecraft/world/level/levelgen/RandomState;J)Lnet/minecraft/world/level/chunk/ChunkGeneratorStructureState;"
            )
    )
    private ChunkGeneratorStructureState reset$usePrecomputedStructureState(
            ChunkGenerator generator,
            HolderLookup<StructureSet> structureSetLookup,
            RandomState randomState,
            long seed
    ) {
        NextWorldPrecomputer.PrecomputedWorld precomputed = WorldResetService.getActivePrecomputed();
        if (precomputed != null && precomputed.seed() == seed) {
            NextWorldPrecomputer.PrecomputedDimension dim = precomputed.dimensions().get(this.level.dimension());
            if (dim != null && dim.structureState() != null) {
                return dim.structureState();
            }
        }
        return generator.createState(structureSetLookup, randomState, seed);
    }
}
