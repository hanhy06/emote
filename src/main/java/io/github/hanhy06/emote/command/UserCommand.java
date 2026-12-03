package io.github.hanhy06.emote.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import io.github.hanhy06.emote.api.PlayResult;
import io.github.hanhy06.emote.api.PlaySource;
import io.github.hanhy06.emote.application.EmotePlayService;
import io.github.hanhy06.emote.application.EmoteQueryService;
import io.github.hanhy06.emote.playback.PlayerPlaybackManager;
import io.github.hanhy06.emote.skin.PlayerSkinManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;

public final class UserCommand {
    private final PlayerPlaybackManager playerPlaybackManager;
    private final EmoteMenu menu;
    private final EmoteQueryService emoteQueryService;
    private final EmotePlayService playService;
    private final PlayerSkinManager skins;

    public UserCommand(
        PlayerPlaybackManager playerPlaybackManager,
        EmoteMenu menu,
        EmoteQueryService emoteQueryService,
        EmotePlayService playService,
        PlayerSkinManager skins
    ) {
        this.playerPlaybackManager = playerPlaybackManager;
        this.menu = menu;
        this.emoteQueryService = emoteQueryService;
        this.playService = playService;
        this.skins = skins;
    }

    public LiteralArgumentBuilder<CommandSourceStack> createRoot() {
        return Commands.literal("emote")
            .executes(context -> openMenu(context.getSource(), 1, ""))
            .then(Commands.argument("page", IntegerArgumentType.integer(1))
                .executes(context -> openMenu(
                    context.getSource(),
                    IntegerArgumentType.getInteger(context, "page"),
                    ""
                )))
            .then(createSearchCommand())
            .then(createPlayCommand())
            .then(createStopCommand())
            .then(Commands.literal("skin")
                .then(Commands.literal("accept").executes(context -> answerSkinPrompt(context.getSource(), true)))
                .then(Commands.literal("decline").executes(context -> answerSkinPrompt(context.getSource(), false))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> createSearchCommand() {
        return Commands.literal("search")
            .executes(context -> openSearch(context.getSource()))
            .then(Commands.argument("query", StringArgumentType.string())
                .executes(context -> openMenu(
                    context.getSource(),
                    1,
                    StringArgumentType.getString(context, "query")
                ))
                .then(Commands.argument("page", IntegerArgumentType.integer(1))
                    .executes(context -> openMenu(
                        context.getSource(),
                        IntegerArgumentType.getInteger(context, "page"),
                        StringArgumentType.getString(context, "query")
                    ))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> createPlayCommand() {
        return Commands.literal("play")
            .then(Commands.argument("id", IdentifierArgument.id())
                .suggests((context, builder) -> SharedSuggestionProvider.suggestResource(
                    getSuggestedPlayIds(context.getSource()).stream().map(Identifier::parse), builder
                ))
                .executes(this::play));
    }

    private LiteralArgumentBuilder<CommandSourceStack> createStopCommand() {
        return Commands.literal("stop")
            .executes(context -> stop(context.getSource()));
    }

    private List<String> getSuggestedPlayIds(CommandSourceStack source) {
        return source.getEntity() instanceof ServerPlayer player
            ? this.emoteQueryService.getPlayableIds(player)
            : this.emoteQueryService.getAllIds();
    }

    private int openSearch(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        this.menu.openSearch(player);
        return 1;
    }

    private int openMenu(
        CommandSourceStack source,
        int pageNumber,
        String query
    ) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        this.menu.open(player, pageNumber, query);
        return 1;
    }

    private int play(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        CommandSourceStack source = context.getSource();
        ServerPlayer player = source.getPlayerOrException();
        PlayResult result = this.playService.play(player, IdentifierArgument.getId(context, "id").toString(), PlaySource.COMMAND);
        switch (result) {
            case PlayResult.Failure(var errorMessage) -> {
                source.sendFailure(errorMessage);
                return 0;
            }
            case PlayResult.Success(_) -> {}
        }
        return 1;
    }

    private int stop(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        return this.playerPlaybackManager.stop(player) == null ? 0 : 1;
    }

    private int answerSkinPrompt(CommandSourceStack source, boolean accept) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        if (!this.skins.answerOfflineSkinPrompt(player, accept)) {
            source.sendFailure(Component.literal("There is no Mojang skin prompt awaiting your choice."));
            return 0;
        }
        player.sendSystemMessage(Component.literal(accept
            ? "[Emote] The Mojang skin will be used when it is ready."
            : "[Emote] Emotes will use the default skin this session."));
        return 1;
    }

}
