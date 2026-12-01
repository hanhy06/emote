# Geyser Compatibility

Emote supports two-way mapping between emotes used by Bedrock Edition (BE) players connected through Geyser and the server's Emotes.

- Using a BE emote plays the mapped Emote on the server.
- Playing an Emote shows the mapped BE emote to BE players.

Java Edition (JE) players see the existing Emote animation. The animations shown on each edition may look different.

## Supported setup

Install Geyser-Fabric for the server's Minecraft version on the same Fabric server as Emote. Separate Geyser proxies are not supported.

Emotes played on the player are supported. Marker mannequins and playback at an external position are not replaced with BE emotes.

---

## `geyser.json`

Starting the server creates `config/emote/geyser.json`. Run `/emote reload` to apply changes.

```json
{
  "enabled": true,
  "mappings": {
    "emote:hello": "4c8ae710-df2e-47cd-814d-cc7bf21a3d67",
    "emote:clap": "9a469a61-c83b-4ba9-b507-bdbe64430582",
    "emote:come_here": "17428c4c-3813-4ea1-b3a9-d6a32f83afca",
    "emote:indicate": "ce5c0300-7f03-455d-aaf1-352e4927b54d",
    "emote:boxing": "42fde774-37d4-4422-b374-89ff13a6535a"
  }
}
```

| Field | Behavior |
|---|---|
| `enabled` | Enables Geyser compatibility when `true`. Defaults to `true`. |
| `mappings` | Keys are Emote IDs or regular expressions. Values are BE emote UUIDs. |

Omitting `mappings` uses the default mappings. An explicit object replaces the defaults, so keep the existing entries when adding to them. An empty object `{}` disables all mappings.

The mapped Emotes must be installed on the server. See the [BE emote list](https://github.com/archived-k4ties/be-emote/blob/master/emotes.go) for reference UUIDs.

---

## Regular expression mappings

Keys in `mappings` can use Java regular expressions, as in `emotes.json`. Patterns must match the entire ID, and `*` matches every ID.

The following example maps `custom:hello`, `custom:hello_short`, `custom:hello_long`, and similar IDs to Wave.

```json
{
  "enabled": true,
  "mappings": {
    "custom:hello(?:_.*)?": "4c8ae710-df2e-47cd-814d-cc7bf21a3d67"
  }
}
```

Patterns are checked in declaration order. The BE UUID from the first matching entry is used.

When a BE emote has only regular expression mappings, the server plays the first loaded Emote in lexicographic order that maps to that BE UUID.

---

## Behavior and limits

Emotes without a mapping keep their existing behavior.

BE emotes start on the client before server validation. Even if the server rejects a request because of permissions or cooldowns, the player who used the emote may still see it on their own screen.

Animation duration, looping, and stop timing are not synchronized between editions.
