package io.github.hanhy06.emote.skin;

import com.mojang.authlib.yggdrasil.ProfileResult;
import io.github.hanhy06.emote.EmoteMod;
import io.github.hanhy06.emote.config.Config;
import io.github.hanhy06.emote.config.ConfigListener;
import io.github.hanhy06.emote.content.PreparedAnimation;
import io.github.hanhy06.emote.content.PreparedEmote;
import io.github.hanhy06.emote.content.loader.EmoteDirectoryLoader;
import io.github.hanhy06.emote.skin.model.PlayerSkinPreparation;
import io.github.hanhy06.emote.skin.model.PlayerSkinRegion;
import io.github.hanhy06.emote.skin.model.PlayerSkinSource;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Util;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static io.github.hanhy06.emote.skin.model.PlayerSkinPreparation.State;

public class PlayerSkinManager implements ConfigListener {
    private final SkinBakeCoordinator bakeCoordinator;
    private final Map<String, CompletableFuture<PlayerSkinSource>> namedSources = new HashMap<>();
    private final List<Runnable> defaultReadyListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<UUID>> readyListeners = new CopyOnWriteArrayList<>();
    private final Map<UUID, PlayerSkinSource.Key> connectedSkins = new HashMap<>();
    private final Map<UUID, OfflineSkinLookup> offlineSkinLookups = new HashMap<>();
    private Set<PlayerSkinRegion> modelRegions = Set.of();
    private List<PreparedAnimation> animations = List.of();
    private Set<Path> filePaths = Set.of();
    private final Set<UUID> embeddedSources = new HashSet<>();
    private PlayerSkinSource configuredDefault;
    private List<PreparedAnimation> pendingDefaults = List.of();
    private CompletableFuture<Void> defaultWrites = CompletableFuture.completedFuture(null);
    private volatile long sourceGeneration, catalogRevision;

    public PlayerSkinManager(SkinBakeCoordinator bakeCoordinator) {
        this.bakeCoordinator = Objects.requireNonNull(bakeCoordinator, "bakeCoordinator");
        this.bakeCoordinator.setListener(new SkinBakeCoordinator.Listener() {
            @Override public void onReady(UUID playerUuid, long generation) { notifySkinReady(playerUuid, generation, false); }
            @Override public void onUnavailable(UUID playerUuid, long generation) { notifySkinReady(playerUuid, generation, false); }
            @Override public void onFailed(UUID playerUuid, long generation) { notifySkinReady(playerUuid, generation, true); }
        });
    }

    @Override
    public void onConfigReload(Config newConfig) {
        long generation = ++this.sourceGeneration;
        this.namedSources.clear();
        this.configuredDefault = null;
        this.pendingDefaults = List.of();
        this.bakeCoordinator.onConfigReload(newConfig);
        if (!newConfig.defaultSkin().isEmpty()) {
            namedSource(newConfig.defaultSkin()).thenCompose(source -> source == null
                ? CompletableFuture.completedFuture(null) : this.bakeCoordinator.embed(source)).whenComplete((source, exception) -> {
                if (generation != this.sourceGeneration) return;
                if (source == null || exception != null) {
                    EmoteMod.LOGGER.warn("Could not prepare default skin for {}; retaining the skins embedded in emote JSON", newConfig.defaultSkin(), exception);
                    return;
                }
                EmoteMod.SERVER.execute(() -> {
                    if (generation != this.sourceGeneration) return;
                    this.configuredDefault = source;
                    synchronizeDefault();
                });
            });
        }
    }

    public void setEmotes(List<PreparedAnimation> animations, Set<Path> filePaths) {
        this.animations = List.copyOf(animations);
        this.filePaths = Set.copyOf(filePaths);
        this.catalogRevision++;
        this.pendingDefaults = List.of();
        this.modelRegions = animations.stream()
            .flatMap(animation -> animation.skinBindings().stream())
            .map(SkinBinding::region)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        this.embeddedSources.clear();
        for (PreparedAnimation animation : animations) {
            PlayerSkinSource source = animation.model().skin().defaultSource();
            if (source == null) continue;
            this.embeddedSources.add(source.playerUuid());
        }
        prepareSkins(null, animations, false);
        synchronizeDefault();
    }

    private void synchronizeDefault() {
        PlayerSkinSource source = this.configuredDefault;
        if (source == null || this.animations.isEmpty()) return;
        long generation = this.sourceGeneration, revision = this.catalogRevision;
        List<PreparedAnimation> animations = this.animations;
        Set<Path> paths = this.filePaths;
        String base64 = Base64.getEncoder().encodeToString(source.png());
        this.defaultWrites = this.defaultWrites.handle((_, _) -> null).thenRunAsync(() -> {
            List<PreparedAnimation> saved = new ArrayList<>();
            for (PreparedAnimation animation : animations) {
                if (generation != this.sourceGeneration || revision != this.catalogRevision) return;
                try {
                    if (paths.contains(animation.sourcePath())) EmoteDirectoryLoader.updateDefaultSkin(animation.sourcePath(), animation.id(), base64);
                    saved.add(animation);
                } catch (java.io.IOException | io.github.hanhy06.emote.api.EmoteLoadException exception) {
                    EmoteMod.LOGGER.warn("Could not save default skin in {}; retaining its previous skin", animation.sourcePath(), exception);
                }
            }
            EmoteMod.SERVER.execute(() -> {
                if (generation != this.sourceGeneration || revision != this.catalogRevision) return;
                this.embeddedSources.add(source.playerUuid());
                this.pendingDefaults = List.copyOf(saved);
                if (publishDefault()) notifyDefaultReady();
            });
        }, Util.nonCriticalIoPool());
    }

    private boolean publishDefault() {
        PlayerSkinSource source = this.configuredDefault;
        if (source == null || this.pendingDefaults.isEmpty()) return false;
        if (!prepareSkins(source, this.pendingDefaults, false).ready()) return false;
        for (PreparedAnimation animation : this.pendingDefaults) animation.model().skin().setDefaultSource(source);
        this.pendingDefaults = List.of();
        return true;
    }

    public Preparation prepareNamedSkin(String name, PreparedEmote emote) {
        CompletableFuture<PlayerSkinSource> source = name.isBlank() ? CompletableFuture.completedFuture(null) : namedSource(name);
        return prepareSkinSource(source.getNow(null), emote.animations(), !source.isDone());
    }

    private CompletableFuture<PlayerSkinSource> namedSource(String name) {
        String normalized = name.strip();
        long generation = this.sourceGeneration;
        return this.namedSources.computeIfAbsent(normalized.toLowerCase(Locale.ROOT), ignored ->
            resolveNamedSkinSource(normalized).handle((source, exception) -> {
                if (source == null || exception != null) {
                    EmoteMod.LOGGER.warn("Could not resolve skin for {}; retaining any prepared fallback skin", normalized, exception);
                    return null;
                }
                return source;
            }).whenComplete((_, _) -> {
                if (generation != this.sourceGeneration) return;
                EmoteMod.SERVER.execute(() -> {
                    if (generation == this.sourceGeneration) this.defaultReadyListeners.forEach(Runnable::run);
                });
            }));
    }

    private static CompletableFuture<PlayerSkinSource> resolveNamedSkinSource(String name) {
        MinecraftServer server = EmoteMod.SERVER;
        return CompletableFuture.supplyAsync(() -> server.services().profileResolver().fetchByName(name)
            .map(profile -> PlayerSkinSource.fromProfile(profile, server.services().sessionService())).orElse(null), Util.nonCriticalIoPool())
            .orTimeout(15, TimeUnit.SECONDS);
    }

    public Preparation preparePlayerSkin(ServerPlayer player, PreparedEmote emote) {
        return preparePlayerSkins(player, emote.animations());
    }

    public Preparation preparePlayerSkins(ServerPlayer player, List<PreparedAnimation> animations) {
        if (animations.stream().allMatch(animation -> animation.skinBindings().isEmpty())) {
            return prepareSkins(null, animations, false);
        }
        PlayerSkinSource source = resolveProfileSkinSource(player);
        if (source != null) return prepareSkinSource(source, animations, false);

        OfflineSkinLookup lookup = offlineSkinLookup(player);
        if (lookup == null) return prepareSkinSource(null, animations, false);
        return prepareSkinSource(lookup.accepted ? lookup.source : null, animations, lookup.resolving);
    }

    public Preparation prepareSkinSource(PlayerSkinSource source, List<PreparedAnimation> animations, boolean resolving) {
        Preparation playerPreparation = source == null && !resolving ? new Preparation(Map.of(), State.UNAVAILABLE, 0)
            : prepareSkins(source, animations, resolving);
        if (playerPreparation.ready()) return playerPreparation;
        Preparation fallbackPreparation = prepareSkins(null, animations, false);
        if (fallbackPreparation.ready()) return fallbackPreparation;

        State state;
        if (playerPreparation.preparing() || fallbackPreparation.preparing()) {
            state = State.PREPARING;
        } else if (playerPreparation.state() == State.FAILED || fallbackPreparation.state() == State.FAILED) {
            state = State.FAILED;
        } else {
            state = State.UNAVAILABLE;
        }
        return new Preparation(
            Map.of(),
            state,
            Math.max(playerPreparation.progressPercent(), fallbackPreparation.progressPercent())
        );
    }

    private Preparation prepareSkins(PlayerSkinSource source, List<PreparedAnimation> animations, boolean resolving) {
        Map<String, Map<PlayerSkinRegion, String>> textures = new HashMap<>();
        boolean ready = true;
        boolean preparing = false;
        boolean failed = false;
        int progressPercent = 0;
        for (PreparedAnimation animation : animations) {
            Set<PlayerSkinRegion> regions = animation.skinBindings().stream()
                .map(SkinBinding::region)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
            PlayerSkinSource selectedSource = source == null ? animation.model().skin().defaultSource() : source;
            if (selectedSource == null && this.pendingDefaults.contains(animation)) selectedSource = this.configuredDefault;
            PlayerSkinPreparation preparation;
            if (regions.isEmpty()) {
                preparation = new PlayerSkinPreparation(Map.of(), State.READY, 100);
            } else if (resolving) {
                preparation = new PlayerSkinPreparation(null, State.PREPARING, 0);
            } else if (selectedSource == null) {
                preparation = new PlayerSkinPreparation(null, State.UNAVAILABLE, 0);
            } else {
                preparation = this.bakeCoordinator.prepare(selectedSource.withOverride(animation.model().skin().override()), regions);
            }
            ready &= preparation.state() == State.READY;
            preparing |= preparation.preparing();
            failed |= preparation.state() == State.FAILED;
            progressPercent += preparation.progressPercent();
            if (preparation.state() == State.READY) textures.put(animation.id(), preparation.textures());
        }
        return new Preparation(ready ? Map.copyOf(textures) : Map.of(), ready ? State.READY : preparing ? State.PREPARING : failed ? State.FAILED : State.UNAVAILABLE,
            ready ? 100 : animations.isEmpty() ? 0 : progressPercent / animations.size());
    }

    public void checkPlayerSkin(ServerPlayer player) {
        if (this.modelRegions.isEmpty()) return;
        PlayerSkinSource source = resolveProfileSkinSource(player);
        if (source == null) {
            offlineSkinLookup(player);
        } else {
            warmPlayerSkin(source);
        }
    }

    public boolean answerOfflineSkinPrompt(ServerPlayer player, boolean accept) {
        OfflineSkinLookup lookup = this.offlineSkinLookups.get(player.getUUID());
        if (lookup == null || lookup.source == null || lookup.accepted) return false;
        if (accept) {
            lookup.accepted = true;
            warmPlayerSkin(lookup.source);
            this.readyListeners.forEach(listener -> listener.accept(player.getUUID()));
        } else {
            lookup.source = null;
        }
        return true;
    }

    private void warmPlayerSkin(PlayerSkinSource source) {
        if (this.modelRegions.isEmpty()) return;
        PlayerSkinSource.Key identity = new PlayerSkinSource.Key(source.textureHash(), source.slimModel());
        PlayerSkinSource.Key previous = this.connectedSkins.put(source.playerUuid(), identity);
        if (identity.equals(previous)) return;
        PlayerSkinPreparation preparation = this.bakeCoordinator.prepare(source, this.modelRegions);
        if (previous != null && preparation.state() == State.READY) {
            for (Consumer<UUID> listener : this.readyListeners) listener.accept(source.playerUuid());
        }
    }

    public void removePlayer(UUID playerUuid) {
        this.connectedSkins.remove(playerUuid);
        this.offlineSkinLookups.remove(playerUuid);
    }

    public void addReadyListener(Consumer<UUID> readyListener) {
        this.readyListeners.add(Objects.requireNonNull(readyListener, "readyListener"));
    }

    public void addDefaultReadyListener(Runnable listener) {
        this.defaultReadyListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    public void cancelPendingBakes() {
        this.sourceGeneration++;
        this.catalogRevision++;
        this.configuredDefault = null;
        this.pendingDefaults = List.of();
        this.namedSources.clear();
        this.connectedSkins.clear();
        this.offlineSkinLookups.clear();
        this.bakeCoordinator.cancelPendingBakes();
    }

    public SkinProcessingStats processingStats() {
        return this.bakeCoordinator.processingStats();
    }

    private void notifyDefaultReady() {
        for (ServerPlayer player : EmoteMod.SERVER.getPlayerList().getPlayers()) {
            for (Consumer<UUID> listener : this.readyListeners) listener.accept(player.getUUID());
        }
        this.defaultReadyListeners.forEach(Runnable::run);
    }

    private void notifySkinReady(UUID playerUuid, long generation, boolean failed) {
        if (!this.bakeCoordinator.isCurrent(generation)) return;
        EmoteMod.SERVER.execute(() -> {
            if (!this.bakeCoordinator.isCurrent(generation)) return;
            if (this.embeddedSources.contains(playerUuid)) {
                if (!failed) publishDefault();
                notifyDefaultReady();
            }
            else {
                for (Consumer<UUID> listener : this.readyListeners) listener.accept(playerUuid);
                this.defaultReadyListeners.forEach(Runnable::run);
                ServerPlayer player = EmoteMod.SERVER.getPlayerList().getPlayer(playerUuid);
                if (failed && player != null) player.sendSystemMessage(Component.literal("Your skin could not be prepared. Emotes may use a default skin. Ask a server administrator to check the server log."));
            }
        });
    }

    private OfflineSkinLookup offlineSkinLookup(ServerPlayer player) {
        MinecraftServer server = EmoteMod.SERVER;
        if (server.usesAuthentication()) return null;
        UUID playerUuid = player.getUUID();
        OfflineSkinLookup existing = this.offlineSkinLookups.get(playerUuid);
        if (existing != null) return existing;

        OfflineSkinLookup lookup = new OfflineSkinLookup();
        this.offlineSkinLookups.put(playerUuid, lookup);
        String name = player.getGameProfile().name();
        var services = server.services();
        var sessionService = services.sessionService();
        // The server's name cache can already contain the UUID assigned at offline login.
        CompletableFuture.supplyAsync(() -> services.profileRepository()
            .findProfileByName(name)
            .map(account -> sessionService.fetchProfile(account.id(), true))
            .map(ProfileResult::profile)
            .map(profile -> PlayerSkinSource.fromProfile(profile, sessionService, playerUuid))
            .orElse(null), Util.nonCriticalIoPool()).orTimeout(15, TimeUnit.SECONDS)
            .whenComplete((source, exception) -> server.execute(() -> {
                if (this.offlineSkinLookups.get(playerUuid) != lookup) return;
                lookup.resolving = false;
                if (exception != null) {
                    EmoteMod.LOGGER.debug("Could not resolve Mojang skin for offline player {}", name, exception);
                    return;
                }
                ServerPlayer connected = server.getPlayerList().getPlayer(playerUuid);
                if (source == null || connected == null) return;
                lookup.source = source;
                connected.sendSystemMessage(Component.literal("[Emote] A Mojang account with your username has a skin. Use it for emotes this session? ")
                    .append(Component.literal("[Use Skin]").withStyle(style -> style.withColor(ChatFormatting.GREEN)
                        .withClickEvent(new ClickEvent.RunCommand("/emote skin accept"))))
                    .append(" ")
                    .append(Component.literal("[Keep Default]").withStyle(style -> style.withColor(ChatFormatting.YELLOW)
                        .withClickEvent(new ClickEvent.RunCommand("/emote skin decline")))));
            }));
        return lookup;
    }

    private PlayerSkinSource resolveProfileSkinSource(ServerPlayer player) {
        try {
            return PlayerSkinSource.fromProfile(player.getGameProfile(), EmoteMod.SERVER.services().sessionService());
        } catch (RuntimeException exception) {
            EmoteMod.LOGGER.warn("Could not resolve player skin; using any prepared default skin", exception);
            return null;
        }
    }

    private static final class OfflineSkinLookup {
        private PlayerSkinSource source;
        private boolean resolving = true;
        private boolean accepted;
    }

    public record Preparation(Map<String, Map<PlayerSkinRegion, String>> textures, State state, int progressPercent) {
        public boolean ready() { return this.state == State.READY; }
        public boolean preparing() { return this.state == State.PREPARING; }
    }
}
