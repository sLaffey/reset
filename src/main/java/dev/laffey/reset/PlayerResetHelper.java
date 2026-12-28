package dev.laffey.reset;

import com.mojang.authlib.GameProfile;
import dev.laffey.reset.mixin.PlayerChunkSenderAccessor;
import dev.laffey.reset.mixin.PlayerListAccessor;
import dev.laffey.reset.mixin.ServerCommonPacketListenerImplAccessor;
import dev.laffey.reset.mixin.ServerGamePacketListenerImplAccessor;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundChangeDifficultyPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetDefaultSpawnPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSetExperiencePacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.WorldData;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Handles detaching/respawning online players during a hot world reset and migrating returning offline players.
 */
public final class PlayerResetHelper {
    private static final int FULL_FOOD_LEVEL = 20;
    private static final float FULL_SATURATION = 5.0f;

    private static boolean registered;

    private PlayerResetHelper() {
    }

    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                migratePlayerIfOutdated(server, handler.player, ResetWorldState.get(server)));
    }

    /**
     * Migrates a joining player whose recorded generation predates the current world generation.
     *
     * @return {@code true} if the player was migrated, {@code false} otherwise
     */
    public static boolean migratePlayerIfOutdated(MinecraftServer server, ServerPlayer player, ResetWorldState state) {
        UUID uuid = player.getUUID();
        int currentGeneration = state.getGeneration();
        if (currentGeneration == 0) {
            state.markPlayerGeneration(uuid, 0);
            return false;
        }

        Integer playerGeneration = state.getPlayerGeneration(uuid);
        if (playerGeneration == null) {
            // New player joining after a reset: record current generation without wiping inventory.
            state.markPlayerGeneration(uuid, currentGeneration);
            return false;
        }

        if (playerGeneration >= currentGeneration) {
            return false;
        }

        dismountAndClose(player);
        player.setRespawnPosition(null, false);
        player.wonGame = false;
        clearEnderPearls(player);
        resetPlayerVitals(player);

        boolean keepInventory = state.isLastResetKeepInventory();
        if (!keepInventory) {
            clearPlayerInventoryAndXp(player);
        }

        ServerLevel overworld = server.overworld();
        LevelData.RespawnData respawnData = overworld.getRespawnData();
        BlockPos spawnPos = player.adjustSpawnLocation(overworld, respawnData.pos());
        player.teleportTo(overworld, spawnPos.getX() + 0.5, spawnPos.getY(), spawnPos.getZ() + 0.5,
                Set.of(), respawnData.yaw(), respawnData.pitch(), true);

        PlayerList playerList = server.getPlayerList();
        player.connection.send(new ClientboundSetExperiencePacket(
                player.experienceProgress, player.totalExperience, player.experienceLevel));
        playerList.sendActivePlayerEffects(player);
        playerList.sendAllPlayerInfo(player);
        player.inventoryMenu.broadcastFullState();

        state.markPlayerGeneration(uuid, currentGeneration);
        player.sendSystemMessage(Component.literal(
                keepInventory
                        ? "世界在你离线期间已重置，你已回到新出生点（物品栏与经验已保留）。"
                        : "世界在你离线期间已重置，你已回到新出生点（物品栏与经验已清空）。")
                .withStyle(ChatFormatting.YELLOW));
        return true;
    }

    /**
     * Phase 1: Detaches all online players, immediately sends respawn packets so clients enter
     * the standard "Loading terrain" screen and drop the old client level, and captures snapshots.
     */
    public static List<DetachedPlayerSnapshot> detachOnlinePlayers(MinecraftServer server, boolean keepInventory) {
        PlayerList playerList = server.getPlayerList();
        PlayerListAccessor playerListAccessor = (PlayerListAccessor) playerList;
        List<ServerPlayer> online = List.copyOf(playerListAccessor.reset$getPlayers());
        List<DetachedPlayerSnapshot> snapshots = new ArrayList<>(online.size());
        ServerLevel overworld = server.overworld();
        ServerLevel transitLevel = pickTransitLevel(server, Level.OVERWORLD);

        for (ServerPlayer player : online) {
            dismountAndClose(player);
            clearEnderPearls(player);

            ItemStack[] savedInventory = new ItemStack[0];
            int selectedSlot = 0;
            ItemStack[] savedEnderChest = new ItemStack[0];
            int expLevel = 0;
            float expProgress = 0.0f;
            int totalExp = 0;

            if (keepInventory) {
                Inventory inventory = player.getInventory();
                savedInventory = copyContainerStacks(inventory.getContainerSize(), inventory::getItem);
                selectedSlot = inventory.getSelectedSlot();

                PlayerEnderChestContainer enderChest = player.getEnderChestInventory();
                savedEnderChest = copyContainerStacks(enderChest.getContainerSize(), enderChest::getItem);

                expLevel = player.experienceLevel;
                expProgress = player.experienceProgress;
                totalExp = player.totalExperience;
            } else {
                clearPlayerInventoryAndXp(player);
            }

            ResourceKey<Level> oldDimension = player.level().dimension();
            GameType currentGameMode = player.gameMode.getGameModeForPlayer();
            Optional<GameType> previousGameMode = Optional.ofNullable(player.gameMode.getPreviousGameModeForPlayer());
            CommonPlayerSpawnInfo overworldInfo = new CommonPlayerSpawnInfo(
                    overworld.dimensionTypeRegistration(),
                    Level.OVERWORLD,
                    currentGameMode,
                    previousGameMode,
                    overworld.isFlat(),
                    Optional.empty(),
                    0,
                    overworld.getSeaLevel()
            );

            ServerGamePacketListenerImpl connection = player.connection;
            if (oldDimension.equals(Level.OVERWORLD) && transitLevel != null) {
                CommonPlayerSpawnInfo transitInfo = new CommonPlayerSpawnInfo(
                        transitLevel.dimensionTypeRegistration(),
                        transitLevel.dimension(),
                        currentGameMode,
                        previousGameMode,
                        transitLevel.isFlat(),
                        Optional.empty(),
                        0,
                        transitLevel.getSeaLevel()
                );
                connection.send(new ClientboundRespawnPacket(transitInfo, (byte) 0));
            }
            connection.send(new ClientboundRespawnPacket(overworldInfo, (byte) 0));
            // Same-dimension trailing respawn switches the client screen to Reason.OTHER ("Loading terrain").
            connection.send(new ClientboundRespawnPacket(overworldInfo, (byte) 0));
            ((ServerCommonPacketListenerImplAccessor) connection).reset$getConnection().flushChannel();

            DetachedPlayerSnapshot snapshot = new DetachedPlayerSnapshot(
                    player.getGameProfile(),
                    player.clientInformation(),
                    connection,
                    player.getId(),
                    currentGameMode,
                    player.getMainArm(),
                    oldDimension,
                    savedInventory,
                    selectedSlot,
                    savedEnderChest,
                    expLevel,
                    expProgress,
                    totalExp
            );
            snapshots.add(snapshot);

            clearChunkSender(connection);
            player.level().removePlayerImmediately(player, Entity.RemovalReason.CHANGED_DIMENSION);
            playerListAccessor.reset$getPlayers().remove(player);
            playerListAccessor.reset$getPlayersByUUID().remove(player.getUUID());
        }

        return snapshots;
    }

    /**
     * Phase 2: Recreates detached players in the newly generated overworld, resyncs client state,
     * pushes the spawn chunk batch immediately, refreshes keep-alive state, and flushes the channel.
     */
    public static void respawnOnlinePlayers(
            MinecraftServer server,
            ServerLevel newOverworld,
            LevelChunk spawnChunk,
            List<DetachedPlayerSnapshot> snapshots,
            boolean keepInventory,
            int newGeneration
    ) {
        PlayerList playerList = server.getPlayerList();
        PlayerListAccessor playerListAccessor = (PlayerListAccessor) playerList;
        ResetWorldState state = ResetWorldState.get(server);
        LevelData.RespawnData respawnData = newOverworld.getRespawnData();
        WorldData worldData = server.getWorldData();

        for (DetachedPlayerSnapshot snapshot : snapshots) {
            ServerPlayer newPlayer = new ServerPlayer(server, newOverworld, snapshot.profile(), snapshot.clientInfo());
            ServerGamePacketListenerImpl connection = snapshot.connection();
            newPlayer.connection = connection;
            connection.player = newPlayer;
            newPlayer.setId(snapshot.entityId());
            newPlayer.setMainArm(snapshot.mainArm());
            newPlayer.setGameMode(snapshot.gameType());
            newPlayer.setRespawnPosition(null, false);
            newPlayer.wonGame = false;
            clearEnderPearls(newPlayer);

            if (keepInventory) {
                Inventory inventory = newPlayer.getInventory();
                ItemStack[] savedInv = snapshot.savedInventory();
                int invLimit = Math.min(savedInv.length, inventory.getContainerSize());
                for (int i = 0; i < invLimit; i++) {
                    ItemStack stack = savedInv[i];
                    inventory.setItem(i, stack == null || stack.isEmpty() ? ItemStack.EMPTY : stack.copy());
                }
                if (snapshot.selectedSlot() >= 0 && snapshot.selectedSlot() < Inventory.getSelectionSize()) {
                    inventory.setSelectedSlot(snapshot.selectedSlot());
                }

                PlayerEnderChestContainer enderChest = newPlayer.getEnderChestInventory();
                ItemStack[] savedEnder = snapshot.savedEnderChest();
                int enderLimit = Math.min(savedEnder.length, enderChest.getContainerSize());
                for (int i = 0; i < enderLimit; i++) {
                    ItemStack stack = savedEnder[i];
                    enderChest.setItem(i, stack == null || stack.isEmpty() ? ItemStack.EMPTY : stack.copy());
                }

                newPlayer.experienceLevel = snapshot.expLevel();
                newPlayer.experienceProgress = snapshot.expProgress();
                newPlayer.totalExperience = snapshot.totalExp();
            } else {
                clearPlayerInventoryAndXp(newPlayer);
            }

            resetPlayerVitals(newPlayer);

            BlockPos spawnPos = newPlayer.adjustSpawnLocation(newOverworld, respawnData.pos());
            newPlayer.snapTo(spawnPos.getX() + 0.5, spawnPos.getY(), spawnPos.getZ() + 0.5,
                    respawnData.yaw(), respawnData.pitch());
            newPlayer.initInventoryMenu();

            clearChunkSender(connection);
            ((ServerGamePacketListenerImplAccessor) connection).reset$restartClientLoadTimerAfterRespawn();
            newPlayer.setChunkTrackingView(ChunkTrackingView.EMPTY);
            connection.teleport(
                    newPlayer.getX(), newPlayer.getY(), newPlayer.getZ(),
                    newPlayer.getYRot(), newPlayer.getXRot());
            connection.resetPosition();

            connection.send(new ClientboundSetDefaultSpawnPositionPacket(respawnData));
            connection.send(new ClientboundChangeDifficultyPacket(
                    worldData.getDifficulty(), worldData.isDifficultyLocked()));
            connection.send(new ClientboundSetExperiencePacket(
                    newPlayer.experienceProgress, newPlayer.totalExperience, newPlayer.experienceLevel));
            newPlayer.onUpdateAbilities();
            newPlayer.sendPostEffects();

            newOverworld.addRespawnedPlayer(newPlayer);
            playerListAccessor.reset$getPlayers().add(newPlayer);
            playerListAccessor.reset$getPlayersByUUID().put(newPlayer.getUUID(), newPlayer);

            playerList.sendLevelInfo(newPlayer, newOverworld);
            playerList.sendPlayerPermissionLevel(newPlayer);
            playerList.sendActivePlayerEffects(newPlayer);
            playerList.sendAllPlayerInfo(newPlayer);
            newPlayer.inventoryMenu.broadcastFullState();

            if (spawnChunk != null) {
                PlayerChunkSenderAccessor chunkSender = (PlayerChunkSenderAccessor) connection.chunkSender;
                chunkSender.reset$getPendingChunks().remove(spawnChunk.getPos().pack());
                chunkSender.reset$setUnacknowledgedBatches(chunkSender.reset$getUnacknowledgedBatches() + 1);
                connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
                connection.send(new ClientboundLevelChunkWithLightPacket(
                        spawnChunk, newOverworld.getLightEngine(), null, null));
                connection.send(new ClientboundChunkBatchFinishedPacket(1));
            }

            ServerCommonPacketListenerImplAccessor common = (ServerCommonPacketListenerImplAccessor) connection;
            common.reset$setKeepAliveTime(Util.getMillis());
            common.reset$setKeepAlivePending(false);
            common.reset$getConnection().flushChannel();

            state.markPlayerGeneration(newPlayer.getUUID(), newGeneration);
            newPlayer.sendSystemMessage(Component.literal(
                    keepInventory
                            ? "世界已重置为全新种子（物品栏与经验已保留）。"
                            : "世界已重置为全新种子（物品栏与经验已清空）。")
                    .withStyle(ChatFormatting.GREEN));
        }
    }

    public static void clearChunkSender(ServerGamePacketListenerImpl connection) {
        if (connection == null || connection.chunkSender == null) {
            return;
        }
        PlayerChunkSenderAccessor accessor = (PlayerChunkSenderAccessor) connection.chunkSender;
        accessor.reset$getPendingChunks().clear();
        accessor.reset$setUnacknowledgedBatches(0);
    }

    public static ServerLevel pickTransitLevel(MinecraftServer server, ResourceKey<Level> targetDimension) {
        for (ServerLevel level : server.getAllLevels()) {
            if (!level.dimension().equals(targetDimension)) {
                return level;
            }
        }
        return null;
    }

    public static void clearPlayerInventoryAndXp(ServerPlayer player) {
        player.getInventory().clearContent();
        player.getEnderChestInventory().clearContent();
        player.experienceLevel = 0;
        player.experienceProgress = 0.0f;
        player.totalExperience = 0;
    }

    public static void resetPlayerVitals(ServerPlayer player) {
        player.removeAllEffects();
        player.clearFire();
        player.resetFallDistance();
        player.setHealth(player.getMaxHealth());
        FoodData foodData = player.getFoodData();
        foodData.setFoodLevel(FULL_FOOD_LEVEL);
        foodData.setSaturation(FULL_SATURATION);
        player.setAirSupply(player.getMaxAirSupply());
    }

    private static void clearEnderPearls(ServerPlayer player) {
        for (Entity pearl : List.copyOf(player.getEnderPearls())) {
            pearl.setRemoved(Entity.RemovalReason.UNLOADED_WITH_PLAYER);
        }
        player.getEnderPearls().clear();
    }

    private static void dismountAndClose(ServerPlayer player) {
        player.stopRiding();
        player.unRide();
        if (player.isSleeping()) {
            player.stopSleepInBed(true, true);
        }
        if (player.containerMenu != player.inventoryMenu) {
            player.closeContainer();
        }
    }

    private static ItemStack[] copyContainerStacks(int size, java.util.function.IntFunction<ItemStack> getter) {
        ItemStack[] copies = new ItemStack[size];
        for (int i = 0; i < size; i++) {
            ItemStack stack = getter.apply(i);
            copies[i] = stack == null || stack.isEmpty() ? ItemStack.EMPTY : stack.copy();
        }
        return copies;
    }

    public record DetachedPlayerSnapshot(
            GameProfile profile,
            ClientInformation clientInfo,
            ServerGamePacketListenerImpl connection,
            int entityId,
            GameType gameType,
            HumanoidArm mainArm,
            ResourceKey<Level> oldDimension,
            ItemStack[] savedInventory,
            int selectedSlot,
            ItemStack[] savedEnderChest,
            int expLevel,
            float expProgress,
            int totalExp
    ) {
    }
}
