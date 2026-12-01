package io.github.hanhy06.emote.network;

import io.github.hanhy06.emote.EmoteMod;
import io.github.hanhy06.emote.mixin.accessor.DisplayAccessor;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.flow.FlowControlHandler;
import io.netty.handler.timeout.ReadTimeoutHandler;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.*;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.zip.Deflater;

public final class VirtualDisplaySender {
    public static final VirtualDisplaySender INSTANCE = new VirtualDisplaySender();

    private final Map<ServerGamePacketListenerImpl, Delivery> deliveries = new HashMap<>();

    private boolean warnedAboutEncodingFailure;
    private @Nullable WireEncoder encoder;
    private Set<Integer> poseFields = Set.of();
    private volatile boolean pendingDeliveries;
    private boolean polymerCore;

    VirtualDisplaySender() {}

    public void start(MinecraftServer server) {
        this.polymerCore = FabricLoader.getInstance().isModLoaded("polymer-core");
        this.poseFields = Set.of(DisplayAccessor.emote$translation().id(), DisplayAccessor.emote$scale().id(),
            DisplayAccessor.emote$leftRotation().id(), DisplayAccessor.emote$rightRotation().id(),
            DisplayAccessor.emote$interpolationStart().id(), DisplayAccessor.emote$interpolationDuration().id(),
            DisplayAccessor.emote$posRotInterpolationDuration().id());
        startEncoder(GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(server.registryAccess())));
    }

    void startEncoder(ProtocolInfo<ClientGamePacketListener> protocol) {
        this.encoder = new WireEncoder(protocol);
    }

    public void stop() {
        if (this.encoder != null) {
            this.encoder.close();
            this.encoder = null;
        }
        this.deliveries.clear();
        this.pendingDeliveries = false;
    }

    public DisplayPacket packet(Packet<?> packet) {
        boolean shareable = !this.polymerCore || !hasContextualMetadata(packet);
        long poseKey = switch (packet) {
            case ClientboundEntityPositionSyncPacket movement -> DisplayPacketQueue.poseKey(movement.id(), false);
            case ClientboundSetEntityDataPacket metadata when metadata.packedItems().stream().allMatch(value -> this.poseFields.contains(value.id())) ->
                DisplayPacketQueue.poseKey(metadata.id(), true);
            default -> 0;
        };
        return new DisplayPacket(packet, shareable, poseKey);
    }

    private static boolean hasContextualMetadata(Packet<?> packet) {
        if (packet instanceof BundlePacket<?> bundle) {
            for (Packet<?> subPacket : bundle.subPackets()) {
                if (hasContextualMetadata(subPacket)) return true;
            }
        }
        if (packet instanceof ClientboundSetEntityDataPacket metadata) {
            return metadata.packedItems().stream().anyMatch(value -> {
                var serializer = value.serializer();
                return serializer == EntityDataSerializers.ITEM_STACK || serializer == EntityDataSerializers.BLOCK_STATE
                    || serializer == EntityDataSerializers.OPTIONAL_BLOCK_STATE || serializer == EntityDataSerializers.COMPONENT
                    || serializer == EntityDataSerializers.OPTIONAL_COMPONENT;
            });
        }
        return false;
    }

    byte @Nullable [] frame(DisplayPacket packet, int compressionThreshold) {
        if (!packet.shareable || packet.serializationFailed) return null;
        if (compressionThreshold == packet.firstCompressionThreshold) return packet.firstFrame;
        if (packet.firstCompressionThreshold == Integer.MIN_VALUE) {
            packet.firstCompressionThreshold = compressionThreshold;
            return packet.firstFrame = encode(packet, compressionThreshold);
        }
        if (packet.otherFrames == null) packet.otherFrames = new HashMap<>();
        if (!packet.otherFrames.containsKey(compressionThreshold)) packet.otherFrames.put(compressionThreshold, encode(packet, compressionThreshold));
        return packet.otherFrames.get(compressionThreshold);
    }

    private byte @Nullable [] encode(DisplayPacket packet, int compressionThreshold) {
        try {
            if (packet.payloads == null) packet.payloads = this.encoder.serialize(packet.packet());
            return this.encoder.frame(packet.payloads, compressionThreshold);
        } catch (RuntimeException exception) {
            if (packet.payloads == null) packet.serializationFailed = true;
            if (!this.warnedAboutEncodingFailure) {
                this.warnedAboutEncodingFailure = true;
                EmoteMod.LOGGER.warn("Could not encode virtual display packet {}", packet.packet().type(), exception);
            }
            return null;
        }
    }

    public boolean hasPendingDeliveries() { return this.pendingDeliveries; }

    public void viewerChangedWorld(ServerGamePacketListenerImpl viewer) {
        ((SocketConnection) viewer.getPacketContext().orElseThrow(PacketContext.CONNECTION)).emote$invalidateDisplayPackets();
    }

    public void send(Map<ServerGamePacketListenerImpl, List<DisplayPacket>> updates) {
        this.deliveries.values().removeIf(delivery -> !delivery.isCurrent());
        Map<BatchKey, WriteBatch> sharedBatches = new HashMap<>();
        Map<ClientboundSetEntityDataPacket, DisplayPacket> mergedMetadata = new HashMap<>();
        updates.forEach((viewer, packets) -> {
            Delivery delivery = this.deliveries.get(viewer);
            if (delivery == null) {
                Connection connection = viewer.getPacketContext().orElseThrow(PacketContext.CONNECTION);
                delivery = new Delivery(viewer, connection);
                if (!(delivery.channel instanceof SocketChannel)) {
                    for (DisplayPacket packet : packets) viewer.send(packet.packet());
                    return;
                }
                if (!delivery.isCurrent()) return;
                this.deliveries.put(viewer, delivery);
            }
            if (delivery.pendingPackets.isEmpty() && delivery.canWrite()) {
                delivery.submit(packets, sharedBatches);
            } else {
                delivery.pendingPackets.addAll(packets);
            }
        });
        for (Iterator<Delivery> iterator = this.deliveries.values().iterator(); iterator.hasNext();) {
            Delivery delivery = iterator.next();
            if (!delivery.pendingPackets.isEmpty() && delivery.canWrite()) {
                delivery.submit(delivery.pendingPackets.drain(packet -> mergedMetadata.computeIfAbsent(packet, this::packet)), sharedBatches);
            }
            if (delivery.pendingPackets.isEmpty() && !delivery.writeScheduled) iterator.remove();
        }
        this.pendingDeliveries = !this.deliveries.isEmpty();
    }

    private WriteBatch prepareBatch(List<DisplayPacket> packets, int compressionThreshold) {
        List<WireWrite> writes = new ArrayList<>();
        List<byte[]> frames = new ArrayList<>();
        for (DisplayPacket packet : packets) {
            byte[] frame = frame(packet, compressionThreshold);
            if (frame == null) {
                if (!frames.isEmpty()) writes.add(join(frames));
                frames.clear();
                writes.add(new WireWrite(null, packet.packet(), 0));
            } else {
                frames.add(frame);
            }
        }
        if (!frames.isEmpty()) writes.add(join(frames));
        return new WriteBatch(packets.stream().<Packet<?>>map(DisplayPacket::packet).toList(), writes);
    }

    private static WireWrite join(List<byte[]> frames) {
        if (frames.size() == 1) return new WireWrite(frames.getFirst(), null, 1);
        int bytes = 0;
        for (byte[] frame : frames) bytes = Math.addExact(bytes, frame.length);
        byte[] joined = new byte[bytes];
        int offset = 0;
        for (byte[] frame : frames) {
            System.arraycopy(frame, 0, joined, offset, frame.length);
            offset += frame.length;
        }
        return new WireWrite(joined, null, frames.size());
    }

    private static @Nullable ChannelHandlerContext compatiblePrepender(Channel channel, int compressionThreshold) {
        var pipeline = channel.pipeline();
        var prepender = pipeline.context("prepender");
        if (prepender == null || !(prepender.handler().getClass() == Varint21LengthFieldPrepender.class
            || kryptonHandler(prepender.handler(), "pipeline.MinecraftVarintPrepender"))) {
            return null;
        }
        var encoder = pipeline.get("encoder");
        if (!(encoder instanceof PacketEncoder<?> && ((EncoderProtocol) encoder).emote$protocol() == ConnectionProtocol.PLAY)) return null;
        var compressionEncoder = pipeline.get("compress");
        if (compressionThreshold < 0
            ? compressionEncoder != null
            : !(compressionEncoder instanceof CompressionEncoder vanilla && compressionEncoder.getClass() == CompressionEncoder.class
                && vanilla.getThreshold() == compressionThreshold || kryptonHandler(compressionEncoder, "compression.MinecraftCompressEncoder"))) {
            return null;
        }

        boolean afterPrepender = false;
        for (String name : pipeline.names()) {
            var handler = pipeline.get(name);
            if (!(handler instanceof ChannelOutboundHandler)) continue;
            if (handler.getClass() == FlowControlHandler.class) continue;
            boolean allowed = switch (name) {
                case "prepender" -> afterPrepender = true;
                case "compress", "encoder" -> afterPrepender;
                case "unbundler" -> afterPrepender && handler.getClass() == PacketBundleUnpacker.class;
                case "fabric:splitter" -> afterPrepender
                    && handler.getClass().getName().equals("net.fabricmc.fabric.impl.networking.splitter.FabricPacketSplitter");
                case "hackfix" -> afterPrepender && handler.getClass().getEnclosingClass() == Connection.class;
                case "timeout" -> handler.getClass() == ReadTimeoutHandler.class;
                case "encrypt" -> !afterPrepender && (handler.getClass() == CipherEncoder.class
                    || kryptonHandler(handler, "pipeline.MinecraftCipherEncoder"));
                default -> false;
            };
            if (!allowed) return null;
        }
        return prepender;
    }

    private static boolean kryptonHandler(@Nullable Object handler, String name) {
        return handler != null && handler.getClass().getName().equals("me.steinborn.krypton.mod.shared.network." + name);
    }

    private static void writeFrame(ChannelHandlerContext prepender, byte[] frame, boolean encrypted) {
        // Krypton's cipher can encrypt its input in place.
        ByteBuf bytes = encrypted ? prepender.alloc().ioBuffer(frame.length).writeBytes(frame)
            : Unpooled.wrappedBuffer(frame);
        prepender.write(bytes);
    }

    private final class Delivery {
        private final ServerGamePacketListenerImpl viewer;
        private final Connection connection;
        private final SocketConnection transport;
        private final Channel channel;
        private final int displayEpoch;
        private final DisplayPacketQueue pendingPackets = new DisplayPacketQueue();
        private volatile boolean writeScheduled;

        private Delivery(ServerGamePacketListenerImpl viewer, Connection connection) {
            this.viewer = viewer;
            this.connection = connection;
            this.transport = (SocketConnection) connection;
            this.channel = this.transport.emote$channel();
            this.displayEpoch = this.transport.emote$displayEpoch();
        }

        private boolean isCurrent() {
            return this.channel.isActive()
                && this.connection.getPacketListener() == this.viewer
                && this.displayEpoch == this.transport.emote$displayEpoch();
        }

        private boolean canWrite() {
            return !this.writeScheduled && this.channel.isWritable();
        }

        private void submit(List<DisplayPacket> packets, Map<BatchKey, WriteBatch> sharedBatches) {
            int compressionThreshold = this.transport.emote$compressionThreshold();
            WriteBatch batch = sharedBatches.computeIfAbsent(
                new BatchKey(compressionThreshold, packets), key -> prepareBatch(key.packets(), key.compressionThreshold()));
            this.writeScheduled = true;
            this.channel.eventLoop().execute(() -> {
                try {
                    if (isCurrent()) write(batch, compressionThreshold);
                } finally {
                    this.writeScheduled = false;
                }
            });
        }

        private void write(WriteBatch batch, int compressionThreshold) {
            var prepender = this.transport.emote$compressionThreshold() == compressionThreshold
                ? compatiblePrepender(this.channel, compressionThreshold) : null;
            if (prepender == null) {
                for (Packet<?> packet : batch.packets()) this.viewer.send(packet);
                return;
            }
            boolean encrypted = this.channel.pipeline().get("encrypt") != null;
            boolean needsFlush = false;
            for (WireWrite write : batch.writes()) {
                if (write.packet() != null) {
                    this.viewer.send(write.packet());
                    needsFlush = false;
                } else {
                    this.transport.emote$countDisplayPackets(write.packetCount());
                    writeFrame(prepender, write.frame(), encrypted);
                    needsFlush = true;
                }
            }
            if (needsFlush) prepender.flush();
        }
    }

    private record BatchKey(int compressionThreshold, List<DisplayPacket> packets) {}

    private record WireWrite(byte @Nullable [] frame, @Nullable Packet<?> packet, int packetCount) {}

    private record WriteBatch(List<Packet<?>> packets, List<WireWrite> writes) {}

    public interface EncoderProtocol {
        ConnectionProtocol emote$protocol();
    }

    public interface SocketConnection {
        Channel emote$channel();
        int emote$compressionThreshold();
        int emote$displayEpoch();
        void emote$invalidateDisplayPackets();
        void emote$countDisplayPackets(int count);
    }

    public static final class DisplayPacket {
        private final Packet<?> packet;
        private final boolean shareable;
        private final long poseKey;
        private @Nullable List<WirePayload> payloads;
        private boolean serializationFailed;
        private int firstCompressionThreshold = Integer.MIN_VALUE;
        private byte @Nullable [] firstFrame;
        private @Nullable Map<Integer, byte[]> otherFrames;

        DisplayPacket(Packet<?> packet, boolean shareable, long poseKey) {
            this.packet = packet;
            this.shareable = shareable;
            this.poseKey = poseKey;
        }

        Packet<?> packet() { return this.packet; }
        long poseKey() { return this.poseKey; }
    }

    private static final class WirePayload {
        private final byte[] bytes;
        private byte @Nullable [] compressed;

        private WirePayload(byte[] bytes) {
            this.bytes = bytes;
        }
    }

    private static final class WireEncoder implements AutoCloseable {
        private final ProtocolInfo<ClientGamePacketListener> protocol;
        private final ByteBuf payload = Unpooled.buffer();
        private final ByteBuf compressed = Unpooled.buffer();
        private final ByteBuf framed = Unpooled.buffer();
        private final Deflater deflater = new Deflater();
        private final byte[] deflateBuffer = new byte[8192];

        private WireEncoder(ProtocolInfo<ClientGamePacketListener> protocol) {
            this.protocol = protocol;
        }

        private List<WirePayload> serialize(Packet<?> packet) {
            List<WirePayload> packets = new ArrayList<>();
            this.protocol.bundlerInfo().unbundlePacket(packet, part -> packets.add(serializePacket(part)));
            return packets;
        }

        @SuppressWarnings("unchecked")
        private WirePayload serializePacket(Packet<?> packet) {
            this.payload.clear();
            this.protocol.codec().encode(this.payload, (Packet<? super ClientGamePacketListener>) packet);
            return new WirePayload(ByteBufUtil.getBytes(this.payload));
        }

        private byte[] frame(List<WirePayload> packets, int compressionThreshold) {
            this.framed.clear();
            for (WirePayload packet : packets) writePacket(packet, compressionThreshold);
            return ByteBufUtil.getBytes(this.framed);
        }

        private void writePacket(WirePayload packet, int compressionThreshold) {
            int length = packet.bytes.length;
            if (compressionThreshold >= 0 && length > 8_388_608) throw new IllegalArgumentException("Display packet exceeds the compression size limit: " + length);
            boolean deflated = compressionThreshold >= 0 && length >= compressionThreshold;
            if (deflated && packet.compressed == null) packet.compressed = compress(packet.bytes);
            byte[] body = deflated ? packet.compressed : packet.bytes;
            int uncompressedPrefix = compressionThreshold >= 0 && !deflated ? 1 : 0;
            int bodySize = body.length + uncompressedPrefix;
            int lengthPrefix = VarInt.getByteSize(bodySize);
            if (lengthPrefix > 3) throw new IllegalArgumentException("Display packet exceeds the frame size limit: " + bodySize);
            VarInt.write(this.framed, bodySize);
            if (uncompressedPrefix != 0) this.framed.writeByte(0);
            this.framed.writeBytes(body);
        }

        private byte[] compress(byte[] bytes) {
            this.compressed.clear();
            VarInt.write(this.compressed, bytes.length);
            try {
                this.deflater.setInput(bytes);
                this.deflater.finish();
                while (!this.deflater.finished()) {
                    int written = this.deflater.deflate(this.deflateBuffer);
                    this.compressed.writeBytes(this.deflateBuffer, 0, written);
                }
            } finally {
                this.deflater.reset();
            }
            return ByteBufUtil.getBytes(this.compressed);
        }

        @Override
        public void close() {
            this.payload.release();
            this.compressed.release();
            this.framed.release();
            this.deflater.end();
        }
    }
}
