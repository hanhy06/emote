package io.github.hanhy06.emote.command;

import com.google.gson.JsonElement;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import io.github.hanhy06.emote.api.EmoteMetadata;
import io.github.hanhy06.emote.config.ConfigManager;
import io.github.hanhy06.emote.content.EmoteCatalog;
import io.github.hanhy06.emote.content.PreparedEmote;
import io.github.hanhy06.emote.permission.PermissionService;
import io.github.hanhy06.emote.playback.PlaybackEngine;
import io.github.hanhy06.emote.playback.PlayerPlaybackManager;
import io.github.hanhy06.emote.server.ReloadResult;
import io.github.hanhy06.emote.server.ReloadService;
import io.github.hanhy06.emote.skin.PlayerSkinManager;
import io.github.hanhy06.emote.skin.SkinProcessingStats;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;

import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class AdminCommand {
    private final EmoteCatalog emoteCatalog;
    private final PlayerPlaybackManager playerPlaybackManager;
    private final PlaybackEngine playbackEngine;
    private final ReloadService reloadService;
    private final ConfigManager configManager;
    private final PlayerSkinManager playerSkinManager;
    private final StressTestCommand stressTestCommand;

    public AdminCommand(
        EmoteCatalog emoteCatalog,
        PlayerPlaybackManager playerPlaybackManager,
        PlaybackEngine playbackEngine,
        ReloadService reloadService,
        ConfigManager configManager,
        PlayerSkinManager playerSkinManager
    ) {
        this.emoteCatalog = emoteCatalog;
        this.playerPlaybackManager = playerPlaybackManager;
        this.playbackEngine = playbackEngine;
        this.reloadService = reloadService;
        this.configManager = configManager;
        this.playerSkinManager = playerSkinManager;
        this.stressTestCommand = new StressTestCommand(emoteCatalog, playbackEngine, playerSkinManager);
    }

    public void attachTo(LiteralArgumentBuilder<CommandSourceStack> root) {
        root.then(createInfoCommand())
            .then(createListCommand())
            .then(createReloadCommand())
            .then(createMannequinCommand())
            .then(createStopPlayerCommand())
            .then(this.stressTestCommand.createCommand())
            .then(createEnableCommand())
            .then(createDisableCommand());
    }

    LiteralArgumentBuilder<CommandSourceStack> createInfoCommand() {
        return Commands.literal("info")
            .requires(PermissionService.CAN_MANAGE)
            .executes(context -> info(context.getSource()));
    }

    private int info(CommandSourceStack source) {
        SkinProcessingStats skin = this.playerSkinManager.processingStats();
        int activeSessions = this.playbackEngine.activeSessionCount();
        int activePlayers = this.playerPlaybackManager.activePlayerCount();
        int activeDisplays = this.playbackEngine.countedDisplayEntityCount();
        int displayLimit = this.configManager.getConfig().maxActiveDisplayEntities();
        int loadedEmotes = this.emoteCatalog.size();
        int disableRules = this.configManager.getAccessConfig().disabled().size();
        source.sendSuccess(() -> {
            String displayUsage = displayLimit == 0
                ? activeDisplays + " / unlimited"
                : String.format(
                    Locale.ROOT,
                    "%d / %d (%.1f%%)",
                    activeDisplays,
                    displayLimit,
                    activeDisplays * 100.0D / displayLimit
                );
            ChatFormatting displayColor = displayUsageColor(activeDisplays, displayLimit);

            return Component.literal("\n\n\n\n\nEmote server info").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("\n\nPlayback").withStyle(ChatFormatting.GRAY))
                .append(Component.literal("\n• Sessions: ").withStyle(ChatFormatting.YELLOW))
                .append(Component.literal(Integer.toString(activeSessions)).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("\n• Players: ").withStyle(ChatFormatting.GREEN))
                .append(Component.literal(Integer.toString(activePlayers)).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("\n• Displays: ").withStyle(displayColor))
                .append(Component.literal(displayUsage).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("\n\nSkin processing").withStyle(ChatFormatting.GRAY))
                .append(Component.literal("\n• Provider: ").withStyle(ChatFormatting.AQUA))
                .append(Component.literal(skin.provider()).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("\n• Jobs: ").withStyle(ChatFormatting.YELLOW))
                .append(Component.literal(skin.activeJobs() + " active · " + skin.queuedJobs() + " queued").withStyle(ChatFormatting.WHITE))
                .append(Component.literal("\n• Retries: ").withStyle(ChatFormatting.GOLD))
                .append(Component.literal(Integer.toString(skin.retryingJobs())).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("\n\nContent").withStyle(ChatFormatting.GRAY))
                .append(Component.literal("\n• Emotes: ").withStyle(ChatFormatting.LIGHT_PURPLE))
                .append(Component.literal(loadedEmotes + " loaded · " + disableRules + " disable rules").withStyle(ChatFormatting.WHITE));
        }, false);
        return activeSessions;
    }

    static ChatFormatting displayUsageColor(int activeDisplays, int displayLimit) {
        if (displayLimit == 0 || activeDisplays * 10L < displayLimit * 7L) return ChatFormatting.GREEN;
        if (activeDisplays * 10L < displayLimit * 9L) return ChatFormatting.YELLOW;
        return ChatFormatting.RED;
    }

    LiteralArgumentBuilder<CommandSourceStack> createReloadCommand() {
        return Commands.literal("reload")
            .requires(PermissionService.CAN_MANAGE)
            .executes(context -> reload(context.getSource()));
    }

    LiteralArgumentBuilder<CommandSourceStack> createListCommand() {
        return Commands.literal("list")
            .requires(PermissionService.CAN_MANAGE)
            .executes(context -> list(context.getSource()));
    }

    LiteralArgumentBuilder<CommandSourceStack> createStopPlayerCommand() {
        return Commands.literal("stop")
            .then(Commands.argument("player", EntityArgument.players())
                .requires(PermissionService.CAN_MANAGE)
                .executes(this::stopPlayer));
    }

    LiteralArgumentBuilder<CommandSourceStack> createEnableCommand() {
        return Commands.literal("enable")
            .requires(PermissionService.CAN_MANAGE)
            .then(Commands.argument("id", IdentifierArgument.id())
                .suggests(SuggestionProviders.serverOnly((_, _, builder) -> SuggestionContext.suggest(
                    this.configManager.getAccessConfig().disabled(),
                    builder
                )))
                .executes(context -> setEnabled(
                    context.getSource(),
                    IdentifierArgument.getId(context, "id").toString(),
                    true
                )));
    }

    LiteralArgumentBuilder<CommandSourceStack> createDisableCommand() {
        return Commands.literal("disable")
            .requires(PermissionService.CAN_MANAGE)
            .then(Commands.argument("id", IdentifierArgument.id())
                .suggests(SuggestionProviders.serverOnly((_, _, builder) -> SuggestionContext.suggest(
                    this.emoteCatalog.fileEmotes().stream().map(PreparedEmote::id),
                    builder
                )))
                .executes(context -> setEnabled(
                    context.getSource(),
                    IdentifierArgument.getId(context, "id").toString(),
                    false
                )));
    }

    private LiteralArgumentBuilder<CommandSourceStack> createMannequinCommand() {
        return Commands.literal("mannequin")
            .requires(PermissionService.CAN_MANAGE)
            .then(Commands.argument("id", IdentifierArgument.id())
                .suggests(SuggestionProviders.serverOnly((_, _, builder) -> SuggestionContext.suggestResource(
                    this.emoteCatalog.emotes().stream().filter(PreparedEmote::standalone)
                        .map(emote -> Identifier.parse(emote.id())), builder
                )))
                .executes(this::summonMannequin));
    }

    private int summonMannequin(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        String id = IdentifierArgument.getId(context, "id").toString();
        PreparedEmote emote = this.emoteCatalog.find(id);
        if (emote == null || !emote.standalone()) {
            source.sendFailure(Component.literal("Unknown or non-standalone emote: " + id));
            return 0;
        }
        var position = source.getPosition();
        if (!Level.isInSpawnableBounds(BlockPos.containing(position))) {
            source.sendFailure(Component.literal("Invalid mannequin position."));
            return 0;
        }
        Marker marker = new Marker(EntityTypes.MARKER, source.getLevel());
        marker.snapTo(position, source.getRotation().y, 0);
        CompoundTag data = new CompoundTag();
        data.putString("emote", id);
        marker.setComponent(DataComponents.CUSTOM_DATA, CustomData.of(data));
        if (!source.getLevel().addFreshEntity(marker)) {
            source.sendFailure(Component.literal("Failed to summon mannequin."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("Summoned mannequin for " + id + "."), true);
        return 1;
    }

    private int reload(CommandSourceStack source) {
        ReloadResult result = this.reloadService.reload();
        if (!result.successful()) {
            String message = switch (result.failure()) {
                case CONFIG_LOAD -> "Emote configuration is invalid. The previous state was kept. Check the server log.";
                case RESOURCE_PACK_BUILD -> "Resource pack build failed. Previous emotes were kept. Check the server log.";
                default -> "Emote reload failed. The previous state was kept.";
            };
            source.sendFailure(Component.literal(message));
            return 0;
        }
        source.sendSuccess(() -> createReloadSummary(result), true);
        return result.loadedEmoteCount();
    }

    static Component createReloadSummary(ReloadResult result) {
        ChatFormatting loadedCountColor = result.detectedFileCount() == result.loadedEmoteCount()
            ? ChatFormatting.GREEN
            : ChatFormatting.RED;
        return Component.empty()
            .append(Component.literal("Emotes reloaded").withStyle(ChatFormatting.AQUA))
            .append(Component.literal("\n ").withStyle(ChatFormatting.WHITE))
            .append(Component.literal(Integer.toString(result.loadedEmoteCount())).withStyle(loadedCountColor))
            .append(Component.literal(" of ").withStyle(ChatFormatting.WHITE))
            .append(Component.literal(Integer.toString(result.detectedFileCount())))
            .append(Component.literal(" files loaded · ").withStyle(ChatFormatting.WHITE))
            .append(Component.literal(Integer.toString(result.disabledEmoteCount())).withStyle(ChatFormatting.RED))
            .append(Component.literal(" disabled · ").withStyle(ChatFormatting.WHITE))
            .append(Component.literal(Integer.toString(result.permissionRuleCount())).withStyle(ChatFormatting.BLUE))
            .append(Component.literal(" permission rules").withStyle(ChatFormatting.WHITE));
    }

    private int list(CommandSourceStack source) {
        List<PreparedEmote> emotes = this.emoteCatalog.emotes();
        if (emotes.isEmpty()) {
            source.sendSuccess(() -> Component.literal("No emotes are loaded."), false);
            return 0;
        }

        source.sendSuccess(
            () -> Component.literal("Emotes").withStyle(ChatFormatting.GOLD)
                .append(Component.literal(" (" + emotes.size() + ")").withStyle(ChatFormatting.YELLOW)),
            false
        );

        for (PreparedEmote emote : emotes) {
            source.sendSystemMessage(createListEntry(
                emote.id(),
                emote.metadata(),
                emote.durationTicks(),
                emote.standalone()
            ));
        }

        return emotes.size();
    }

    static Component createListEntry(
        String id,
        EmoteMetadata metadata,
        @org.jspecify.annotations.Nullable Integer durationTicks,
        boolean standalone
    ) {
        var listEntry = Component.literal("\n• " + metadata.name()).withStyle(ChatFormatting.WHITE)
            .append(Component.literal("  " + metadata.description()).withStyle(ChatFormatting.GRAY))
            .append(Component.literal("\n  " + id).withStyle(ChatFormatting.AQUA))
            .append(Component.literal(durationTicks == null ? " · duration unknown" : String.format(Locale.ROOT, " · %.1f seconds", durationTicks / 20.0))
                .withStyle(ChatFormatting.GRAY));
        if (!standalone) {
            listEntry.append(Component.literal(" · Sequence only").withStyle(ChatFormatting.GRAY));
        }
        for (Map.Entry<String, JsonElement> metadataEntry : metadata.additional().entrySet()) {
            appendMetadata(listEntry, metadataEntry.getKey(), metadataEntry.getValue(), 0);
        }
        return listEntry;
    }

    private static void appendMetadata(MutableComponent entry, String key, JsonElement value, int depth) {
        String indentation = "  " + "    ".repeat(depth);
        String bullet = depth == 0 ? "• " : "";
        if (value.isJsonObject()) {
            if (!key.isEmpty()) {
                entry.append(Component.literal("\n" + indentation + bullet + key).withStyle(ChatFormatting.DARK_GRAY));
            }
            if (value.getAsJsonObject().isEmpty()) {
                String emptyObject = key.isEmpty() ? "\n" + indentation + bullet + "{}" : " {}";
                entry.append(Component.literal(emptyObject).withStyle(ChatFormatting.GRAY));
                return;
            }
            int childDepth = key.isEmpty() ? depth : depth + 1;
            value.getAsJsonObject().entrySet().forEach(child -> appendMetadata(entry, child.getKey(), child.getValue(), childDepth));
            return;
        }
        if (value.isJsonArray()) {
            if (!key.isEmpty()) {
                entry.append(Component.literal("\n" + indentation + bullet + key).withStyle(ChatFormatting.DARK_GRAY));
            }
            if (value.getAsJsonArray().isEmpty()) {
                String emptyArray = key.isEmpty() ? "\n" + indentation + bullet + "[]" : " []";
                entry.append(Component.literal(emptyArray).withStyle(ChatFormatting.GRAY));
                return;
            }
            int childDepth = key.isEmpty() ? depth : depth + 1;
            value.getAsJsonArray().forEach(child -> appendMetadata(entry, "", child, childDepth));
            return;
        }

        String formattedValue = value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : value.toString();
        String label = key.isEmpty() ? "" : key + " ";
        entry.append(Component.literal("\n" + indentation + bullet + label).withStyle(ChatFormatting.DARK_GRAY))
            .append(Component.literal(formattedValue).withStyle(ChatFormatting.GRAY));
    }

    private int stopPlayer(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        CommandSourceStack source = context.getSource();
        var players = EntityArgument.getPlayers(context, "player");
        int stoppedCount = 0;

        for (ServerPlayer player : players) {
            var session = this.playerPlaybackManager.stop(player);
            if (session == null) {
                if (players.size() == 1) {
                    source.sendFailure(Component.literal(player.getName().getString() + " is not playing an emote."));
                }
                continue;
            }

            PreparedEmote emote = this.emoteCatalog.find(session.emoteId());
            String name = emote == null ? session.emoteId() : emote.name();
            source.sendSuccess(
                () -> Component.literal("Stopped " + name + " for " + player.getName().getString() + "."),
                true
            );
            stoppedCount++;
        }

        if (stoppedCount == 0 && players.size() > 1) {
            source.sendFailure(Component.literal("No selected players are playing an emote."));
        }
        return stoppedCount;
    }

    private int setEnabled(CommandSourceStack source, String id, boolean enabled) {
        if (enabled && this.configManager.getAccessConfig().isEnabled(id)) {
            source.sendFailure(Component.literal("That emote is already enabled: " + id));
            return 0;
        }
        if (!enabled && (!this.configManager.getAccessConfig().isEnabled(id) || this.emoteCatalog.findFileEmote(id) == null)) {
            source.sendFailure(Component.literal("That emote is not currently enabled: " + id));
            return 0;
        }

        if (!this.configManager.setEmoteEnabled(id, enabled)) {
            source.sendFailure(Component.literal("Could not save the emote settings. Check the server log."));
            return 0;
        }
        if (!enabled) {
            this.playbackEngine.stopById(id);
        }

        this.reloadService.reload();
        String action = enabled ? "Enabled" : "Disabled";
        source.sendSuccess(
            () -> Component.literal(action + " " + id + "."),
            true
        );
        return 1;
    }
}
