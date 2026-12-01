package io.github.hanhy06.emote.config;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public final class GeyserConfig {
    private static final Pattern UUID_PATTERN = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    // Bedrock UUIDs: https://github.com/archived-k4ties/be-emote/blob/master/emotes.go
    private static final Map<String, String> DEFAULT_MAPPINGS = Map.of(
        "emote:hello", "4c8ae710-df2e-47cd-814d-cc7bf21a3d67", // Wave
        "emote:clap", "9a469a61-c83b-4ba9-b507-bdbe64430582", // Simple Clap
        "emote:come_here", "17428c4c-3813-4ea1-b3a9-d6a32f83afca", // Follow
        "emote:indicate", "ce5c0300-7f03-455d-aaf1-352e4927b54d", // Over There!
        "emote:boxing", "42fde774-37d4-4422-b374-89ff13a6535a" // Shadow Boxing
    );

    private final boolean enabled;
    private final List<Mapping> mappings;

    private GeyserConfig(boolean enabled, Map<String, String> mappings) {
        this.enabled = enabled;
        this.mappings = mappings.entrySet().stream().map(entry -> new Mapping(
            entry.getKey().equals("*") ? Pattern.compile(".*") : AccessConfig.compileIdPattern(entry.getKey()), entry.getValue()
        )).toList();
    }

    public static GeyserConfig read(JsonObject object) {
        if (object == null) return defaults();
        JsonElement enabledElement = object.get("enabled");
        if (enabledElement != null && !enabledElement.isJsonNull()
            && (!enabledElement.isJsonPrimitive() || !enabledElement.getAsJsonPrimitive().isBoolean())) {
            throw new IllegalArgumentException("enabled must be a boolean");
        }
        boolean enabled = enabledElement == null || enabledElement.isJsonNull() || enabledElement.getAsBoolean();
        JsonElement mappingsElement = object.get("mappings");
        if (mappingsElement == null || mappingsElement.isJsonNull()) return new GeyserConfig(enabled, DEFAULT_MAPPINGS);
        if (!mappingsElement.isJsonObject()) throw new IllegalArgumentException("mappings must be an object");
        Map<String, String> mappings = new LinkedHashMap<>();
        for (var entry : mappingsElement.getAsJsonObject().entrySet()) {
            String emote = entry.getKey().trim();
            if (emote.isEmpty()) throw new IllegalArgumentException("mapping emote id or pattern must not be empty");
            JsonElement value = entry.getValue();
            String bedrock = value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? normalizeUuid(value.getAsString()) : null;
            if (bedrock == null) throw new IllegalArgumentException("invalid Bedrock UUID for mapping: " + emote);
            if (mappings.putIfAbsent(emote, bedrock) != null) throw new IllegalArgumentException("duplicate emote id or pattern in mappings: " + emote);
        }
        return new GeyserConfig(enabled, mappings);
    }

    public static GeyserConfig defaults() { return new GeyserConfig(true, DEFAULT_MAPPINGS); }

    public boolean enabled() { return this.enabled; }

    public String toBedrock(String emoteId) {
        if (emoteId == null) return null;
        String id = emoteId.trim();
        for (Mapping mapping : this.mappings) {
            if (mapping.literal() && mapping.emote().matcher(id).matches()) return mapping.bedrock();
        }
        for (Mapping mapping : this.mappings) {
            if (!mapping.literal() && mapping.emote().matcher(id).matches()) return mapping.bedrock();
        }
        return null;
    }

    public String toEmote(String bedrockUuid, Collection<String> availableIds) {
        String bedrock = normalizeUuid(bedrockUuid);
        if (bedrock == null) return null;
        for (Mapping mapping : this.mappings) {
            if (mapping.literal() && mapping.bedrock().equals(bedrock)) return mapping.emote().pattern();
        }
        return availableIds.stream().filter(id -> bedrock.equals(toBedrock(id))).min(String::compareTo).orElse(null);
    }

    public JsonObject toJson() {
        JsonObject object = new JsonObject();
        object.addProperty("enabled", this.enabled);
        JsonObject mappingsJson = new JsonObject();
        for (Mapping mapping : this.mappings) mappingsJson.addProperty(mapping.emote().pattern(), mapping.bedrock());
        object.add("mappings", mappingsJson);
        return object;
    }

    private static String normalizeUuid(String value) {
        return value != null && UUID_PATTERN.matcher(value).matches() ? value.toLowerCase(Locale.ROOT) : null;
    }

    private record Mapping(Pattern emote, String bedrock) {
        boolean literal() { return (this.emote.flags() & Pattern.LITERAL) != 0; }
    }
}
