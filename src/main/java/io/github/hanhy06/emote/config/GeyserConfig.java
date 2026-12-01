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
        Map<String, String> mappings = new LinkedHashMap<>();
        JsonElement mappingsElement = object.get("mappings");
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
        return new GeyserConfig(true, Map.of(), List.of(), List.of());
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
                mappings.add(new RegexMapping(source, replacement, pattern));
            } catch (PatternSyntaxException exception) {
                throw new IllegalArgumentException("invalid regex in " + key + ": " + source, exception);
            }
        }
        return List.copyOf(mappings);
    }

    private static void validateReplacement(String replacement, int groupCount) {
        for (int index = 0; index < replacement.length(); index++) {
            char character = replacement.charAt(index);
            if (character == '\\') {
                if (++index == replacement.length()) {
                    throw new IllegalArgumentException("replacement ends with an escape character");
                }
            } else if (character == '$') {
                if (++index == replacement.length() || !isAsciiDigit(replacement.charAt(index))) {
                    throw new IllegalArgumentException("replacement '$' must be followed by a group number");
                }
                int group = replacement.charAt(index) - '0';
                if (group > groupCount) {
                    throw new IllegalArgumentException("replacement refers to missing group $" + group);
                }
                while (index + 1 < replacement.length() && isAsciiDigit(replacement.charAt(index + 1))) {
                    int nextGroup = group * 10 + replacement.charAt(index + 1) - '0';
                    if (nextGroup > groupCount) {
                        break;
                    }
                    index++;
                    group = nextGroup;
                }
            }
        }
    }

    private static boolean isAsciiDigit(char character) {
        return character >= '0' && character <= '9';
    }

    private static JsonArray writePatterns(List<RegexMapping> mappings) {
        JsonArray array = new JsonArray();
        for (RegexMapping mapping : mappings) {
            JsonObject object = new JsonObject();
            object.addProperty("pattern", mapping.source());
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

    private record RegexMapping(String source, String replacement, Pattern pattern) {
    }
}
