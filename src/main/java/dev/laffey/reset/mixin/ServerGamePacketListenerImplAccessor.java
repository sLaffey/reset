package dev.laffey.reset.mixin;

import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Exposes the private respawn load-timer helper on {@link ServerGamePacketListenerImpl}.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public interface ServerGamePacketListenerImplAccessor {
    @Invoker("restartClientLoadTimerAfterRespawn")
    void reset$restartClientLoadTimerAfterRespawn();
}
