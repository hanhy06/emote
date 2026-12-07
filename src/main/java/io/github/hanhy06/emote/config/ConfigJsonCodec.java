package io.github.hanhy06.emote.config;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.hanhy06.emote.util.MinecraftTime;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class ConfigJsonCodec {
    private ConfigJsonCodec() {
    }

    static JsonObject writeConfig(Config config) {
        JsonObject object = new JsonObject();
        object.addProperty("schema_version", config.schemaVersion());
        object.addProperty("menu_page_size", config.menuPageSize());
        object.addProperty("mineskin_api_key", config.mineSkinApiKey());
        object.addProperty("mineskin_poll_interval_seconds", config.mineSkinPollIntervalSeconds());
        object.addProperty("mineskin_cache_retention_days", config.mineSkinCacheRetentionDays());
        object.addProperty("mineskin_cache_max_mib", config.mineSkinCacheMaxMiB());
        object.addProperty("max_active_display_entities", config.maxActiveDisplayEntities());
        object.addProperty("count_marker_displays", config.countMarkerDisplays());
        object.addProperty("default_skin", config.defaultSkin());
        return object;
    }

    static JsonObject writeAccessConfig(AccessConfig config) {
        JsonObject object = new JsonObject();
        object.addProperty("schema_version", AccessConfig.CURRENT_SCHEMA_VERSION);
        JsonArray disabledJson = new JsonArray();
        config.disabled().forEach(disabledJson::add);
        object.add("disabled", disabledJson);
        JsonArray permissionsJson = new JsonArray();
        for (AccessConfig.PermissionEntry entry : config.permissions()) {
            JsonObject entryJson = new JsonObject();
            Identifier permission = entry.permission();
            entryJson.addProperty("permission", permission.getNamespace() + "." + permission.getPath());
            JsonArray idsJson = new JsonArray();
            entry.emotes().forEach(idsJson::add);
            entryJson.add("emotes", idsJson);
            entry.cooldown().ifPresent(cooldown -> entryJson.addProperty("cooldown", cooldown.configValue()));
            entry.idle().ifPresent(idle -> {
                JsonObject idleJson = new JsonObject();
                idleJson.addProperty("delay", idle.delayTicks() + "t");
                JsonArray idleEmotesJson = new JsonArray();
                for (AccessConfig.IdleSettings.Choice choice : idle.choices()) {
                    idleEmotesJson.add(choice.id());
                    if (choice.chance() > 0) {
                        idleEmotesJson.add(choice.chance());
                    }
                }
                idleJson.add("emote", idleEmotesJson);
                entryJson.add("idle", idleJson);
            });
            permissionsJson.add(entryJson);
        }
        object.add("permissions", permissionsJson);
        return object;
    }

    static Config readConfig(JsonObject object) {
        Config defaultConfig = Config.createDefault();
        JsonElement mineSkinApiKeyElement = object.get("mineskin_api_key");
        String mineSkinApiKey = mineSkinApiKeyElement == null || mineSkinApiKeyElement.isJsonNull()
            ? defaultConfig.mineSkinApiKey()
            : mineSkinApiKeyElement.getAsString();
        JsonElement countMarkerDisplaysElement = object.get("count_marker_displays");
        if (countMarkerDisplaysElement != null && !countMarkerDisplaysElement.isJsonNull()
            && (!countMarkerDisplaysElement.isJsonPrimitive() || !countMarkerDisplaysElement.getAsJsonPrimitive().isBoolean())) {
            throw new IllegalArgumentException("count_marker_displays must be a boolean");
        }
        return new Config(
            readInt(object, "schema_version", Config.CURRENT_SCHEMA_VERSION),
            readInt(object, "menu_page_size", defaultConfig.menuPageSize()),
            mineSkinApiKey,
            readInt(object, "mineskin_poll_interval_seconds", defaultConfig.mineSkinPollIntervalSeconds()),
            readInt(object, "mineskin_cache_retention_days", defaultConfig.mineSkinCacheRetentionDays()),
            readInt(object, "mineskin_cache_max_mib", defaultConfig.mineSkinCacheMaxMiB()),
            readInt(object, "max_active_display_entities", defaultConfig.maxActiveDisplayEntities()),
            countMarkerDisplaysElement == null || countMarkerDisplaysElement.isJsonNull()
                ? defaultConfig.countMarkerDisplays() : countMarkerDisplaysElement.getAsBoolean(),
            object.has("default_skin") && !object.get("default_skin").isJsonNull()
                ? object.get("default_skin").getAsString() : ""
        );
    }

    static AccessConfig readAccessConfig(JsonObject object) {
        JsonElement schemaElement = object.get("schema_version");
        if (schemaElement == null || !schemaElement.isJsonPrimitive()
            || !schemaElement.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("schema_version must be an integer");
        }
        try {
            if (schemaElement.getAsBigDecimal().intValueExact() != AccessConfig.CURRENT_SCHEMA_VERSION) {
                throw new IllegalArgumentException("schema_version must equal " + AccessConfig.CURRENT_SCHEMA_VERSION);
            }
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("schema_version must be an integer", exception);
        }

        JsonElement disabledElement = object.get("disabled");
        List<String> disabled = disabledElement == null || disabledElement.isJsonNull()
            ? List.of()
            : readRequiredStringList(disabledElement, "disabled");

        JsonElement permissionsElement = object.get("permissions");
        if (permissionsElement != null && !permissionsElement.isJsonNull() && !permissionsElement.isJsonArray()) {
            throw new IllegalArgumentException("permissions must be an array");
        }
        List<AccessConfig.PermissionEntry> permissions = new ArrayList<>();
        if (permissionsElement != null && !permissionsElement.isJsonNull()) {
            JsonArray entries = permissionsElement.getAsJsonArray();
            for (int index = 0; index < entries.size(); index++) {
                String path = "permissions[" + index + "]";
                JsonElement entryElement = entries.get(index);
                if (!entryElement.isJsonObject()) {
                    throw new IllegalArgumentException(path + " must be an object");
                }
                JsonObject entryJson = entryElement.getAsJsonObject();
                String permissionName = readRequiredString(entryJson.get("permission"), path + ".permission").trim();
                List<String> ids = readRequiredStringList(entryJson.get("emotes"), path + ".emotes");
                if (permissionName.isBlank()) {
                    throw new IllegalArgumentException(path + ".permission must not be blank");
                }
                int separator = permissionName.indexOf('.');
                Identifier permission = separator > 0 && separator < permissionName.length() - 1
                    ? Identifier.tryBuild(permissionName.substring(0, separator), permissionName.substring(separator + 1))
                    : null;
                if (permission == null) {
                    throw new IllegalArgumentException(path + ".permission must use namespace.node format: " + permissionName);
                }

                Optional<AccessConfig.CooldownModifier> cooldown = Optional.empty();
                JsonElement cooldownElement = entryJson.get("cooldown");
                if (cooldownElement != null && !cooldownElement.isJsonNull()) {
                    cooldown = Optional.of(readCooldownModifier(cooldownElement, path + ".cooldown"));
                }

                Optional<AccessConfig.IdleSettings> idle = Optional.empty();
                JsonElement idleElement = entryJson.get("idle");
                if (idleElement != null && !idleElement.isJsonNull()) {
                    idle = Optional.of(readIdleSettings(idleElement, path + ".idle"));
                }
                permissions.add(new AccessConfig.PermissionEntry(permission, ids, cooldown, idle));
            }
        }
        return new AccessConfig(disabled, permissions);
    }

    private static int readInt(JsonObject object, String key, int defaultValue) {
        JsonElement element = object.get(key);
        return element == null || element.isJsonNull() ? defaultValue : element.getAsInt();
    }

    private static AccessConfig.CooldownModifier readCooldownModifier(JsonElement element, String path) {
        String value = readRequiredString(element, path).trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException(path + " must not be blank");
        }
        if (value.startsWith("x")) {
            return AccessConfig.CooldownModifier.multiply(Double.parseDouble(value.substring(1)));
        }
        return AccessConfig.CooldownModifier.subtract(MinecraftTime.parse(value, 0));
    }

    private static AccessConfig.IdleSettings readIdleSettings(JsonElement element, String path) {
        if (!element.isJsonObject()) {
            throw new IllegalArgumentException(path + " must be an object");
        }

        JsonObject object = element.getAsJsonObject();
        String delay = readRequiredString(object.get("delay"), path + ".delay");
        JsonElement emoteElement = object.get("emote");
        if (emoteElement == null || !emoteElement.isJsonArray()) {
            throw new IllegalArgumentException(path + ".emote must be an array");
        }

        List<AccessConfig.IdleSettings.Choice> choices = readIdleChoices(emoteElement.getAsJsonArray(), path + ".emote");
        return new AccessConfig.IdleSettings(MinecraftTime.parse(delay, 1), choices);
    }

    private static List<AccessConfig.IdleSettings.Choice> readIdleChoices(JsonArray array, String path) {
        if (array.isEmpty()) {
            throw new IllegalArgumentException(path + " must not be empty");
        }
        boolean weighted = array.size() > 1
            && array.get(1).isJsonPrimitive()
            && array.get(1).getAsJsonPrimitive().isNumber();
        int stride = weighted ? 2 : 1;
        if (weighted && array.size() % 2 != 0) {
            throw new IllegalArgumentException(path + " must contain complete id and chance pairs");
        }

        List<AccessConfig.IdleSettings.Choice> choices = new ArrayList<>();
        for (int index = 0; index < array.size(); index += stride) {
            String id = readRequiredString(array.get(index), path + "[" + index + "]");
            int chance = weighted ? readChance(array.get(index + 1), path + "[" + (index + 1) + "]") : 0;
            choices.add(new AccessConfig.IdleSettings.Choice(id, chance));
        }
        return List.copyOf(choices);
    }

    private static int readChance(JsonElement element, String path) {
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(path + " must be a positive integer");
        }
        try {
            int chance = element.getAsBigDecimal().intValueExact();
            if (chance < 1) throw new IllegalArgumentException(path + " must be a positive integer");
            return chance;
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException(path + " must be a positive integer", exception);
        }
    }

    private static List<String> readRequiredStringList(JsonElement element, String path) {
        if (element == null || !element.isJsonArray()) {
            throw new IllegalArgumentException(path + " must be an array");
        }
        JsonArray array = element.getAsJsonArray();
        List<String> values = new ArrayList<>();
        for (int index = 0; index < array.size(); index++) {
            values.add(readRequiredString(array.get(index), path + "[" + index + "]"));
        }
        return List.copyOf(values);
    }

    private static String readRequiredString(JsonElement element, String path) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(path + " must be a string");
        }
        return element.getAsString();
    }

    static String normalizeRequiredValue(String value) {
        if (value == null) {
            return null;
        }
        String normalizedValue = value.trim();
        return normalizedValue.isEmpty() ? null : normalizedValue;
    }
}
