package io.github.hanhy06.emote.compat;

import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.entity.type.player.GeyserAvatarEntity;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.bedrock.ClientEmoteEvent;

import java.util.UUID;

// Loaded only when Geyser-Fabric is installed; the rest of the mod has no Geyser API types.
final class GeyserBridge implements GeyserCompat.Gateway {
    private final GeyserApi api = GeyserApi.api();
    private final EventRegistrar registrar = EventRegistrar.of(this);

    GeyserBridge(GeyserCompat compat) {
        this.api.eventBus().subscribe(this.registrar, ClientEmoteEvent.class, event -> {
            if (!event.isCancelled() && compat.receive(event.connection().javaUuid(), event.emoteId())) event.setCancelled(true);
        });
    }

    @Override
    public boolean isBedrock(UUID playerId) { return this.api.connectionByUuid(playerId) != null; }

    @Override
    public void showEmote(UUID viewerId, UUID actorId, String bedrockId) {
        var connection = this.api.connectionByUuid(viewerId);
        if (connection == null) return;
        if (connection.entities().byUuid(actorId) instanceof GeyserAvatarEntity avatar) avatar.showEmote(bedrockId, true);
    }

    @Override
    public void close() { this.api.eventBus().unregisterAll(this.registrar); }
}
