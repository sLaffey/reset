package dev.laffey.reset;

import net.fabricmc.api.ModInitializer;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Entry point for the World Reset mod.
 */
public final class ResetMod implements ModInitializer {
    public static final String MOD_ID = "reset";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    @Override
    public void onInitialize() {
        ResetConfig.load();
        ResetCommand.register();
        ResetManager.register();
        PlayerResetHelper.register();
        LOGGER.info("World Reset initialized");
    }
}
