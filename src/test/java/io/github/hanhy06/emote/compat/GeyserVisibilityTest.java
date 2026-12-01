package io.github.hanhy06.emote.compat;

import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GeyserVisibilityTest {
    @Test
    void restoresBedrockVisibilityWithoutMutatingTheSharedJavaPacketOrOtherFlags() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var unrelated = new SynchedEntityData.DataValue<>(2, EntityDataSerializers.INT, 42);
        var shared = new ClientboundSetEntityDataPacket(15, List.of(
            new SynchedEntityData.DataValue<>(0, EntityDataSerializers.BYTE, (byte) 0x61), unrelated));

        var bedrock = GeyserCompat.restoreVisibility(shared, 0, false);

        assertEquals((byte) 0x41, bedrock.packedItems().getFirst().value());
        assertEquals((byte) 0x61, shared.packedItems().getFirst().value());
        assertSame(unrelated, bedrock.packedItems().get(1));
        assertEquals(shared.id(), bedrock.id());
        assertSame(shared, GeyserCompat.restoreVisibility(shared, 0, true));
        assertSame(shared, GeyserCompat.restoreVisibility(shared, 5, false));
    }
}
