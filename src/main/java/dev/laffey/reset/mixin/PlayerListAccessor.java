package dev.laffey.reset.mixin;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Exposes the backing player collections on {@link PlayerList} for seamless swap during world reset.
 */
@Mixin(PlayerList.class)
public interface PlayerListAccessor {
    @Accessor("players")
    List<ServerPlayer> reset$getPlayers();

    @Accessor("playersByUUID")
    Map<UUID, ServerPlayer> reset$getPlayersByUUID();
}
