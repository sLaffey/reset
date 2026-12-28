package dev.laffey.reset.mixin;

import dev.laffey.reset.WorldResetService;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Skips saving old entities when closing dimensions that are being discarded by a hot reset.
 */
@Mixin(PersistentEntitySectionManager.class)
public abstract class PersistentEntitySectionManagerMixin {
    @Redirect(
            method = "close",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;saveAll()V"
            )
    )
    private void reset$skipSaveAllWhenDiscarding(PersistentEntitySectionManager<?> instance) {
        if (WorldResetService.isDiscardingOldLevels()) {
            return;
        }
        instance.saveAll();
    }
}
