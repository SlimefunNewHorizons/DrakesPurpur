package org.purpurmc.purpur.mods;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;

class ModPackTest {
    private static Map<String, byte[]> read(byte[] zip) throws IOException {
        Map<String, byte[]> out = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                out.put(e.getName(), in.readAllBytes());
            }
        }
        return out;
    }

    @Test
    void buildContainsMcmeta() throws IOException {
        Map<String, byte[]> files = new TreeMap<>(Map.of("assets/t/models/item/a.json", "{}".getBytes(StandardCharsets.UTF_8)));
        Map<String, byte[]> zip = read(ModPack.build(files, 70));
        String meta = new String(zip.get("pack.mcmeta"), StandardCharsets.UTF_8);
        assertTrue(meta.contains("\"pack_format\":70"), meta);
        assertTrue(meta.contains("\"min_format\":70"), meta);
        assertEquals("{}", new String(zip.get("assets/t/models/item/a.json"), StandardCharsets.UTF_8));
    }

    @Test
    void sha1Stable() {
        Map<String, byte[]> files = new TreeMap<>(Map.of("a.txt", new byte[] {1, 2, 3}));
        String a = ModPack.sha1Hex(ModPack.build(files, 70));
        String b = ModPack.sha1Hex(ModPack.build(files, 70));
        assertEquals(a, b);
        assertTrue(a.matches("[0-9a-f]{40}"), a);
    }
}
