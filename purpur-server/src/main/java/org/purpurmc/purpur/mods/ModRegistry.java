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

    /**
     * {@code model}: modelo fijo; {@code rotorModel}: modelo que gira (cualquiera puede ser null).
     * {@code shape}: cajas de colisión {x0,y0,z0,x1,y1,z1} en píxeles con +Y = orientación; vacío = cubo completo.
     */
    public record BlockDef(String id, String item, String model, String rotorModel, boolean sensesFluid, List<float[]> shape) {}

    public record ItemDef(String id, String name, String model) {}

    public static ModRegistry fromJson(JsonObject ok) {
        List<BlockDef> blocks = new ArrayList<>();
        for (JsonElement e : array(ok, "blocks")) {
            JsonObject o = e.getAsJsonObject();
            List<float[]> shape = new ArrayList<>();
            for (JsonElement box : array(o, "shape")) {
                JsonArray b = box.getAsJsonArray();
                float[] f = new float[6];
                for (int i = 0; i < 6; i++) {
                    f[i] = b.get(i).getAsFloat();
                }
                shape.add(f);
            }
            blocks.add(new BlockDef(str(o, "id"), str(o, "item"), str(o, "model"), str(o, "rotor_model"),
                o.has("senses_fluid") && o.get("senses_fluid").getAsBoolean(), List.copyOf(shape)));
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
