package dev.laffey.reset.mixin;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.network.PlayerChunkSender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes chunk queue state on {@link PlayerChunkSender} so stale chunks can be dropped on reset.
 */
@Mixin(PlayerChunkSender.class)
public interface PlayerChunkSenderAccessor {
    @Accessor("pendingChunks")
    LongSet reset$getPendingChunks();

    @Accessor("unacknowledgedBatches")
    int reset$getUnacknowledgedBatches();

    @Accessor("unacknowledgedBatches")
    void reset$setUnacknowledgedBatches(int value);
}
