package io.github.hanhy06.emote.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GeyserConfigReloadTest {
    @TempDir Path directory;

    @Test
    void preparesMappingsWithoutApplyingAndPreservesCurrentStateAfterInvalidReload() throws Exception {
        ConfigManager manager = new ConfigManager(this.directory, null);
        var initial = manager.prepare();
        assertNotNull(initial);
        manager.apply(initial);
        Path file = this.directory.resolve("emote/geyser.json");
        String uuid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
        Files.writeString(file, """
            {"mappings": {"hello": "%s"}}
            """.formatted(uuid));

        var prepared = manager.prepare();
        assertNotNull(prepared);
        assertNull(manager.getGeyserConfig().toBedrock("hello"));
        manager.apply(prepared);
        assertEquals(uuid, manager.getGeyserConfig().toBedrock("hello"));

        Files.writeString(file, """
            {"mappings": {"[": "%s"}}
            """.formatted(uuid));
        assertNull(manager.prepare());
        assertEquals("hello", manager.getGeyserConfig().toEmote(uuid, List.of()));
    }
}
