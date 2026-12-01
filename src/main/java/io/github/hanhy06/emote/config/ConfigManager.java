package io.github.hanhy06.emote.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import io.github.hanhy06.emote.EmoteMod;
import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

public class ConfigManager {
    private static final String CONFIG_FILE_DIR = EmoteMod.MOD_ID;
    private static final String CONFIG_FILE_NAME = "config.json";
    private static final String ACCESS_CONFIG_FILE_NAME = "emotes.json";
    private static final String GEYSER_CONFIG_FILE_NAME = "geyser.json";
    private static final String EMOTE_DIRECTORY_NAME = "emote";
    private static final String RESOURCE_PACK_DIRECTORY_NAME = "resource-pack";
    private static final String BUNDLED_EMOTE_DIRECTORY_NAME = "default-emotes";

    private final Path configDirPath;
    private final @Nullable Path bundledEmoteDirectory;
    private final Gson gson = new GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create();
    private final List<ConfigListener> listeners = new ArrayList<>();
    private final List<AccessConfigListener> accessConfigListeners = new ArrayList<>();

    private Config config = Config.createDefault();
    private AccessConfig accessConfig = AccessConfig.createDefault();
    private volatile GeyserConfig geyserConfig = GeyserConfig.defaults();

    public ConfigManager(Path configBasePath) {
        this(configBasePath, findBundledEmoteDirectory().orElse(null));
    }

    ConfigManager(Path configBasePath, @Nullable Path bundledEmoteDirectory) {
        this.configDirPath = configBasePath.resolve(CONFIG_FILE_DIR);
        this.bundledEmoteDirectory = bundledEmoteDirectory;
    }

    public @Nullable PreparedConfig prepare() {
        if (!configure()) {
            return null;
        }

        JsonObject configJson = readJsonFile(CONFIG_FILE_NAME);
        JsonObject accessConfigJson = readJsonFile(ACCESS_CONFIG_FILE_NAME);
        Config loadedConfig = parseConfig(configJson);
        AccessConfig loadedAccessConfig = parseAccessConfig(accessConfigJson);
        GeyserConfig loadedGeyserConfig;
        try {
            JsonObject geyserJson = readJsonFile(GEYSER_CONFIG_FILE_NAME);
            if (geyserJson == null) return null;
            loadedGeyserConfig = GeyserConfig.read(geyserJson);
        } catch (RuntimeException exception) {
            EmoteMod.LOGGER.warn("Geyser config contains invalid field values; keeping the current config: {}", exception.getMessage());
            return null;
        }
        if (loadedConfig == null || loadedAccessConfig == null) {
            return null;
        }

        return new PreparedConfig(loadedConfig, loadedAccessConfig, loadedGeyserConfig);
    }

    public void apply(PreparedConfig preparedConfig) {
        this.config = preparedConfig.config();
        this.accessConfig = preparedConfig.accessConfig();
        this.geyserConfig = preparedConfig.geyserConfig();
        broadcastConfig();
        broadcastAccessConfig();
    }

    public boolean configure() {
        boolean installBundledEmotes = Files.notExists(getEmoteDirectory());

        try {
            Files.createDirectories(this.configDirPath);
            Files.createDirectories(getEmoteDirectory());
        } catch (IOException exception) {
            EmoteMod.LOGGER.warn("Failed to create config files; using default settings", exception);
            return false;
        }

        if (installBundledEmotes) {
            try {
                installBundledEmotes(this.bundledEmoteDirectory);
            } catch (IOException exception) {
                EmoteMod.LOGGER.warn("Failed to install bundled emotes", exception);
            }
        }

        return writeIfAbsent(CONFIG_FILE_NAME, ConfigJsonCodec.writeConfig(Config.createDefault()))
            && writeIfAbsent(ACCESS_CONFIG_FILE_NAME, ConfigJsonCodec.writeAccessConfig(AccessConfig.createDefault()))
            && writeIfAbsent(GEYSER_CONFIG_FILE_NAME, GeyserConfig.defaults().toJson());
    }

    private static Optional<Path> findBundledEmoteDirectory() {
        return FabricLoader.getInstance()
            .getModContainer(EmoteMod.MOD_ID)
            .flatMap(container -> container.findPath(BUNDLED_EMOTE_DIRECTORY_NAME));
    }

    private void installBundledEmotes(@Nullable Path bundledEmoteDirectory) throws IOException {
        if (bundledEmoteDirectory == null) {
            EmoteMod.LOGGER.warn("Bundled emotes were not found");
            return;
        }

        try (Stream<Path> paths = Files.walk(bundledEmoteDirectory)) {
            for (Path sourcePath : paths.filter(Files::isRegularFile).toList()) {
                Path relativePath = bundledEmoteDirectory.relativize(sourcePath);
                Path targetPath = getEmoteDirectory().resolve(relativePath.toString());
                Files.createDirectories(targetPath.getParent());
                Files.copy(sourcePath, targetPath);
            }
        }

    }

    public Config getConfig() {
        return this.config;
    }

    public AccessConfig getAccessConfig() {
        return this.accessConfig;
    }

    public GeyserConfig getGeyserConfig() { return this.geyserConfig; }

    public Path getEmoteDirectory() {
        return this.configDirPath.resolve(EMOTE_DIRECTORY_NAME);
    }

    public Path getResourcePackDirectory() {
        return this.configDirPath.resolve(RESOURCE_PACK_DIRECTORY_NAME);
    }

    public void configureResourcePack() throws IOException {
        Files.createDirectories(getResourcePackDirectory());
    }

    private Config parseConfig(@Nullable JsonObject configJson) {
        Config loadedConfig;
        try {
            loadedConfig = ConfigJsonCodec.readConfig(configJson);
        } catch (RuntimeException exception) {
            EmoteMod.LOGGER.warn("Main config contains invalid field values; keeping the current config: {}", exception.getMessage());
            return null;
        }
        if (loadedConfig == null) {
            EmoteMod.LOGGER.warn("Main config is empty or invalid; keeping the current config");
        }
        return loadedConfig;
    }

    private AccessConfig parseAccessConfig(@Nullable JsonObject accessConfigJson) {
        AccessConfig loadedAccessConfig;
        try {
            loadedAccessConfig = ConfigJsonCodec.readAccessConfig(accessConfigJson);
        } catch (RuntimeException exception) {
            EmoteMod.LOGGER.warn("Emote access config contains invalid field values; keeping the current config: {}", exception.getMessage());
            return null;
        }
        if (loadedAccessConfig == null) {
            EmoteMod.LOGGER.warn("Emote access config is empty or invalid; keeping the current config");
        }
        return loadedAccessConfig;
    }

    public void addListener(ConfigListener listener) {
        this.listeners.add(listener);
    }

    public void addAccessConfigListener(AccessConfigListener listener) {
        this.accessConfigListeners.add(listener);
    }

    public boolean setEmoteEnabled(String id, boolean enabled) {
        String normalizedId = ConfigJsonCodec.normalizeRequiredValue(id);
        if (normalizedId == null) {
            throw new IllegalArgumentException("emote id must not be blank");
        }

        List<String> nextDisabled = new ArrayList<>(this.accessConfig.disabled());
        if (enabled) {
            nextDisabled.remove(normalizedId);
        } else if (!nextDisabled.contains(normalizedId)) {
            nextDisabled.add(normalizedId);
        }
        AccessConfig nextConfig = new AccessConfig(
            nextDisabled,
            this.accessConfig.permissions()
        );

        if (!writeJsonFile(ACCESS_CONFIG_FILE_NAME, ConfigJsonCodec.writeAccessConfig(nextConfig))) {
            return false;
        }

        this.accessConfig = nextConfig;
        broadcastAccessConfig();
        return true;
    }

    private void broadcastConfig() {
        for (ConfigListener listener : this.listeners) {
            listener.onConfigReload(this.config);
        }
    }

    private void broadcastAccessConfig() {
        for (AccessConfigListener listener : this.accessConfigListeners) {
            listener.onAccessConfigReload(this.accessConfig);
        }
    }

    private JsonObject readJsonFile(String fileName) {
        Path filePath = this.configDirPath.resolve(fileName);
        try {
            return JsonFileStore.readObject(filePath);
        } catch (IOException exception) {
            EmoteMod.LOGGER.warn("Failed to read {}", fileName, exception);
            return null;
        } catch (RuntimeException exception) {
            EmoteMod.LOGGER.warn("Failed to parse {}: {}", fileName, exception.getMessage());
            return null;
        }
    }

    private boolean writeIfAbsent(String fileName, JsonObject json) {
        Path filePath = this.configDirPath.resolve(fileName);
        if (Files.exists(filePath)) {
            return true;
        }

        return writeJsonFile(fileName, json);
    }

    private boolean writeJsonFile(String fileName, JsonObject json) {
        Path filePath = this.configDirPath.resolve(fileName);

        try {
            JsonFileStore.writeObjectAtomically(filePath, json, this.gson);
            return true;
        } catch (IOException exception) {
            EmoteMod.LOGGER.error("Failed to write {}", fileName, exception);
            return false;
        }
    }

    public record PreparedConfig(Config config, AccessConfig accessConfig, GeyserConfig geyserConfig) {
    }
}
