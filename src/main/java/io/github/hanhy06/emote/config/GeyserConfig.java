package io.github.hanhy06.emote.config;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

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
    private final Map<String, String> emoteToBedrock;
    private final Map<String, String> bedrockToEmote;
    private final List<RegexMapping> emoteToBedrockPatterns;
    private final List<RegexMapping> bedrockToEmotePatterns;

    private GeyserConfig(boolean enabled, Map<String, String> emoteToBedrock,
                         List<RegexMapping> emoteToBedrockPatterns, List<RegexMapping> bedrockToEmotePatterns) {
        this.enabled = enabled;
        this.emoteToBedrock = Map.copyOf(emoteToBedrock);
        Map<String, String> reverse = new LinkedHashMap<>();
        emoteToBedrock.forEach((emote, bedrock) -> reverse.put(bedrock, emote));
        this.bedrockToEmote = Map.copyOf(reverse);
        this.emoteToBedrockPatterns = List.copyOf(emoteToBedrockPatterns);
        this.bedrockToEmotePatterns = List.copyOf(bedrockToEmotePatterns);
    }

    public static GeyserConfig read(JsonObject object) {
        if (object == null) {
            return defaults();
        }
        boolean enabled = readBoolean(object, "enabled", true);
        JsonElement mappingsElement = object.get("mappings");
        Map<String, String> mappings = new LinkedHashMap<>(mappingsElement == null || mappingsElement.isJsonNull() ? DEFAULT_MAPPINGS : Map.of());
        if (mappingsElement != null && !mappingsElement.isJsonNull()) {
            if (!mappingsElement.isJsonObject()) {
                throw new IllegalArgumentException("mappings must be an object");
            }
            for (Map.Entry<String, JsonElement> entry : mappingsElement.getAsJsonObject().entrySet()) {
                String emote = entry.getKey().trim();
                if (emote.isEmpty()) {
                    throw new IllegalArgumentException("mapping emote id must not be empty");
                }
                if (mappings.containsKey(emote)) {
                    throw new IllegalArgumentException("duplicate emote id in mappings: " + emote);
                }
                String bedrock = normalizeUuid(readString(entry.getValue(), "mapping UUID"));
                if (mappings.containsValue(bedrock)) {
                    throw new IllegalArgumentException("duplicate Bedrock UUID in mappings: " + bedrock);
                }
                mappings.put(emote, bedrock);
            }
        }
        return new GeyserConfig(enabled, mappings,
            readPatterns(object, "emote_to_bedrock"), readPatterns(object, "bedrock_to_emote"));
    }

    public static GeyserConfig defaults() {
        return new GeyserConfig(true, DEFAULT_MAPPINGS, List.of(), List.of());
    }

    public boolean enabled() {
        return enabled;
    }

    public String toBedrock(String emoteId) {
        if (emoteId == null) {
            return null;
        }
        String direct = emoteToBedrock.get(emoteId.trim());
        if (direct != null) {
            return direct;
        }
        return apply(emoteToBedrockPatterns, emoteId, true);
    }

    public String toEmote(String bedrockUuid) {
        String normalizedUuid = normalizeUuidOrNull(bedrockUuid);
        if (normalizedUuid == null) {
            return null;
        }
        String direct = bedrockToEmote.get(normalizedUuid);
        if (direct != null) {
            return direct;
        }
        return apply(bedrockToEmotePatterns, normalizedUuid, false);
    }

    public JsonObject toJson() {
        JsonObject object = new JsonObject();
        object.addProperty("enabled", enabled);
        JsonObject mappings = new JsonObject();
        emoteToBedrock.forEach(mappings::addProperty);
        object.add("mappings", mappings);
        object.add("emote_to_bedrock", writePatterns(emoteToBedrockPatterns));
        object.add("bedrock_to_emote", writePatterns(bedrockToEmotePatterns));
        return object;
    }

    private static String apply(List<RegexMapping> mappings, String input, boolean outputUuid) {
        for (RegexMapping mapping : mappings) {
            Matcher matcher = mapping.pattern().matcher(input);
            if (!matcher.matches()) {
                continue;
            }
            try {
                String result = matcher.replaceFirst(mapping.replacement());
                return outputUuid ? normalizeUuidOrNull(result) : result.trim().isEmpty() ? null : result.trim();
            } catch (IllegalArgumentException | IndexOutOfBoundsException exception) {
                return null;
            }
        }
        return null;
    }

    private static List<RegexMapping> readPatterns(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return List.of();
        }
        if (!element.isJsonArray()) {
            throw new IllegalArgumentException(key + " must be an array");
        }
        List<RegexMapping> mappings = new ArrayList<>();
        for (JsonElement entry : element.getAsJsonArray()) {
            if (!entry.isJsonObject()) {
                throw new IllegalArgumentException(key + " entries must be objects");
            }
            JsonObject entryObject = entry.getAsJsonObject();
            String source = readString(entryObject.get("pattern"), key + " pattern");
            String replacement = readString(entryObject.get("replacement"), key + " replacement");
            try {
                Pattern pattern = Pattern.compile(source);
                validateReplacement(replacement, pattern.matcher("").groupCount());
                mappings.add(new RegexMapping(pattern, replacement));
            } catch (PatternSyntaxException exception) {
                throw new IllegalArgumentException("invalid regex in " + key + ": " + source, exception);
            }
        }
        return List.copyOf(mappings);
    }

    private static void validateReplacement(String replacement, int groupCount) {
        // Empty groups let Matcher validate replacement syntax without a matching emote ID.
        try {
            Pattern.compile("()".repeat(groupCount)).matcher("").replaceFirst(replacement);
        } catch (IndexOutOfBoundsException exception) {
            throw new IllegalArgumentException("replacement refers to a missing group: " + replacement, exception);
        }
    }

    private static JsonArray writePatterns(List<RegexMapping> mappings) {
        JsonArray array = new JsonArray();
        for (RegexMapping mapping : mappings) {
            JsonObject object = new JsonObject();
            object.addProperty("pattern", mapping.pattern().pattern());
            object.addProperty("replacement", mapping.replacement());
            array.add(object);
        }
        return array;
    }

    private static boolean readBoolean(JsonObject object, String key, boolean defaultValue) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return defaultValue;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(key + " must be a boolean");
        }
        return element.getAsBoolean();
    }

    private static String readString(JsonElement element, String name) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(name + " must be a string");
        }
        return element.getAsString();
    }

    private static String normalizeUuid(String value) {
        String normalized = normalizeUuidOrNull(value);
        if (normalized == null) {
            throw new IllegalArgumentException("invalid Bedrock UUID: " + value);
        }
        return normalized;
    }

    private static String normalizeUuidOrNull(String value) {
        if (value == null || !UUID_PATTERN.matcher(value).matches()) {
            return null;
        }
        return value.toLowerCase(Locale.ROOT);
    }

    private record RegexMapping(Pattern pattern, String replacement) {
    }
}
