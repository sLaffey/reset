package dev.laffey.reset.mixin;

import dev.laffey.reset.WorldResetService;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Skips flushing dimension saved data when closing dimensions that are being discarded by a hot reset.
 */
@Mixin(SavedDataStorage.class)
public abstract class SavedDataStorageMixin {
    @Redirect(
            method = "close",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/storage/SavedDataStorage;saveAndJoin()V"
            )
    )
    private void reset$skipSaveAndJoinWhenDiscarding(SavedDataStorage instance) {
        if (WorldResetService.isDiscardingOldLevels()) {
            return;
        }
        instance.saveAndJoin();
    }
}
