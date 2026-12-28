package dev.laffey.reset.mixin;

import dev.laffey.reset.WorldResetService;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Skips flushing old chunks to disk when closing dimensions that are being discarded by a hot reset.
 */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheMixin {
    @Redirect(
            method = "close",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerChunkCache;save(Z)V"
            )
    )
    private void reset$skipSaveWhenDiscarding(ServerChunkCache instance, boolean flush) {
        if (WorldResetService.isDiscardingOldLevels()) {
            return;
        }
        instance.save(flush);
    }
}
