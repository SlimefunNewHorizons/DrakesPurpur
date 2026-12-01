package org.purpurmc.purpur.mods;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class ModRegistryTest {
    @Test
    void parsesRegistration() {
        String asset = Base64.getEncoder().encodeToString("{\"parent\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        String json = """
            {"blocks":[{"id":"t:block","item":"t:block","model":null,"rotor_model":"t:item/block","senses_fluid":true}],
             "items":[{"id":"t:block","name":"Bloque","model":"t:item/block"}],
             "recipes":[{"type":"shapeless","result":"t:block","count":1,"ingredients":["minecraft:stone"]}],
             "assets":{"assets/t/models/item/block.json":"%s"}}
            """.formatted(asset);
        ModRegistry r = ModRegistry.fromJson(JsonParser.parseString(json).getAsJsonObject());
        assertEquals(1, r.blocks().size());
        assertNull(r.blocks().get(0).model());
        assertEquals("t:item/block", r.blocks().get(0).rotorModel());
        assertTrue(r.blocks().get(0).sensesFluid());
        assertEquals("Bloque", r.items().get(0).name());
        assertEquals(1, r.recipes().size());
        assertArrayEquals("{\"parent\":\"x\"}".getBytes(StandardCharsets.UTF_8), r.assets().get("assets/t/models/item/block.json"));
    }
}
