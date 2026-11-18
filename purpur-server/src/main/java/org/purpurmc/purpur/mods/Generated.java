package org.purpurmc.purpur.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

/**
 * Archivos que el cargador genera a partir de lo que registra un mod Rust: blockstates, definiciones de
 * ítems, loot tables y recetas en el formato de Minecraft 26.2. Sin dependencias de Minecraft (testeable suelto).
 */
public final class Generated {
    /** Modelo vacío para bloques que solo muestran el rotor. */
    public static final String EMPTY_MODEL = Registration.NAMESPACE + ":block/empty";

    private Generated() {}

    /**
     * Variantes por {@code facing}: rotaciones que apuntan el +Y del modelo hacia la cara, como la vara del End.
     */
    public static String blockstate(String model) {
        String m = model == null ? EMPTY_MODEL : model;
        JsonObject variants = new JsonObject();
        variants.add("facing=up", variant(m, 0, 0));
        variants.add("facing=down", variant(m, 180, 0));
        variants.add("facing=north", variant(m, 90, 0));
        variants.add("facing=south", variant(m, 90, 180));
        variants.add("facing=east", variant(m, 90, 90));
        variants.add("facing=west", variant(m, 90, 270));
        JsonObject root = new JsonObject();
        root.add("variants", variants);
        return root.toString();
    }

    private static JsonObject variant(String model, int x, int y) {
        JsonObject v = new JsonObject();
        v.addProperty("model", model);
        if (x != 0) {
            v.addProperty("x", x);
        }
        if (y != 0) {
            v.addProperty("y", y);
        }
        return v;
    }

    public static String itemDefinition(String model) {
        return "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"" + model + "\"}}";
    }

    /** Receta de la ABI → JSON de data pack. Los ingredientes ya vienen como {@code ns:id} o {@code #ns:tag}. */
    public static String recipe(JsonObject abi) {
        JsonObject r = new JsonObject();
        JsonObject result = new JsonObject();
        result.addProperty("id", abi.get("result").getAsString());
        result.addProperty("count", abi.get("count").getAsInt());
        if ("shaped".equals(abi.get("type").getAsString())) {
            r.addProperty("type", "minecraft:crafting_shaped");
            r.add("pattern", abi.getAsJsonArray("pattern").deepCopy());
            JsonObject key = new JsonObject();
            for (Map.Entry<String, JsonElement> e : abi.getAsJsonObject("keys").entrySet()) {
                key.addProperty(e.getKey(), e.getValue().getAsString());
            }
            r.add("key", key);
        } else {
            r.addProperty("type", "minecraft:crafting_shapeless");
            JsonArray ing = new JsonArray();
            abi.getAsJsonArray("ingredients").forEach(e -> ing.add(e.getAsString()));
            r.add("ingredients", ing);
        }
        r.addProperty("category", "misc");
        r.add("result", result);
        return r.toString();
    }

    private static String ns(String id) {
        return id.substring(0, id.indexOf(':'));
    }

    private static String path(String id) {
        return id.substring(id.indexOf(':') + 1);
    }

    private static void put(Map<String, byte[]> out, String file, String content) {
        out.put(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** Resource pack del cliente: assets del mod + blockstates + definiciones de ítems + modelo vacío. */
    public static Map<String, byte[]> resources(ModRegistry r) {
        Map<String, byte[]> out = new TreeMap<>(r.assets());
        for (ModRegistry.BlockDef b : r.blocks()) {
            put(out, "assets/" + ns(b.id()) + "/blockstates/" + path(b.id()) + ".json", blockstate(b.model()));
        }
        for (ModRegistry.ItemDef i : r.items()) {
            put(out, "assets/" + ns(i.id()) + "/items/" + path(i.id()) + ".json", itemDefinition(i.model()));
        }
        // Los renderers dibujan modelos sueltos como ítems: definición por ruta de modelo.
        out.putAll(ModPack.itemDefinitions(r));
        // Nombres de bloques e ítems (los mods Rust traen un solo nombre; sirve para todos los idiomas).
        Map<String, JsonObject> langs = new TreeMap<>();
        for (ModRegistry.ItemDef i : r.items()) {
            JsonObject lang = langs.computeIfAbsent(ns(i.id()), k -> new JsonObject());
            String key = ns(i.id()) + "." + path(i.id());
            lang.addProperty("item." + key, i.name());
            if (r.blocks().stream().anyMatch(b -> b.id().equals(i.id()))) {
                lang.addProperty("block." + key, i.name());
            }
        }
        for (Map.Entry<String, JsonObject> e : langs.entrySet()) {
            for (String code : new String[] {"en_us", "es_es"}) {
                put(out, "assets/" + e.getKey() + "/lang/" + code + ".json", e.getValue().toString());
            }
        }
        put(out, "assets/" + Registration.NAMESPACE + "/models/block/empty.json", "{\"textures\":{\"particle\":\"minecraft:block/stone\"},\"elements\":[]}");
        return out;
    }

    /** Data pack: loot table de cada bloque (suelta su ítem) y las recetas del mod. */
    public static Map<String, byte[]> data(ModRegistry r, String modId) {
        Map<String, byte[]> out = new TreeMap<>();
        for (ModRegistry.BlockDef b : r.blocks()) {
            put(out, "data/" + ns(b.id()) + "/loot_table/blocks/" + path(b.id()) + ".json",
                "{\"type\":\"minecraft:block\",\"pools\":[{\"rolls\":1,\"entries\":[{\"type\":\"minecraft:item\",\"name\":\"" + b.item()
                    + "\"}],\"conditions\":[{\"condition\":\"minecraft:survives_explosion\"}]}]}");
        }
        int i = 0;
        for (JsonObject recipe : r.recipes()) {
            put(out, "data/" + Registration.NAMESPACE + "/recipe/" + modId + "_" + i++ + ".json", recipe(recipe));
        }
        return out;
    }
}
