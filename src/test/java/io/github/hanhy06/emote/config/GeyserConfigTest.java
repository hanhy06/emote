package io.github.hanhy06.emote.config;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class GeyserConfigTest {
    private static final String UUID_ONE = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private static final String UUID_TWO = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";

    @Test
    void defaultMappingsRoundTripAndReferToBundledEmotesWhileExplicitEmptyDisablesThem() throws Exception {
        var json = GeyserConfig.defaults().toJson();
        GeyserConfig config = GeyserConfig.read(json);
        var mappings = json.getAsJsonObject("mappings");
        assertEquals(5, mappings.size());
        for (var mapping : mappings.entrySet()) {
            String emoteId = mapping.getKey();
            String bedrockId = mapping.getValue().getAsString();
            try (var stream = getClass().getResourceAsStream("/default-emotes/" + emoteId.replace(':', '.') + ".json")) {
                assertNotNull(stream, emoteId);
                var bundled = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
                assertEquals(emoteId, bundled.get("id").getAsString());
            }
            assertEquals(bedrockId, config.toBedrock(emoteId));
            assertEquals(emoteId, config.toEmote(bedrockId));
            assertEquals(bedrockId, read("{}").toBedrock(emoteId));
            assertNull(read("{\"mappings\": {}}").toBedrock(emoteId));
        }
    }

    @Test
    void resolvesDirectMappingsBeforeOrderedFullMatchRulesInBothDirections() {
        GeyserConfig config = read("""
            {
              "mappings": {"pack:direct": "%s"},
              "emote_to_bedrock": [
                {"pattern": "pack:(.*)", "replacement": "%s"},
                {"pattern": "pack:direct", "replacement": "%s"}
              ],
              "bedrock_to_emote": [
                {"pattern": ".*", "replacement": "first"},
                {"pattern": "%s", "replacement": "later"}
              ]
            }
            """.formatted(UUID_ONE, UUID_TWO, UUID_TWO, UUID_ONE));

        assertEquals(UUID_ONE, config.toBedrock("pack:direct"));
        assertEquals(UUID_TWO, config.toBedrock("pack:other"));
        assertNull(config.toBedrock("other:emote"));
        assertEquals("pack:direct", config.toEmote(UUID_ONE));
        assertEquals("first", config.toEmote(UUID_TWO));
    }

    @Test
    void allowsManyToOneRegexAndSupportsCaptureGroups() {
        GeyserConfig config = read("""
            {
              "emote_to_bedrock": [{"pattern": "pack:(.*)", "replacement": "%s"}],
              "bedrock_to_emote": [{"pattern": "([a]{8})-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "replacement": "pack:$1"}]
            }
            """.formatted(UUID_ONE));

        assertEquals(UUID_ONE, config.toBedrock("pack:first"));
        assertEquals(UUID_ONE, config.toBedrock("pack:second"));
        assertEquals("pack:aaaaaaaa", config.toEmote(UUID_ONE));
    }

    @Test
    void normalizesStrictUuidValuesAndRoundTripsJson() {
        GeyserConfig config = read("""
            {
              "enabled": false,
              "mappings": {" pack:wave ": "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA"},
              "emote_to_bedrock": [{"pattern": "pack:(.*)", "replacement": "%s"}],
              "bedrock_to_emote": [{"pattern": "([b]{8})-bbbb-bbbb-bbbb-bbbbbbbbbbbb", "replacement": "pack:$1"}]
            }
            """.formatted(UUID_TWO));
        GeyserConfig roundTrip = read(config.toJson().toString());

        assertFalse(roundTrip.enabled());
        assertEquals(UUID_ONE, roundTrip.toBedrock("pack:wave"));
        assertEquals(UUID_TWO, roundTrip.toBedrock("pack:other"));
        assertEquals("pack:wave", roundTrip.toEmote("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA"));
        assertEquals("pack:bbbbbbbb", roundTrip.toEmote(UUID_TWO));
    }

    @Test
    void rejectsInvalidDirectMappingsAndRegexConfigurationOnLoad() {
        assertThrows(IllegalArgumentException.class, () -> read("""
            {"mappings": {"x": "not-a-uuid"}}
            """));
        assertThrows(IllegalArgumentException.class, () -> read("""
            {"mappings": {"   ": "%s"}}
            """.formatted(UUID_ONE)));
        assertThrows(IllegalArgumentException.class, () -> read("""
            {"mappings": {"x": "%s", " x ": "%s"}}
            """.formatted(UUID_ONE, UUID_TWO)));
        assertThrows(IllegalArgumentException.class, () -> read("""
            {"mappings": {"x": "%s", "y": "%s"}}
            """.formatted(UUID_ONE, UUID_ONE.toUpperCase())));
        assertThrows(IllegalArgumentException.class, () -> read("""
            {"emote_to_bedrock": [{"pattern": "[", "replacement": "x"}]}
            """));
        assertThrows(IllegalArgumentException.class, () -> read("""
            {"emote_to_bedrock": [{"pattern": "x", "replacement": "$1"}]}
            """));
        assertThrows(IllegalArgumentException.class, () -> read("""
            {"emote_to_bedrock": [{"pattern": "(x)", "replacement": "$١"}]}
            """));
    }

    @Test
    void returnsNoMappingForInvalidUuidOrInvalidRegexProducedValues() {
        GeyserConfig config = read("""
            {
              "emote_to_bedrock": [{"pattern": "bad", "replacement": "not-a-uuid"}],
              "bedrock_to_emote": [{"pattern": ".*", "replacement": "   "}]
            }
            """);

        assertNull(config.toBedrock("bad"));
        assertNull(config.toEmote(UUID_ONE));
        assertNull(config.toEmote("not-a-uuid"));
        assertNull(config.toEmote(" " + UUID_ONE));
    }

    private static GeyserConfig read(String json) {
        return GeyserConfig.read(JsonParser.parseString(json).getAsJsonObject());
    }
}
