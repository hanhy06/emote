# Installation

## File placement

Place the Emote mod file matching the server's Minecraft and Fabric Loader versions in `mods/`.<br>
The first server startup creates this structure:

```text
config/emote/
├── config.json
├── emotes.json
├── geyser.json
├── emote/
└── resource-pack/
```

Place Emote JSON exported by the web converter under `emote/`.

```text
emote/
└── sit/
    ├── sit.idle_butterfly.json
    ├── sit.idle_flower.json
    ├── sit.idle_sky.json
    ├── sit.sit_down.json
    ├── sit.stand_up1.json
    ├── sit.stand_up2.json
    └── sit.sit.json
```

The directory is scanned recursively, so file location within it does not matter.<br>
File names are only for organization. The mod identifies emotes by `id` and rejects duplicate IDs.

---

## Skin baking setup

**Set up a skin baking provider before playing emotes that need new skin textures.** Use [MineSkin](#mineskin) or follow the [Custom Provider guide](custom-provider.md) to register a bake account.

### MineSkin

1. Create an API key on the [MineSkin API Keys page](https://account.mineskin.org/keys).
2. Set `mineskin_api_key` in `config/emote/config.json`.
3. Run `/emote reload` to apply the configuration.

## `config.json`

```json
{
  "schema_version": 1,
  "menu_page_size": 6,
  "mineskin_api_key": "",
  "mineskin_poll_interval_seconds": 3,
  "mineskin_cache_retention_days": 30,
  "mineskin_cache_max_mib": 256,
  "max_active_display_entities": 1024,
  "count_marker_displays": true,
  "default_skin": ""
}
```

| Field                            | Behavior                                                                                                                            |
|----------------------------------|-------------------------------------------------------------------------------------------------------------------------------------|
| `menu_page_size`                 | Number of emotes shown on each `/emote` menu page. Minimum: `1`.                                                                    |
| `mineskin_api_key`               | Required when using [MineSkin](#mineskin) to generate player-skin textures.                                                          |
| `mineskin_poll_interval_seconds` | Interval for checking MineSkin job status. Range: `1`–`60` seconds.                                                                 |
| `mineskin_cache_retention_days`  | Skin-cache retention period. Range: `1`–`3650` days.                                                                                |
| `mineskin_cache_max_mib`         | Maximum skin-cache size in MiB.                                                                                                     |
| `max_active_display_entities`    | A value of 0 allows an unlimited number of active display entities.                                                                 |
| `count_marker_displays`          | Defaults to `true`. Set to `false` to exclude marker mannequin displays from the playback limit and display usage shown by `/emote info`. Run `/emote reload` to apply the change. |
| `default_skin`                   | Minecraft player name used for the fallback skin. Leave empty to keep existing defaults. |
