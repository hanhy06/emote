package io.github.hanhy06.emote;

import io.github.hanhy06.emote.application.*;
import io.github.hanhy06.emote.command.AccountCommand;
import io.github.hanhy06.emote.command.AdminCommand;
import io.github.hanhy06.emote.command.EmoteMenu;
import io.github.hanhy06.emote.command.UserCommand;
import io.github.hanhy06.emote.compat.GeyserCompat;
import io.github.hanhy06.emote.config.ConfigManager;
import io.github.hanhy06.emote.content.EmoteCatalog;
import io.github.hanhy06.emote.content.PreparedAnimation;
import io.github.hanhy06.emote.content.PreparedEmote;
import io.github.hanhy06.emote.content.loader.EmoteDirectoryLoader;
import io.github.hanhy06.emote.network.PlaybackStateSyncService;
import io.github.hanhy06.emote.network.WheelSyncService;
import io.github.hanhy06.emote.network.payload.PlaybackStatePayload;
import io.github.hanhy06.emote.network.payload.WheelSyncPayload;
import io.github.hanhy06.emote.playback.MarkerPlaybackManager;
import io.github.hanhy06.emote.playback.PlaybackEngine;
import io.github.hanhy06.emote.playback.PlayerPlaybackManager;
import io.github.hanhy06.emote.resource.ResourcePackService;
import io.github.hanhy06.emote.server.IdlePlaybackService;
import io.github.hanhy06.emote.server.ReloadService;
import io.github.hanhy06.emote.server.ServerLifecycle;
import io.github.hanhy06.emote.skin.PlayerSkinBaker;
import io.github.hanhy06.emote.skin.PlayerSkinManager;
import io.github.hanhy06.emote.skin.SkinBakeCoordinator;
import io.github.hanhy06.emote.skin.SkinCache;
import io.github.hanhy06.emote.skin.account.*;
import io.github.hanhy06.emote.skin.mineskin.MineSkinClient;
import io.github.hanhy06.emote.skin.mineskin.MineSkinProvider;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.stream.Collectors;

public class EmoteMod implements ModInitializer {
    public static final String MOD_ID = "emote";
    // Entities with this tag are excluded from world saves.
    public static final String RUNTIME_ENTITY_TAG = "emote.runtime";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    public static MinecraftServer SERVER;

    @Override
    public void onInitialize() {
        ConfigManager configManager = new ConfigManager(FabricLoader.getInstance().getConfigDir());
        EmoteCatalog catalog = new EmoteCatalog();

        MinecraftAccountManager accounts = new MinecraftAccountManager(
            new AccountCredentialStore(FabricLoader.getInstance().getConfigDir().resolve("emote/accounts.bin")),
            new MinecraftAccountClient()
        );
        PlayerSkinBaker skinBaker = new PlayerSkinBaker();
        SkinCache skinCache = new SkinCache();
        MineSkinProvider mineSkin = new MineSkinProvider(skinCache, new MineSkinClient());
        MinecraftSkinClient minecraftSkins = new MinecraftSkinClient();
        AccountBakeQueue accountQueue = new AccountBakeQueue(accounts, minecraftSkins);
        PlayerSkinManager skins = new PlayerSkinManager(
            new SkinBakeCoordinator(accounts, skinBaker, minecraftSkins, skinCache, accountQueue, mineSkin)
        );
        catalog.addListener(_ -> skins.setEmotes(
            catalog.animations(),
            catalog.fileEmotes().stream()
                .filter(PreparedAnimation.class::isInstance)
                .map(PreparedEmote::sourcePath)
                .collect(Collectors.toUnmodifiableSet())
        ));

        PlaybackEngine engine = new PlaybackEngine();
        PlayerPlaybackManager playback = new PlayerPlaybackManager(engine, skins);
        PlayerPlaybackManager.INSTANCE = playback;
        MarkerPlaybackManager markerPlayback = new MarkerPlaybackManager(engine, catalog, skins);
        PlaybackCooldownService cooldowns = new PlaybackCooldownService();
        ApiEventDispatcher apiEvents = new ApiEventDispatcher();
        EmotePlayService play = new EmotePlayService(catalog, cooldowns, playback, apiEvents);
        GeyserCompat geyser = new GeyserCompat(configManager, play, catalog);
        GeyserCompat.INSTANCE = geyser;
        playback.addStateListener(geyser);
        EmoteQueryService queries = new EmoteQueryService(catalog, play);
        PlaybackStateSyncService playbackStateSync = new PlaybackStateSyncService();
        WheelSyncService wheelSync = new WheelSyncService(queries);
        playback.addStateListener(cooldowns);
        playback.addStateListener(playbackStateSync);

        EmoteApiImpl api = new EmoteApiImpl(catalog, play, playback, engine, skins, apiEvents, wheelSync::syncAll);
        engine.setStateListener(apiEvents);
        ExampleCallbacks.registerAll(api, catalog);

        IdlePlaybackService idlePlayback = new IdlePlaybackService(play, playback, catalog);
        configManager.addAccessConfigListener(play);
        configManager.addAccessConfigListener(idlePlayback);
        configManager.addListener(skins);
        configManager.addListener(engine);
        ResourcePackService resources = new ResourcePackService(configManager);
        ReloadService reload = new ReloadService(configManager, catalog, new EmoteDirectoryLoader(), engine, wheelSync, resources);

        UserCommand userCommand = new UserCommand(playback, new EmoteMenu(configManager, catalog, queries, playback), queries, play, skins);
        AdminCommand adminCommand = new AdminCommand(catalog, playback, engine, reload, configManager, skins);
        AccountCommand accountCommand = new AccountCommand(accounts);
        CommandRegistrationCallback.EVENT.register((dispatcher, ignoredRegistryAccess, ignoredEnvironment) -> {
            var root = userCommand.createRoot();
            adminCommand.attachTo(root);
            root.then(accountCommand.createCommand());
            dispatcher.register(root);
        });

        ServerLifecycle lifecycle = new ServerLifecycle(
            skins, cooldowns, catalog, playback, engine, markerPlayback, reload, wheelSync, idlePlayback, resources,
            () -> !accounts.hasAccounts() && !mineSkin.available()
        );
        playback.register();
        markerPlayback.register();
        PayloadTypeRegistry.clientboundPlay().register(PlaybackStatePayload.TYPE, PlaybackStatePayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(WheelSyncPayload.TYPE, WheelSyncPayload.STREAM_CODEC);
        ServerLifecycleEvents.SERVER_STARTED.register(_ -> accounts.initialize());
        lifecycle.register();
        geyser.register();
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> accounts.close());
    }

}
