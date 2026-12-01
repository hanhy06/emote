package io.github.hanhy06.emote.network;

import io.github.hanhy06.emote.network.VirtualDisplaySender.DisplayPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.syncher.SynchedEntityData;

import java.util.*;
import java.util.function.Function;

final class DisplayPacketQueue {
    private final List<QueuedPacket> orderedPackets = new ArrayList<>();
    private final Map<Long, QueuedPacket> coalescedPoses = new LinkedHashMap<>();
    private long nextPoseOrder;

    boolean isEmpty() {
        return this.orderedPackets.isEmpty() && this.coalescedPoses.isEmpty();
    }

    void addAll(List<DisplayPacket> packets) {
        for (DisplayPacket packet : packets) {
            long poseKey = packet.poseKey();
            if (poseKey != 0) {
                QueuedPacket queuedPose = this.coalescedPoses.remove(poseKey);
                if (queuedPose == null) {
                    queuedPose = new QueuedPacket(packet);
                } else {
                    queuedPose.replace(packet);
                }
                queuedPose.order = this.nextPoseOrder++;
                this.coalescedPoses.put(poseKey, queuedPose);
            } else {
                switch (packet.packet()) {
                    case ClientboundRemoveEntitiesPacket removal -> {
                        for (int id : removal.getEntityIds()) {
                            this.coalescedPoses.remove(poseKey(id, false));
                            this.coalescedPoses.remove(poseKey(id, true));
                        }
                    }
                    case ClientboundSetEntityDataPacket metadata -> {
                        // Keep earlier poses on this entity ahead of an ordered content change.
                        var movement = this.coalescedPoses.remove(poseKey(metadata.id(), false));
                        var transform = this.coalescedPoses.remove(poseKey(metadata.id(), true));
                        if (transform != null && movement != null && transform.order < movement.order) {
                            this.orderedPackets.add(transform);
                            this.orderedPackets.add(movement);
                        } else {
                            if (movement != null) this.orderedPackets.add(movement);
                            if (transform != null) this.orderedPackets.add(transform);
                        }
                    }
                    default -> {}
                }
                this.orderedPackets.add(new QueuedPacket(packet));
            }
        }
    }

    List<DisplayPacket> drain(Function<ClientboundSetEntityDataPacket, DisplayPacket> wrapMergedMetadata) {
        List<DisplayPacket> result = new ArrayList<>(this.orderedPackets.size() + this.coalescedPoses.size());
        for (QueuedPacket packet : this.orderedPackets) result.add(packet.finish(wrapMergedMetadata));
        for (QueuedPacket packet : this.coalescedPoses.values()) result.add(packet.finish(wrapMergedMetadata));
        this.orderedPackets.clear();
        this.coalescedPoses.clear();
        return result;
    }

    static long poseKey(int entityId, boolean metadata) {
        return (long) entityId << 1 | (metadata ? 1 : 0);
    }

    private static final class QueuedPacket {
        private DisplayPacket latest;
        private Map<Integer, SynchedEntityData.DataValue<?>> mergedFields;
        private long order;

        private QueuedPacket(DisplayPacket packet) {
            this.latest = packet;
        }

        private void replace(DisplayPacket packet) {
            if (packet.packet() instanceof ClientboundSetEntityDataPacket metadata) {
                if (this.mergedFields == null) {
                    this.mergedFields = new HashMap<>();
                    for (var value : ((ClientboundSetEntityDataPacket) this.latest.packet()).packedItems()) {
                        this.mergedFields.put(value.id(), value);
                    }
                }
                for (var value : metadata.packedItems()) this.mergedFields.put(value.id(), value);
            }
            this.latest = packet;
        }

        private DisplayPacket finish(Function<ClientboundSetEntityDataPacket, DisplayPacket> wrapMergedMetadata) {
            if (this.mergedFields != null && this.latest.packet() instanceof ClientboundSetEntityDataPacket metadata
                && this.mergedFields.size() != metadata.packedItems().size()) {
                var fields = this.mergedFields.values().stream().sorted(Comparator.comparingInt(SynchedEntityData.DataValue::id)).toList();
                return wrapMergedMetadata.apply(new ClientboundSetEntityDataPacket(metadata.id(), fields));
            }
            return this.latest;
        }
    }
}
