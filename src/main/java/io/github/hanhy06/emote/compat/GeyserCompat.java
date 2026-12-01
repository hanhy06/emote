package io.github.hanhy06.emote.compat;

import com.mojang.datafixers.util.Pair;
import io.github.hanhy06.emote.EmoteMod;
import io.github.hanhy06.emote.api.PlayResult;
import io.github.hanhy06.emote.api.PlaySource;
import io.github.hanhy06.emote.api.PlaybackPlacement;
import io.github.hanhy06.emote.api.PlaybackState;
import io.github.hanhy06.emote.api.PlaybackStopReason;
import io.github.hanhy06.emote.application.EmotePlayService;
import io.github.hanhy06.emote.config.ConfigManager;
import io.github.hanhy06.emote.config.GeyserConfig;
import io.github.hanhy06.emote.content.EmoteCatalog;
import io.github.hanhy06.emote.content.PreparedEmote;
import io.github.hanhy06.emote.mixin.accessor.EntitySharedFlagsAccessor;
import io.github.hanhy06.emote.playback.PlaybackSession;
import io.github.hanhy06.emote.playback.PlaybackStateListener;
import io.github.hanhy06.emote.playback.PlayerPlaybackManager;
import io.github.hanhy06.emote.playback.PlayerPlaybackState;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class GeyserCompat implements PlaybackStateListener {
    public static GeyserCompat INSTANCE;

    private final ConfigManager configs;
    private final EmotePlayService play;
    private final EmoteCatalog catalog;
    private final Map<Integer, NativePlayback> nativePlaybacks = new HashMap<>();
    private volatile @Nullable MinecraftServer server;
    private @Nullable GeyserBridge gateway;

    public GeyserCompat(ConfigManager configs, EmotePlayService play, EmoteCatalog catalog) {
        this.configs = configs;
        this.play = play;
        this.catalog = catalog;
    }

    public void register() {
        if (!FabricLoader.getInstance().isModLoaded("geyser-fabric")) return;
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            this.gateway = new GeyserBridge(this);
            this.server = server;
            EmoteMod.LOGGER.info("Enabled Geyser emote compatibility");
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> {
            this.server = null;
            this.gateway.close();
            this.gateway = null;
            this.nativePlaybacks.clear();
        });
    }

    boolean receive(UUID playerId, String bedrockId) {
        MinecraftServer server = this.server;
        GeyserConfig config = this.configs.getGeyserConfig();
        if (server == null || !config.enabled()) return false;
        String emoteId = config.toEmote(bedrockId, this.catalog.emotes().stream().map(PreparedEmote::id).toList());
        if (emoteId == null) return false;
        server.execute(() -> {
            if (this.server != server || this.configs.getGeyserConfig() != config) return;
            ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            if (player == null) return;
            PlayResult result = this.play.play(player, emoteId, PlaySource.GEYSER);
            if (result instanceof PlayResult.Success) {
                PlayerPlaybackManager playback = PlayerPlaybackManager.INSTANCE;
                addNativePlayback(new NativePlayback(playback.findActive(playerId), player, playback.playerState(playerId), bedrockId, true));
            } else if (result instanceof PlayResult.Failure failure) {
                player.sendSystemMessage(failure.errorMessage());
            }
        });
        return true;
    }

    @Override
    public void onRegistered(ServerPlayer player, PlaybackSession session, PlayerPlaybackState playerState) {
        GeyserConfig config = this.configs.getGeyserConfig();
        if (this.gateway == null || !config.enabled() || session.view().getPlacement().mode() != PlaybackPlacement.Mode.ACTOR) return;
        String bedrockId = config.toBedrock(session.emoteId());
        if (bedrockId != null) addNativePlayback(new NativePlayback(session, player, playerState, bedrockId, false));
    }

    private void addNativePlayback(NativePlayback playback) {
        this.nativePlaybacks.put(playback.player().getId(), playback);
        playback.session().scene().setViewerFilter(viewer -> !this.gateway.isBedrock(viewer.getUUID()));
    }

    @Override
    public void onStarted(ServerPlayer player, PlaybackSession session, PlayerPlaybackState playerState) {
        NativePlayback playback = this.nativePlaybacks.get(player.getId());
        if (playback == null || playback.session() != session) return;
        for (ServerPlayer viewer : PlayerLookup.tracking(player)) {
            if (this.gateway.isBedrock(viewer.getUUID())) this.gateway.showEmote(viewer.getUUID(), player.getUUID(), playback.bedrockId());
        }
        if (!playback.bedrockInput() && this.gateway.isBedrock(player.getUUID())) {
            this.gateway.showEmote(player.getUUID(), player.getUUID(), playback.bedrockId());
        }
    }

    @Override
    public void onStopped(ServerPlayer player, PlaybackSession session, PlayerPlaybackState playerState, PlaybackStopReason reason) {
        this.nativePlaybacks.computeIfPresent(player.getId(), (_, current) -> current.session() == session ? null : current);
    }

    @Override
    public void onCancelled(ServerPlayer player, PlaybackSession session, PlayerPlaybackState playerState, PlaybackStopReason reason) {
        onStopped(player, session, playerState, reason);
    }

    public Packet<?> forViewer(ServerPlayer viewer, Packet<?> packet) {
        if (this.gateway == null || this.nativePlaybacks.isEmpty()
            || !(packet instanceof ClientboundSetEntityDataPacket || packet instanceof ClientboundSetEquipmentPacket || packet instanceof ClientboundBundlePacket)
            || !this.gateway.isBedrock(viewer.getUUID())) return packet;
        return rewrite(packet);
    }

    private Packet<?> rewrite(Packet<?> packet) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>();
            boolean changed = false;
            for (Packet<? super ClientGamePacketListener> child : bundle.subPackets()) {
                @SuppressWarnings("unchecked")
                var rewritten = (Packet<? super ClientGamePacketListener>) rewrite(child);
                packets.add(rewritten);
                changed |= rewritten != child;
            }
            return changed ? new ClientboundBundlePacket(packets) : packet;
        }
        int entityId = switch (packet) {
            case ClientboundSetEntityDataPacket data -> data.id();
            case ClientboundSetEquipmentPacket equipment -> equipment.getEntity();
            default -> -1;
        };
        NativePlayback playback = this.nativePlaybacks.get(entityId);
        if (playback == null || playback.session().state() != PlaybackState.RUNNING || !playback.state().behavior().hidden()) return packet;
        if (packet instanceof ClientboundSetEquipmentPacket equipment) {
            List<Pair<EquipmentSlot, ItemStack>> slots = equipment.getSlots().stream()
                .map(slot -> Pair.of(slot.getFirst(), playback.player().getItemBySlot(slot.getFirst()).copy())).toList();
            return new ClientboundSetEquipmentPacket(entityId, slots);
        }
        ClientboundSetEntityDataPacket metadata = (ClientboundSetEntityDataPacket) packet;
        int flagsId = EntitySharedFlagsAccessor.emote$getSharedFlagsId().id();
        return restoreVisibility(metadata, flagsId, playback.state().wasInvisible());
    }

    static ClientboundSetEntityDataPacket restoreVisibility(ClientboundSetEntityDataPacket packet, int flagsId, boolean wasInvisible) {
        List<SynchedEntityData.DataValue<?>> values = new ArrayList<>(packet.packedItems());
        for (int index = 0; index < values.size(); index++) {
            SynchedEntityData.DataValue<?> value = values.get(index);
            if (value.id() == flagsId && value.value() instanceof Byte flags) {
                @SuppressWarnings("unchecked")
                SynchedEntityData.DataValue<Byte> sharedFlags = (SynchedEntityData.DataValue<Byte>) value;
                byte visibleFlags = (byte) (wasInvisible ? flags | 0x20 : flags & ~0x20);
                if (flags == visibleFlags) return packet;
                values.set(index, new SynchedEntityData.DataValue<>(flagsId, sharedFlags.serializer(), visibleFlags));
                return new ClientboundSetEntityDataPacket(packet.id(), values);
            }
        }
        return packet;
    }

    private record NativePlayback(PlaybackSession session, ServerPlayer player, PlayerPlaybackState state, String bedrockId, boolean bedrockInput) {}
}
