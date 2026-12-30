package io.github.hanhy06.emote.playback;

import com.google.common.collect.ImmutableMultimap;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.math.Transformation;
import io.github.hanhy06.emote.api.animation.EmoteAnimation;
import io.github.hanhy06.emote.content.DisplayData;
import io.github.hanhy06.emote.content.PreparedEmote;
import io.github.hanhy06.emote.mixin.accessor.BlockDisplayAccessor;
import io.github.hanhy06.emote.mixin.accessor.DisplayAccessor;
import io.github.hanhy06.emote.mixin.accessor.ItemDisplayAccessor;
import io.github.hanhy06.emote.mixin.accessor.TextDisplayAccessor;
import io.github.hanhy06.emote.skin.SkinBinding;
import io.github.hanhy06.emote.skin.model.PlayerSkinRegion;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.network.chat.ResolutionContext;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.item.component.TypedEntityData;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Applies playback poses, visibility, skins and NBT to a scene's virtual displays.
 * Placement is prepared before frame calculation and committed afterward on the server thread.
 */
public final class PlaybackScene implements EmotePlayback.PoseTarget {
    private static final String SKIN_PROFILE_NAME = "emote";
    private static final int RESPONSIVE_INTERPOLATION_TICKS = 1;
    private static final int VIEW_ROTATION_INTERPOLATION_TICKS = 3;
    private static final float TRANSFORM_UPDATE_EPSILON = 1e-5F;

    private final ServerLevel level;
    private final PreparedEmote emote;
    private final VirtualDisplayTracker displays;
    private final Map<String, NodeInstance> nodes;
    private final List<AttachmentInstance> displayAttachments;

    private RootTransform root;
    private Map<String, Map<PlayerSkinRegion, String>> skins = Map.of();
    private @Nullable Map<PlayerSkinRegion, String> appliedSkin;
    private @Nullable String skinAnimationId;
    private float viewYaw;
    private RootTransform preparedRoot;
    private float preparedViewYaw;
    private Placement preparedPlacement;
    private Predicate<ServerPlayer> viewerFilter = _ -> true;

    private PlaybackScene(
            ServerLevel level,
            RootTransform root,
            PreparedEmote emote,
            VirtualDisplayTracker displays,
            Map<String, NodeInstance> nodes
    ) {
        this.level = Objects.requireNonNull(level, "level");
        this.root = Objects.requireNonNull(root, "root");
        this.emote = Objects.requireNonNull(emote, "emote");
        this.displays = displays;
        this.nodes = Map.copyOf(nodes);
        this.displayAttachments = this.nodes.values().stream()
                .flatMap(node -> node.attachments().values().stream())
                .filter(attachment -> !attachment.isAnchor())
                .toList();
        this.viewYaw = root.yaw();
    }

    @Override
    public RootTransform root() {
        return this.root;
    }

    public Map<String, NodeInstance> nodes() {
        return this.nodes;
    }

    public int displayEntityCount() {
        return this.displayAttachments.size();
    }

    public float viewYaw() {
        return this.viewYaw;
    }

    ServerLevel level() {
        return this.level;
    }

    List<AttachmentInstance> displayAttachments() {
        return this.displayAttachments;
    }

    public void setViewerFilter(Predicate<ServerPlayer> filter) {
        this.viewerFilter = Objects.requireNonNull(filter);
    }

    boolean isVisibleTo(ServerPlayer player) {
        return this.viewerFilter.test(player);
    }

    /**
     * Stages position and viewing direction without changing display entities.
     * The root rotation is preserved; yaw changes within the deadzone leave the viewing direction unchanged.
     */
    public void preparePlacement(RootTransform placement, float rotationDeadzone) {
        this.preparedRoot = new RootTransform(placement.position(), this.root.yaw(), this.root.rotationMatrix());
        float difference = Mth.wrapDegrees(placement.yaw() - this.viewYaw);
        this.preparedViewYaw = Math.abs(difference) > rotationDeadzone
                ? Mth.wrapDegrees(this.viewYaw + difference - Math.copySign(rotationDeadzone, difference))
                : this.viewYaw;
        float previousRelativeYaw = this.root.relativeYaw(this.viewYaw);
        float relativeYaw = this.preparedRoot.relativeYaw(this.preparedViewYaw);
        this.preparedPlacement = new Placement(
                this.preparedRoot.position().equals(this.root.position()) ? null : this.preparedRoot.position(),
                Mth.packDegrees(previousRelativeYaw) == Mth.packDegrees(relativeYaw) ? null : relativeYaw,
                positionRotationInterpolationTicks(rotationDeadzone)
        );
    }

    @Override
    public RootTransform frameRoot() {
        return this.preparedRoot;
    }

    @Override
    public float frameOrientationYaw() {
        return this.preparedViewYaw;
    }

    public void applyPlacement() {
        this.root = this.preparedRoot;
        this.viewYaw = this.preparedViewYaw;
        for (AttachmentInstance attachment : this.displayAttachments) {
            Display display = attachment.entity();
            if (this.preparedPlacement.position() != null) {
                display.setPos(this.preparedPlacement.position());
            }
            ((DisplayAccessor) display).emote$setPosRotInterpolationDuration(this.preparedPlacement.interpolationTicks());
            if (this.preparedPlacement.yaw() != null) {
                display.setYRot(this.preparedPlacement.yaw());
            }
        }
    }

    @Override
    public float orientationYaw() {
        return Mth.wrapDegrees(this.root.yaw() + this.root.relativeYaw(this.viewYaw));
    }

    @Override
    public Matrix4fc rootMatrix() {
        return this.root.rotationMatrix();
    }

    @Override
    public void setVisible(String nodeId, boolean visible) {
        NodeInstance node = requiredNode(nodeId);
        node.visible = visible;
        node.attachments().values().forEach(attachment -> setVisible(node, attachment, node.visible && attachment.visible, false));
    }

    @Override
    public void setVisible(String nodeId, String attachmentId, boolean visible) {
        NodeInstance node = requiredNode(nodeId);
        AttachmentInstance attachment = node.attachments().get(attachmentId);
        attachment.visible = visible;
        setVisible(node, attachment, node.visible && attachment.visible, false);
    }

    @Override
    public void resetAll() {
        this.nodes.forEach((nodeId, node) -> {
            node.attachments().values().forEach(attachment -> resetNbt(node, attachment));
            Transformation transformation = new Transformation(this.root.displayMatrix(this.emote.defaultMatrix(nodeId)));
            applyTransform(nodeId, transformation, 0);
            node.attachments().forEach((id, attachment) -> setVisible(nodeId, id, attachment.initiallyVisible));
            setVisible(nodeId, node.initiallyVisible);
        });
    }

    private NodeInstance requiredNode(String nodeId) {
        NodeInstance node = this.nodes.get(nodeId);
        if (node == null) {
            throw new IllegalStateException("Missing playback node: " + nodeId);
        }
        return node;
    }

    public void setSkins(Map<String, Map<PlayerSkinRegion, String>> skins) {
        this.skins = Map.copyOf(skins);
        applyAnimationSkin(this.skinAnimationId);
    }

    public void applyAnimationSkin(@Nullable String animationId) {
        this.skinAnimationId = animationId;
        if (animationId == null) {
            return;
        }
        Map<PlayerSkinRegion, String> skin = this.skins.get(animationId);
        if (skin == null || skin.equals(this.appliedSkin)) {
            return;
        }
        for (SkinBinding binding : this.emote.skinBindings()) {
            NodeInstance node = this.nodes.get(binding.nodeId());
            if (node == null) {
                continue;
            }
            AttachmentInstance attachment = node.attachments().get(binding.attachmentId());
            if (attachment == null) {
                continue;
            }
            String textureUrl = skin.get(binding.region());
            if (textureUrl == null
                    || !(attachment.entity() instanceof Display.ItemDisplay itemDisplay)
                    || !(attachment.displayContent() instanceof DisplayData.Item(ItemStack itemStack, var displayContext))
                    || !itemStack.is(Items.PLAYER_HEAD)) {
                continue;
            }
            ItemStack skinnedStack = itemStack.copy();
            skinnedStack.set(DataComponents.PROFILE, createSkinProfile(textureUrl));
            attachment.setDisplayContent(new DisplayData.Item(skinnedStack, displayContext));
            TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, itemDisplay.registryAccess());
            ItemStack initialItem = TagValueInput.create(ProblemReporter.DISCARDING, itemDisplay.registryAccess(), attachment.initialEntityData())
                    .read("item", ItemStack.CODEC)
                    .orElse(ItemStack.EMPTY);
            if (initialItem.is(Items.PLAYER_HEAD)) {
                initialItem.set(DataComponents.PROFILE, createSkinProfile(textureUrl));
                output.store("item", ItemStack.CODEC, initialItem);
                attachment.setInitialItem(output.buildResult().get("item"));
            }
            SlotAccess itemSlot = itemDisplay.getSlot(0);
            if (!itemSlot.get().isEmpty()) {
                itemSlot.set(skinnedStack);
            }
        }
        this.appliedSkin = skin;
    }

    private static ResolvableProfile createSkinProfile(String textureUrl) {
        UUID profileId = UUID.nameUUIDFromBytes(textureUrl.getBytes(StandardCharsets.UTF_8));
        JsonObject rootObject = new JsonObject();
        rootObject.addProperty("timestamp", System.currentTimeMillis());
        rootObject.addProperty("profileId", profileId.toString().replace("-", ""));
        rootObject.addProperty("profileName", SKIN_PROFILE_NAME);

        JsonObject texturesObject = new JsonObject();
        JsonObject skinObject = new JsonObject();
        skinObject.addProperty("url", textureUrl);
        texturesObject.add("SKIN", skinObject);
        rootObject.add("textures", texturesObject);
        String textureValue = Base64.getEncoder().encodeToString(rootObject.toString().getBytes(StandardCharsets.UTF_8));
        PropertyMap properties = new PropertyMap(ImmutableMultimap.of("textures", new Property("textures", textureValue)));
        return ResolvableProfile.createResolved(new GameProfile(profileId, SKIN_PROFILE_NAME, properties));
    }

    public static PlaybackScene create(ServerLevel level, RootTransform root, PreparedEmote emote, VirtualDisplayTracker displays) {
        LinkedHashMap<String, NodeInstance> instances = new LinkedHashMap<>();
        for (String nodeId : emote.nodeOrder()) {
            EmoteAnimation.Node node = emote.nodes().get(nodeId);
            Map<String, DisplayData> preparedData = emote.displayContents().getOrDefault(nodeId, Map.of());
            LinkedHashMap<String, AttachmentInstance> attachments = new LinkedHashMap<>();
            node.attachments().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> attachments.put(entry.getKey(), createAttachment(
                            level,
                            root,
                            nodeId,
                            entry.getKey(),
                            entry.getValue(),
                            preparedData.get(entry.getKey()),
                            emote.rotationDeadzone()
                    )));
            instances.put(nodeId, new NodeInstance(node.visible(), attachments));
        }
        return new PlaybackScene(level, root, emote, displays, instances);
    }

    public void add() {
        this.displays.add(this);
    }

    public void close() {
        this.displays.remove(this);
        var scoreboard = this.level.getScoreboard();
        for (AttachmentInstance attachment : this.displayAttachments) {
            Display display = attachment.entity();
            if (!display.isRemoved()) {
                display.discard();
            }
            scoreboard.entityRemoved(display);
        }
    }

    private AttachmentInstance requireDisplay(String nodeId, String attachmentId, Class<? extends Display> type) {
        NodeInstance node = this.nodes.get(nodeId);
        AttachmentInstance attachment = node == null ? null : node.attachments().get(attachmentId);
        if (attachment == null || !type.isInstance(attachment.entity())) {
            throw new IllegalArgumentException("Expected " + type.getSimpleName() + " at " + nodeId + "/" + attachmentId);
        }
        return attachment;
    }

    void setDisplay(String nodeId, String attachmentId, BlockState state) {
        AttachmentInstance attachment = requireDisplay(nodeId, attachmentId, Display.BlockDisplay.class);
        attachment.setDisplayContent(new DisplayData.Block(state));
        if (attachment.displayed) {
            applyDisplayContent(attachment, true);
        }
    }

    void setDisplay(String nodeId, String attachmentId, ItemStack item) {
        AttachmentInstance attachment = requireDisplay(nodeId, attachmentId, Display.ItemDisplay.class);
        var context = ((DisplayData.Item) attachment.displayContent()).displayContext();
        attachment.setDisplayContent(new DisplayData.Item(item, context));
        if (attachment.displayed) {
            applyDisplayContent(attachment, true);
        }
    }

    void setDisplay(String nodeId, String attachmentId, Component text) {
        AttachmentInstance attachment = requireDisplay(nodeId, attachmentId, Display.TextDisplay.class);
        Component resolved = resolveText((Display.TextDisplay) attachment.entity(), text);
        attachment.setDisplayContent(new DisplayData.Text(resolved));
        if (attachment.displayed) {
            applyDisplayContent(attachment, true);
        }
    }

    private void setVisible(NodeInstance node, AttachmentInstance attachment, boolean visible, boolean loadedNbt) {
        if (attachment.isAnchor() || attachment.displayed == visible && !loadedNbt) {
            return;
        }
        if (visible && node.latestTransformation != null) {
            applyTransformation(
                    attachment,
                    node.latestTransformation,
                    attachment.displayed ? attachment.appliedInterpolationDuration : 0,
                    true
            );
        }
        applyDisplayContent(attachment, visible);
    }

    private static void applyDisplayContent(AttachmentInstance attachment, boolean visible) {
        // Hide the content while retaining the display entity and its stored content.
        switch (attachment.displayContent()) {
            case DisplayData.Item(ItemStack itemStack, var _) ->
                    ((ItemDisplayAccessor) attachment.entity()).emote$setItemStack(visible ? itemStack : ItemStack.EMPTY);
            case DisplayData.Block(var blockState) -> ((BlockDisplayAccessor) attachment.entity()).emote$setBlockState(
                    visible ? blockState : Blocks.AIR.defaultBlockState()
            );
            case DisplayData.Text(Component text) ->
                    ((TextDisplayAccessor) attachment.entity()).emote$setText(visible ? text : Component.empty());
            case null -> {
            }
        }
        attachment.displayed = visible;
    }

    @Override
    public void applyNbt(String nodeId, String attachmentId, CompoundTag nbt, Set<String> remove) {
        NodeInstance node = requiredNode(nodeId);
        AttachmentInstance attachment = node.attachments().get(attachmentId);
        if (attachment.isAnchor()) {
            return;
        }
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, attachment.entity().registryAccess());
        attachment.entity().saveWithoutId(output);
        CompoundTag current = output.buildResult();
        Set<String> changed = attachment.replaceNbtState(current, nbt, remove);
        loadNbt(node, attachment, current, changed);
    }

    private void resetNbt(NodeInstance node, AttachmentInstance attachment) {
        if (attachment.isAnchor() || !attachment.hasModifiedNbt()) {
            return;
        }
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, attachment.entity().registryAccess());
        attachment.entity().saveWithoutId(output);
        CompoundTag current = output.buildResult();
        Set<String> restored = attachment.restoreNbtFields(current);
        loadNbt(node, attachment, current, restored);
    }

    /**
     * Reloads entity NBT and refreshes the stored display content before reapplying visibility.
     * Invalidates the transform cache so the scene's transform can be applied again.
     */
    private void loadNbt(NodeInstance node, AttachmentInstance attachment, CompoundTag current, Set<String> changed) {
        attachment.entity().load(TagValueInput.create(ProblemReporter.DISCARDING, attachment.entity().registryAccess(), current));
        attachment.appliedTransformation = null;
        if (attachment.entity() instanceof Display.ItemDisplay && (changed.contains("item") || changed.contains("item_display"))) {
            ItemDisplayAccessor accessor = (ItemDisplayAccessor) attachment.entity();
            ItemStack item = changed.contains("item")
                    ? accessor.emote$getItemStack()
                    : ((DisplayData.Item) attachment.displayContent()).itemStack();
            attachment.setDisplayContent(new DisplayData.Item(item, accessor.emote$getItemTransform()));
        } else if (attachment.entity() instanceof Display.BlockDisplay && changed.contains("block_state")) {
            attachment.setDisplayContent(new DisplayData.Block(((BlockDisplayAccessor) attachment.entity()).emote$getBlockState()));
        } else if (attachment.entity() instanceof Display.TextDisplay && changed.contains("text")) {
            TextDisplayAccessor accessor = (TextDisplayAccessor) attachment.entity();
            Component text = resolveText((Display.TextDisplay) attachment.entity(), accessor.emote$getText());
            accessor.emote$setText(text);
            attachment.setDisplayContent(new DisplayData.Text(text));
        }
        setVisible(node, attachment, node.visible && attachment.visible, true);
    }

    @Override
    public void applyTransform(String nodeId, Transformation transformation, int interpolationDurationTicks) {
        NodeInstance node = requiredNode(nodeId);
        node.latestTransformation = transformation;
        for (AttachmentInstance attachment : node.attachments().values()) {
            if (attachment.entity() != null && attachment.displayed && node.visible && attachment.visible) {
                applyTransformation(attachment, transformation, interpolationDurationTicks, false);
            }
        }
    }

    private static AttachmentInstance createAttachment(
            ServerLevel level,
            RootTransform root,
            String nodeId,
            String attachmentId,
            EmoteAnimation.Attachment attachment,
            DisplayData preparedData,
            float rotationDeadzone
    ) {
        if (attachment instanceof EmoteAnimation.ExternalAttachment) {
            return new AttachmentInstance(attachment.visible(), null, null);
        }

        Display entity = createDisplay(level, attachment);
        TypedEntityData.of(entity.getType(), attachment.entityNbt()).loadInto(entity);
        ((DisplayAccessor) entity).emote$setPosRotInterpolationDuration(positionRotationInterpolationTicks(rotationDeadzone));
        entity.setPos(root.position());
        entity.setDeltaMovement(0.0D, 0.0D, 0.0D);
        entity.setYRot(0.0F);
        entity.setXRot(0.0F);

        if (preparedData == null) {
            throw new IllegalStateException("Display node was not prepared during reload: " + nodeId + "/" + attachmentId);
        }
        DisplayData content = applyRuntimeData(entity, preparedData);
        AttachmentInstance instance = new AttachmentInstance(attachment.visible(), entity, content);
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(output);
        instance.setInitialEntityData(output.buildResult());
        return instance;
    }

    private static Display createDisplay(ServerLevel level, EmoteAnimation.Attachment attachment) {
        Display display = switch (attachment) {
            case EmoteAnimation.ItemAttachment _, EmoteAnimation.SkinAttachment _ ->
                    EntityTypes.ITEM_DISPLAY.create(level, EntitySpawnReason.COMMAND);
            case EmoteAnimation.BlockAttachment ignored -> EntityTypes.BLOCK_DISPLAY.create(level, EntitySpawnReason.COMMAND);
            case EmoteAnimation.TextAttachment ignored -> EntityTypes.TEXT_DISPLAY.create(level, EntitySpawnReason.COMMAND);
            default -> throw new IllegalArgumentException("Attachment does not provide a display entity");
        };
        if (display == null) {
            throw new IllegalStateException("Failed to create display entity");
        }
        ((VirtualDisplayEntity) display).emote$markVirtualDisplay();
        return display;
    }

    static int positionRotationInterpolationTicks(float rotationDeadzone) {
        return rotationDeadzone == 0.0F ? RESPONSIVE_INTERPOLATION_TICKS : VIEW_ROTATION_INTERPOLATION_TICKS;
    }

    private static DisplayData applyRuntimeData(Display entity, DisplayData preparedData) {
        return switch (preparedData) {
            case DisplayData.Item(ItemStack itemStack, var displayContext) -> {
                ItemDisplayAccessor accessor = (ItemDisplayAccessor) entity;
                ItemStack instanceStack = itemStack.copy();
                accessor.emote$setItemStack(instanceStack);
                accessor.emote$setItemTransform(displayContext);
                yield new DisplayData.Item(instanceStack, displayContext);
            }
            case DisplayData.Block(var blockState) -> {
                ((BlockDisplayAccessor) entity).emote$setBlockState(blockState);
                yield preparedData;
            }
            case DisplayData.Text(Component unresolvedText) -> {
                Component text = resolveText((Display.TextDisplay) entity, unresolvedText);
                ((TextDisplayAccessor) entity).emote$setText(text);
                yield new DisplayData.Text(text);
            }
        };
    }

    private void applyTransformation(
            AttachmentInstance attachment,
            Transformation transformation,
            int interpolationDurationTicks,
            boolean force
    ) {
        if (!force && attachment.appliedTransformation != null
                && transformation.getMatrix().equals(attachment.appliedTransformation.getMatrix(), TRANSFORM_UPDATE_EPSILON)
                && interpolationDurationTicks == attachment.appliedInterpolationDuration) {
            return;
        }
        DisplayAccessor accessor = (DisplayAccessor) attachment.entity();
        accessor.emote$setTransformation(transformation);
        accessor.emote$setTransformationInterpolationDuration(interpolationDurationTicks);
        accessor.emote$setTransformationInterpolationDelay(0);
        attachment.appliedTransformation = transformation;
        attachment.appliedInterpolationDuration = interpolationDurationTicks;
    }

    private static Component resolveText(Display.TextDisplay entity, Component text) {
        try {
            var source = entity.createCommandSourceStackForNameResolution((ServerLevel) entity.level())
                    .withPermission(LevelBasedPermissionSet.GAMEMASTER);
            return ComponentUtils.resolve(ResolutionContext.create(source), text);
        } catch (CommandSyntaxException exception) {
            throw new IllegalStateException("Failed to resolve display entity text", exception);
        }
    }

    public static final class NodeInstance {
        private final boolean initiallyVisible;
        private final Map<String, AttachmentInstance> attachments;
        private boolean visible;
        private Transformation latestTransformation;

        private NodeInstance(boolean initiallyVisible, Map<String, AttachmentInstance> attachments) {
            this.initiallyVisible = initiallyVisible;
            this.attachments = Map.copyOf(attachments);
            this.visible = initiallyVisible;
        }

        public Map<String, AttachmentInstance> attachments() {
            return this.attachments;
        }
    }

    private record Placement(@Nullable Vec3 position, @Nullable Float yaw, int interpolationTicks) {}

    public static final class AttachmentInstance {
        private final boolean initiallyVisible;
        private final Display entity;
        private boolean visible;
        private boolean displayed = true;
        private Transformation appliedTransformation;
        private int appliedInterpolationDuration;
        private DisplayData displayContent;
        private CompoundTag initialEntityData = new CompoundTag();
        private final Set<String> modifiedNbtFields = new HashSet<>();
        UUID packetUuid;
        Set<ServerGamePacketListenerImpl> viewers = Set.of();
        VirtualDisplayTracker.@Nullable Position lastPosition;

        private AttachmentInstance(boolean initiallyVisible, Display entity, DisplayData displayContent) {
            this.initiallyVisible = initiallyVisible;
            this.entity = entity;
            this.displayContent = displayContent;
            this.visible = initiallyVisible;
        }

        public Display entity() {
            return this.entity;
        }

        public DisplayData displayContent() {
            return this.displayContent;
        }

        void setDisplayContent(DisplayData displayContent) {
            this.displayContent = Objects.requireNonNull(displayContent, "displayContent");
        }

        void setInitialEntityData(CompoundTag data) {
            this.initialEntityData = data.copy();
        }

        CompoundTag initialEntityData() {
            return this.initialEntityData.copy();
        }

        void setInitialItem(Tag item) {
            this.initialEntityData.put("item", item.copy());
        }

        /**
         * Restores fields changed by the previous patch before applying the new one.
         * Fields outside these patches retain their current entity values.
         */
        Set<String> replaceNbtState(CompoundTag current, CompoundTag merge, Set<String> remove) {
            Set<String> changed = new HashSet<>(restoreNbtFields(current));
            changed.addAll(merge.keySet());
            changed.addAll(remove);
            remove.forEach(current::remove);
            current.merge(merge);
            this.modifiedNbtFields.addAll(merge.keySet());
            this.modifiedNbtFields.addAll(remove);
            return changed;
        }

        Set<String> restoreNbtFields(CompoundTag current) {
            Set<String> restored = Set.copyOf(this.modifiedNbtFields);
            for (String field : restored) {
                Tag initial = this.initialEntityData.get(field);
                if (initial == null) {
                    current.remove(field);
                } else {
                    current.put(field, initial.copy());
                }
            }
            this.modifiedNbtFields.clear();
            return restored;
        }

        boolean hasModifiedNbt() {
            return !this.modifiedNbtFields.isEmpty();
        }

        public boolean isAnchor() {
            return this.entity == null;
        }
    }
}
