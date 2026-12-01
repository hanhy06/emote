package io.github.hanhy06.emote.mixin;

import io.github.hanhy06.emote.compat.GeyserCompat;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(ServerCommonPacketListenerImpl.class)
abstract class ServerCommonPacketListenerMixin {
    @ModifyVariable(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V", at = @At("HEAD"), argsOnly = true)
    private Packet<?> emote$bedrockVisibility(Packet<?> packet) {
        if (GeyserCompat.INSTANCE != null && (Object) this instanceof ServerGamePacketListenerImpl listener) {
            return GeyserCompat.INSTANCE.forViewer(listener.player, packet);
        }
        return packet;
    }
}
