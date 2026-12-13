package io.github.hanhy06.emote;

import io.github.hanhy06.emote.api.EmoteApi;
import io.github.hanhy06.emote.api.EmoteCallbacks;
import io.github.hanhy06.emote.api.Registration;
import io.github.hanhy06.emote.content.EmoteCatalog;
import io.github.hanhy06.emote.content.PreparedEmote;
import io.github.hanhy06.emote.examples.ChristmasExample;
import io.github.hanhy06.emote.examples.ChristmasTreeExample;
import io.github.hanhy06.emote.examples.DigInExample;
import io.github.hanhy06.emote.examples.EntityFollowExample;
import io.github.hanhy06.emote.examples.GrandMagicExample;
import io.github.hanhy06.emote.examples.HugExample;
import io.github.hanhy06.emote.examples.TrumpetExample;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.resources.Identifier;

import java.util.*;

/**
 * Registers the API examples used by the bundled sample emotes.
 * Keep this entry point visible so developers can trace registration to each example.
 */
public final class ExampleCallbacks {
    public static final Identifier IDLE_BUTTERFLY_CALLBACK_ID = Identifier.parse("emote:idle_butterfly_callback");
    public static final Identifier BAT_CALLBACK_ID = Identifier.parse("emote:idle_bat_callback");
    public static final Identifier TRUMPET_CAN_CAN_CALLBACK_ID = Identifier.parse("emote:trumpet_can_can_callback");
    public static final Identifier HUG_CALLBACK_ID = Identifier.parse("emote:hug_callback");
    public static final Identifier CHRISTMAS_CALLBACK_ID = Identifier.parse("emote:christmas_callback");
    public static final Identifier CHRISTMAS_TREE_CALLBACK_ID = Identifier.parse("emote:christmas_tree_callback");
    public static final Identifier DIG_IN_CALLBACK_ID = Identifier.parse("emote:dig_in_callback");
    public static final Identifier GRAND_MAGIC_CALLBACK_ID = Identifier.parse("emote:grand_magic_callback");

    private final EmoteApi api;
    private final Map<Identifier, EmoteCallbacks> callbacks;
    private final Map<Identifier, Registration> registrations = new HashMap<>();
    private final HugExample hug;
    private boolean closed;

    private ExampleCallbacks(EmoteApi api) {
        this.api = Objects.requireNonNull(api, "api");
        EntityFollowExample entities = new EntityFollowExample();
        this.hug = new HugExample(api);

        // A callback name matches the "name" field in an emote's callbacks array.
        this.callbacks = Map.of(
            IDLE_BUTTERFLY_CALLBACK_ID, entities.butterflyCallbacks,
            BAT_CALLBACK_ID, entities.batCallbacks,
            TRUMPET_CAN_CAN_CALLBACK_ID, new TrumpetExample(),
            HUG_CALLBACK_ID, this.hug,
            CHRISTMAS_CALLBACK_ID, new ChristmasExample(api),
            CHRISTMAS_TREE_CALLBACK_ID, new ChristmasTreeExample(),
            DIG_IN_CALLBACK_ID, new DigInExample(),
            GRAND_MAGIC_CALLBACK_ID, new GrandMagicExample()
        );

        // Monitor both sessions, including cancellations before their first frame callbacks.
        ServerTickEvents.END_SERVER_TICK.register(_ -> this.hug.tick());
    }

    /** Tracks the catalog and registers only examples referenced by loaded emotes. */
    public static ExampleCallbacks registerAll(EmoteApi api, EmoteCatalog catalog) {
        ExampleCallbacks examples = new ExampleCallbacks(api);
        catalog.addListener(examples::update);
        return examples;
    }

    private void update(List<PreparedEmote> emotes) {
        if (this.closed) return;

        Set<Identifier> required = new HashSet<>();
        for (PreparedEmote emote : emotes) {
            emote.callbacks().forEach(callback -> required.add(callback.name()));
            for (var animation : emote.animations()) {
                animation.callbacks().forEach(callback -> required.add(callback.name()));
            }
        }

        for (var entry : this.callbacks.entrySet()) {
            if (required.contains(entry.getKey())) {
                this.registrations.computeIfAbsent(entry.getKey(), id -> this.api.registerCallbacks(id, entry.getValue()));
            } else {
                Registration registration = this.registrations.remove(entry.getKey());
                if (registration != null) registration.unregister();
            }
        }
    }

    public boolean unregister() {
        this.closed = true;
        boolean removed = false;

        for (Registration registration : this.registrations.values()) {
            removed |= registration.unregister();
        }
        this.registrations.clear();

        // The Fabric tick listener stays registered, but has no active work after close().
        this.hug.close();
        return removed;
    }
}
