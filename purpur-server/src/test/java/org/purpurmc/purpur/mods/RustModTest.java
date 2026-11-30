package org.purpurmc.purpur.mods;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Carga un mod Rust real por FFM. Ruta del .so/.dll en {@code -Ddrakes.test.mod=<ruta>}
 * (por ejemplo el create_rs.dll de "Create In Rust/target/debug"); sin ella se omite.
 */
class RustModTest {
    private static Path lib() {
        String p = System.getProperty("drakes.test.mod");
        assumeTrue(p != null && Files.isRegularFile(Path.of(p)), "sin -Ddrakes.test.mod");
        return Path.of(p);
    }

    @Test
    void loadsCreateMod() {
        RustMod m = RustMod.open(lib());
        assertTrue(m.active(), m.reason());
        assertEquals("create", m.id());
        assertEquals(54, m.registry().blocks().size());
        assertTrue(m.registry().assets().containsKey("assets/create/models/item/shaft.json"));
    }

    @Test
    void stepReturnsCommands() {
        RustMod m = RustMod.open(lib());
        JsonArray events = JsonParser.parseString("""
            [{"type":"placed","pos":{"world":"w","x":0,"y":0,"z":0},"block":"create:creative_motor","face":"down","player":"Steve"}]
            """).getAsJsonArray();
        JsonArray out = m.step(1, events);
        assertTrue(out.toString().contains("\"type\":\"orient\""), out.toString());
    }

    @Test
    void badInputDisablesMod() {
        RustMod m = RustMod.open(lib());
        JsonArray bogus = JsonParser.parseString("[{\"type\":\"no_existe\"}]").getAsJsonArray();
        assertEquals(0, m.step(1, bogus).size());
        assertTrue(!m.active() && m.reason().contains("entrada invalida"), m.reason());
    }
}
