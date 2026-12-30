package io.github.hanhy06.emote.playback;

import io.github.hanhy06.emote.EmoteMod;
import io.github.hanhy06.emote.api.PlaybackPlacement;
import io.github.hanhy06.emote.api.PlaybackStopReason;
import io.github.hanhy06.emote.content.EmoteCatalog;
import io.github.hanhy06.emote.content.PreparedEmote;
import io.github.hanhy06.emote.playback.molang.MolangQueries;
import io.github.hanhy06.emote.skin.PlayerSkinManager;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.item.component.CustomData;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Maintains playback for loaded markers using their {@code emote} and {@code emote_skin} custom data.
 * Completed or reloaded playback restarts on the next tick while the marker remains available.
 */
public final class MarkerPlaybackManager {
    private final PlaybackEngine engine;
    private final EmoteCatalog catalog;
    private final PlayerSkinManager skins;
    private final Map<UUID, Entry> markers = new HashMap<>();
    private long catalogRevision;
    private long skinRevision;
    private boolean running;

    public MarkerPlaybackManager(PlaybackEngine engine, EmoteCatalog catalog, PlayerSkinManager skins) {
        this.engine = engine;
        this.catalog = catalog;
        this.skins = skins;
        catalog.addListener(ignored -> this.catalogRevision++);
        skins.addReadyListener(ignored -> this.skinRevision++);
        skins.addDefaultReadyListener(() -> this.skinRevision++);
    }

    public void register() {
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof Marker marker) {
                this.markers.put(marker.getUUID(), new Entry(marker));
            }
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            if (!(entity instanceof Marker marker)) {
                return;
            }
            UUID markerId = marker.getUUID();
            Entry entry = this.markers.get(markerId);
            if (entry == null || entry.marker != marker) {
                return;
            }
            this.markers.remove(markerId);
            if (entry.session != null) {
                this.engine.stop(entry.session, PlaybackStopReason.ENTITY_UNAVAILABLE);
            }
        });
        ServerLifecycleEvents.SERVER_STARTED.register(server -> this.running = true);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> this.running = false);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> this.markers.clear());
    }

    public void tick() {
        if (!this.running || this.markers.isEmpty()) {
            return;
        }
        long serverTick = EmoteMod.SERVER.getTickCount();
        for (Entry entry : List.copyOf(this.markers.values())) {
            if (entry.marker.isRemoved()) {
                continue;
            }
            CustomData customData = entry.marker.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY);
            MarkerEmoteSettings settings = entry.settings;
            if (customData != entry.customData) {
                settings = MarkerEmoteSettings.read(customData);
                entry.customData = customData;
            }
            if (!settings.equals(entry.settings) || entry.catalogRevision != this.catalogRevision) {
                entry.settings = settings;
                entry.catalogRevision = this.catalogRevision;
                // Retry blocked playback only after its settings or the catalog changes.
                entry.blocked = false;
                entry.nextAttemptTick = serverTick;
                entry.needsStart = true;
            }
            if (settings.emoteId().isEmpty()) {
                if (entry.session != null) {
                    this.engine.stop(entry.session, PlaybackStopReason.MANUAL);
                }
                entry.needsStart = false;
                continue;
            }
            if (!entry.blocked && entry.needsStart && serverTick >= entry.nextAttemptTick) {
                start(entry, serverTick);
            }
            if (entry.session != null && !entry.needsStart && entry.skinRevision != this.skinRevision) {
                entry.skinRevision = this.skinRevision;
                var preparation = this.skins.prepareNamedSkin(entry.settings.skinName(), entry.session.playback().emote());
                if (preparation.ready()) {
                    entry.session.scene().setSkins(preparation.textures());
                } else {
                    this.engine.stop(entry.session, PlaybackStopReason.RELOAD);
                }
            }
        }
    }

    /**
     * Starts or replaces the marker's session once its emote and skin are ready.
     * Pending skins and display limits defer the next attempt by 20 ticks; other start failures block retries.
     */
    private void start(Entry entry, long serverTick) {
        PreparedEmote emote = this.catalog.find(entry.settings.emoteId());
        if (emote == null) {
            entry.blocked = true;
            EmoteMod.LOGGER.warn("Marker {} references unknown emote {}", entry.marker.getUUID(), entry.settings.emoteId());
            if (entry.session != null && this.catalog.find(entry.session.emoteId()) == null) {
                this.engine.stop(entry.session, PlaybackStopReason.EMOTE_REMOVED);
            }
            return;
        }
        var preparation = this.skins.prepareNamedSkin(entry.settings.skinName(), emote);
        if (!preparation.ready()) {
            entry.nextAttemptTick = serverTick + 20;
            return;
        }
        entry.needsStart = false;
        entry.skinRevision = this.skinRevision;
        var lifecycle = new PlaybackEngine.Lifecycle() {
            @Override
            public void onRegistered(PlaybackSession session) {
                entry.session = session;
            }

            @Override
            public @Nullable PlaybackStopReason beforeTick(PlaybackSession session) {
                return entry.marker.isRemoved() || !entry.marker.level().dimension().equals(session.levelKey())
                        ? PlaybackStopReason.ENTITY_UNAVAILABLE
                        : null;
            }

            @Override
            public RootTransform resolveActorPlacement(PlaybackSession session) {
                return RootTransform.create(entry.marker.position(), entry.marker.getYRot());
            }

            @Override
            public float rotationDeadzone(PlaybackSession session) {
                return 0;
            }

            @Override
            public void onClosing(PlaybackSession session) {
                if (entry.session == session) {
                    entry.session = null;
                }
            }

            @Override
            public void onStopped(PlaybackSession session, PlaybackStopReason reason) {
                if (entry.session != null) {
                    return;
                }
                if (reason == PlaybackStopReason.FINISHED || reason == PlaybackStopReason.RELOAD) {
                    entry.needsStart = true;
                    entry.nextAttemptTick = EmoteMod.SERVER.getTickCount() + 1L;
                } else if (reason != PlaybackStopReason.REPLACED) {
                    entry.blocked = true;
                }
            }
        };
        Marker marker = entry.marker;
        ServerLevel level = (ServerLevel) marker.level();
        var result = this.engine.start(
                new PlaybackEngine.Request(
                        level,
                        RootTransform.create(marker.position(), marker.getYRot()),
                        emote,
                        Map.of("actor", marker),
                        MolangQueries.forEntity(marker),
                        EmoteMod.SERVER.createCommandSourceStack()
                                .withEntity(marker)
                                .withLevel(level)
                                .withPosition(marker.position())
                                .withRotation(marker.getRotationVector()),
                        preparation.textures(),
                        lifecycle,
                        PlaybackPlacement.Mode.ACTOR,
                        true
                ),
                entry.session
        );
        if (result instanceof PlaybackEngine.StartResult.Failure failure) {
            if (failure.reason() == PlaybackEngine.FailureReason.DISPLAY_LIMIT) {
                entry.needsStart = true;
                entry.nextAttemptTick = serverTick + 20;
                return;
            }
            entry.blocked = true;
            EmoteMod.LOGGER.warn("Failed to start marker {} emote {}: {}", marker.getUUID(), emote.id(), failure.message());
        }
    }

    private record MarkerEmoteSettings(String emoteId, String skinName) {
        private static final MarkerEmoteSettings EMPTY = new MarkerEmoteSettings("", "");

        private MarkerEmoteSettings {
            emoteId = emoteId.strip();
            skinName = skinName.strip();
        }

        private static MarkerEmoteSettings read(CustomData data) {
            var tag = data.copyTag();
            return new MarkerEmoteSettings(tag.getStringOr("emote", ""), tag.getStringOr("emote_skin", ""));
        }
    }

    private static final class Entry {
        private final Marker marker;
        private CustomData customData = CustomData.EMPTY;
        private MarkerEmoteSettings settings = MarkerEmoteSettings.EMPTY;
        private @Nullable PlaybackSession session;
        private long catalogRevision = -1;
        private long skinRevision;
        private long nextAttemptTick;
        private boolean needsStart;
        private boolean blocked;

        private Entry(Marker marker) {
            this.marker = marker;
        }
    }
}
