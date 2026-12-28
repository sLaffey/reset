package dev.laffey.reset.mixin;

import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes underlying connection and keep-alive fields on {@link ServerCommonPacketListenerImpl}.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public interface ServerCommonPacketListenerImplAccessor {
    @Accessor("connection")
    Connection reset$getConnection();

    @Accessor("keepAliveTime")
    void reset$setKeepAliveTime(long time);

    @Accessor("keepAlivePending")
    void reset$setKeepAlivePending(boolean pending);
}
