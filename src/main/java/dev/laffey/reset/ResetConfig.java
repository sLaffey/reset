package dev.laffey.reset;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Consumer;

/**
 * Loads, validates and persists {@code config/reset.json}.
 *
 * <p>Published snapshots are treated as immutable: {@link #update(Consumer)}
 * copies the current snapshot, applies the mutator, sanitizes the copy and
 * publishes it before writing it to disk.</p>
 */
public final class ResetConfig {
    public static final int MIN_INTERVAL_SECONDS = 10;
    public static final int MAX_INTERVAL_SECONDS = 31_536_000;
    public static final int MIN_COUNTDOWN_THRESHOLD_SECONDS = 0;
    public static final int MAX_COUNTDOWN_THRESHOLD_SECONDS = 31_536_000;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path PATH = FabricLoader.getInstance().getConfigDir().resolve("reset.json");
    private static final Path TEMP_PATH = PATH.resolveSibling("reset.json.tmp");
    private static final Path BROKEN_PATH = PATH.resolveSibling("reset.json.broken");

    private static volatile Data data = new Data();

    private ResetConfig() {
    }

    /** Loads the config file from disk, creating defaults if missing. */
    public static synchronized boolean load() {
        return reload();
    }

    /**
     * Reloads the config file, keeping the current snapshot if the file is broken.
     *
     * @return {@code true} when the config was loaded (or created), {@code false}
     *         when the file was invalid/unreadable and the current snapshot was kept
     */
    public static synchronized boolean reload() {
        if (!Files.isRegularFile(PATH)) {
            data = new Data();
            save();
            return true;
        }

        Data loaded;
        try (Reader reader = Files.newBufferedReader(PATH)) {
            JsonElement tree = JsonParser.parseReader(reader);
            if (tree == null || !tree.isJsonObject() || !hasValidFieldTypes(tree.getAsJsonObject())) {
                backupBroken(null);
                return false;
            }
            loaded = GSON.fromJson(tree, Data.class);
        } catch (IOException | JsonParseException | IllegalArgumentException exception) {
            backupBroken(exception);
            return false;
        }

        if (loaded == null) {
            backupBroken(null);
            return false;
        }

        Data before = copy(loaded);
        sanitize(loaded);
        data = loaded;
        if (!sameValues(before, loaded)) {
            save();
        }
        return true;
    }

    /**
     * Validates present JSON fields strictly against the schema.
     * Missing optional fields are allowed and inherit defaults.
     */
    private static boolean hasValidFieldTypes(JsonObject object) {
        return isOptionalBoolean(object, "keepInventory")
                && isOptionalBoolean(object, "periodicResetEnabled")
                && isOptionalInt(object, "resetIntervalSeconds")
                && isOptionalBoolean(object, "pauseWhenEmpty")
                && isOptionalBoolean(object, "countdownEnabled")
                && isOptionalInt(object, "countdownDisplayThresholdSeconds");
    }

    private static boolean isOptionalBoolean(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null) {
            return true;
        }
        return element.isJsonPrimitive() && element.getAsJsonPrimitive().isBoolean();
    }

    private static boolean isOptionalInt(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null) {
            return true;
        }
        if (!(element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber())) {
            return false;
        }
        String raw = element.getAsString();
        if (raw.indexOf('.') >= 0 || raw.indexOf('e') >= 0 || raw.indexOf('E') >= 0) {
            return false;
        }
        try {
            Integer.parseInt(raw);
            return true;
        } catch (NumberFormatException exception) {
            return false;
        }
    }

    private static void backupBroken(Throwable cause) {
        try {
            Files.move(PATH, BROKEN_PATH, StandardCopyOption.REPLACE_EXISTING);
            if (cause != null) {
                ResetMod.LOGGER.warn("Failed to read {}, keeping current config; backed up broken file to {}",
                        PATH, BROKEN_PATH, cause);
            } else {
                ResetMod.LOGGER.warn("Failed to read {}, keeping current config; backed up broken file to {}",
                        PATH, BROKEN_PATH);
            }
        } catch (IOException | RuntimeException exception) {
            ResetMod.LOGGER.warn("Failed to read {}, keeping current config; could not back up broken file to {}",
                    PATH, BROKEN_PATH, exception);
        }
        save();
    }

    /** Clamps numeric config fields into their valid ranges. */
    public static void sanitize(Data config) {
        config.resetIntervalSeconds = clamp(
                config.resetIntervalSeconds, MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS);
        config.countdownDisplayThresholdSeconds = clamp(
                config.countdownDisplayThresholdSeconds, MIN_COUNTDOWN_THRESHOLD_SECONDS, MAX_COUNTDOWN_THRESHOLD_SECONDS);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /** Writes the current snapshot atomically, never truncating the live file on failure. */
    public static synchronized void save() {
        try {
            Files.createDirectories(PATH.getParent());
            Data snapshot = data;
            try (Writer writer = Files.newBufferedWriter(TEMP_PATH)) {
                GSON.toJson(snapshot, writer);
            }
            try {
                Files.move(TEMP_PATH, PATH, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(TEMP_PATH, PATH, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException exception) {
            try {
                Files.deleteIfExists(TEMP_PATH);
            } catch (IOException deleteException) {
                exception.addSuppressed(deleteException);
            }
            ResetMod.LOGGER.warn("Failed to write {}", PATH, exception);
        }
    }

    /** Returns the current immutable snapshot. */
    public static Data get() {
        return data;
    }

    public static synchronized void update(Consumer<Data> mutator) {
        Data next = copy(data);
        mutator.accept(next);
        sanitize(next);
        data = next;
        save();
    }

    public static Data snapshot() {
        return copy(data);
    }

    public static synchronized void restore(Data saved) {
        Data next = saved != null ? copy(saved) : new Data();
        sanitize(next);
        data = next;
        save();
    }

    public static Data copy(Data source) {
        Data copy = new Data();
        copy.keepInventory = source.keepInventory;
        copy.periodicResetEnabled = source.periodicResetEnabled;
        copy.resetIntervalSeconds = source.resetIntervalSeconds;
        copy.pauseWhenEmpty = source.pauseWhenEmpty;
        copy.countdownEnabled = source.countdownEnabled;
        copy.countdownDisplayThresholdSeconds = source.countdownDisplayThresholdSeconds;
        return copy;
    }

    private static boolean sameValues(Data left, Data right) {
        return left.keepInventory == right.keepInventory
                && left.periodicResetEnabled == right.periodicResetEnabled
                && left.resetIntervalSeconds == right.resetIntervalSeconds
                && left.pauseWhenEmpty == right.pauseWhenEmpty
                && left.countdownEnabled == right.countdownEnabled
                && left.countdownDisplayThresholdSeconds == right.countdownDisplayThresholdSeconds;
    }

    public static final class Data {
        public boolean keepInventory = false;
        public boolean periodicResetEnabled = false;
        public int resetIntervalSeconds = 3600;
        public boolean pauseWhenEmpty = true;
        public boolean countdownEnabled = true;
        public int countdownDisplayThresholdSeconds = 60;
    }
}
