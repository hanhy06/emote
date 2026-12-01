package io.github.hanhy06.emote.config;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GeyserConfigTest {
    private static final String UUID_ONE = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private static final String UUID_TWO = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";

    @Test
    void defaultMappingsRoundTripAndReferToBundledEmotesWhileExplicitEmptyDisablesThem() throws Exception {
        var json = GeyserConfig.defaults().toJson();
        GeyserConfig config = GeyserConfig.read(json);
        assertEquals(2, json.size());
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
            assertEquals(emoteId, config.toEmote(bedrockId, List.of()));
            assertEquals(bedrockId, read("{}").toBedrock(emoteId));
            assertNull(read("{\"mappings\": {}}").toBedrock(emoteId));
        }
    }

    @Test
    void prefersLiteralIdsInBothDirectionsAndPreservesRegexOrderThroughJson() {
        GeyserConfig config = read("""
            {
              "enabled": false,
              "mappings": {
                "pack:.*": "%s",
                "pack:direct": "%s",
                "pack:canonical": "%s",
                "pack:another": "%s",
                "pack:later.*": "%s"
              }
            }
            """.formatted(UUID_ONE, UUID_TWO, UUID_ONE, UUID_ONE, UUID_TWO));
        GeyserConfig roundTrip = GeyserConfig.read(config.toJson());

        assertFalse(roundTrip.enabled());
        assertEquals(UUID_TWO, roundTrip.toBedrock("pack:direct"));
        assertEquals(UUID_ONE, roundTrip.toBedrock("pack:later1"));
        assertEquals("pack:canonical", roundTrip.toEmote(UUID_ONE, List.of("pack:aaa")));
        assertEquals("pack:direct", roundTrip.toEmote(UUID_TWO, List.of("pack:later1")));
        assertNull(roundTrip.toBedrock("other:emote"));
    }

    @Test
    void resolvesRegexOnlyReverseMappingsFromLoadedIdsWithoutUsingShadowedRules() {
        GeyserConfig config = read("""
            {"mappings": {"pack:wave(?:_.*)?": "%s", "pack:.*": "%s"}}
            """.formatted(UUID_ONE, UUID_TWO));
        var loaded = List.of("pack:wave_z", "pack:other", "pack:wave_a");

        assertEquals(UUID_ONE, config.toBedrock("pack:wave_z"));
        assertEquals("pack:wave_a", config.toEmote(UUID_ONE, loaded));
        assertEquals("pack:other", config.toEmote(UUID_TWO, loaded));
        assertNull(config.toEmote(UUID_ONE, List.of("other:wave")));
        assertNull(config.toEmote(UUID_TWO, List.of("pack:wave_z")));
    }

    @Test
    void usesAccessControlLiteralAndRegexMatchingIncludingFullMatches() {
        GeyserConfig config = read("""
            {"mappings": {"pack:hello.short": "%s", "pack:hello_(a|b)": "%s"}}
            """.formatted(UUID_ONE.toUpperCase(), UUID_TWO));
        var access = new AccessConfig.PermissionEntry(AccessConfig.DEFAULT_PERMISSION,
            List.of("pack:hello.short", "pack:hello_(a|b)"), java.util.Optional.empty(), java.util.Optional.empty());
        for (String id : List.of("pack:hello.short", "pack:helloXshort", "pack:hello_a", "pack:hello_b", "pack:hello_ab", "xpack:hello_a")) {
            assertEquals(access.matchesEmote(id), config.toBedrock(id) != null, id);
        }
        assertEquals(UUID_ONE, config.toBedrock("pack:hello.short"));
        assertEquals("pack:hello.short", config.toEmote(UUID_ONE.toUpperCase(), List.of()));
        assertNull(config.toEmote(" " + UUID_ONE, List.of("pack:hello.short")));

        GeyserConfig wildcard = read("""
            {"mappings": {"*": "%s"}}
            """.formatted(UUID_ONE));
        assertEquals("a:first", wildcard.toEmote(UUID_ONE, List.of("z:last", "a:first")));
        assertEquals(UUID_ONE, GeyserConfig.read(wildcard.toJson()).toBedrock("other:any"));
    }

    @Test
    void rejectsInvalidUuidPatternsAndNormalizedDuplicateKeys() {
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
            {"mappings": {"[": "%s"}}
            """.formatted(UUID_ONE)));
    }

    private static GeyserConfig read(String json) {
        return GeyserConfig.read(JsonParser.parseString(json).getAsJsonObject());
    }
}
