package org.purpurmc.purpur.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Lo que un mod registró en {@code on_load}: bloques, ítems, recetas y assets del resource pack. */
public record ModRegistry(List<BlockDef> blocks, List<ItemDef> items, List<JsonObject> recipes, Map<String, byte[]> assets) {

    /** {@code model}: modelo fijo; {@code rotorModel}: modelo que gira. Cualquiera puede ser null. */
    public record BlockDef(String id, String item, String model, String rotorModel, boolean sensesFluid) {}

    public record ItemDef(String id, String name, String model) {}

    public static ModRegistry fromJson(JsonObject ok) {
        List<BlockDef> blocks = new ArrayList<>();
        for (JsonElement e : array(ok, "blocks")) {
            JsonObject o = e.getAsJsonObject();
            blocks.add(new BlockDef(str(o, "id"), str(o, "item"), str(o, "model"), str(o, "rotor_model"),
                o.has("senses_fluid") && o.get("senses_fluid").getAsBoolean()));
        }
        List<ItemDef> items = new ArrayList<>();
        for (JsonElement e : array(ok, "items")) {
            JsonObject o = e.getAsJsonObject();
            items.add(new ItemDef(str(o, "id"), str(o, "name"), str(o, "model")));
        }
        List<JsonObject> recipes = new ArrayList<>();
        for (JsonElement e : array(ok, "recipes")) {
            recipes.add(e.getAsJsonObject());
        }
        Map<String, byte[]> assets = new LinkedHashMap<>();
        if (ok.has("assets") && ok.get("assets").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : ok.getAsJsonObject("assets").entrySet()) {
                assets.put(e.getKey(), Base64.getDecoder().decode(e.getValue().getAsString()));
            }
        }
        return new ModRegistry(List.copyOf(blocks), List.copyOf(items), List.copyOf(recipes), assets);
    }

    private static JsonArray array(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonArray() ? o.getAsJsonArray(key) : new JsonArray();
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }
}
