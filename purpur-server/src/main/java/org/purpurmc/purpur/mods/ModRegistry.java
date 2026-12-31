// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lo que un mod registró en {@code on_load}: bloques, ítems, recetas y assets del resource pack.
 * {@code generated}: archivos del resource pack que arma Rust (pisan a {@code assets}); {@code data}: los del data pack.
 */
public record ModRegistry(List<BlockDef> blocks, List<ItemDef> items, List<JsonObject> recipes, Map<String, byte[]> assets,
        Map<String, byte[]> generated, Map<String, byte[]> data, ContraptionRules contraption) {

    /**
     * Reglas de contrapción (ids o etiquetas {@code #ns:tag}) y límites; {@code contraption()} es null si el mod no las registró.
     * {@code sails}: bloques que cuentan como vela del molino; {@code sideAttached}: pegados a los vecinos de las caras cuyo eje
     * no es el de su {@code FACING}; {@code minSails}: velas que necesita un molino para armar; {@code contacts}: bloques que
     * cuentan como contacto del ascensor si su {@code FACING} es horizontal; {@code actors}: id del bloque -> qué hace
     * montado (por ahora {@code "drill"}).
     */
    public record ContraptionRules(List<String> immovable, List<String> fragile, int maxBlocks, int maxPoles, int maxLine, List<String> hanging,
            List<String> sails, List<String> sideAttached, int minSails, List<String> contacts, Map<String, String> actors) {
        /** Reglas sin actores (las de la parte 2 del hito 7). */
        public ContraptionRules(List<String> immovable, List<String> fragile, int maxBlocks, int maxPoles, int maxLine, List<String> hanging,
                List<String> sails, List<String> sideAttached, int minSails, List<String> contacts) {
            this(immovable, fragile, maxBlocks, maxPoles, maxLine, hanging, sails, sideAttached, minSails, contacts, Map.of());
        }

        /** Reglas sin velas (las de la etapa 2). */
        public ContraptionRules(List<String> immovable, List<String> fragile, int maxBlocks, int maxPoles, int maxLine, List<String> hanging) {
            this(immovable, fragile, maxBlocks, maxPoles, maxLine, hanging, List.of(), List.of(), 0);
        }

        /** Reglas sin contactos (las de la etapa 3). */
        public ContraptionRules(List<String> immovable, List<String> fragile, int maxBlocks, int maxPoles, int maxLine, List<String> hanging,
                List<String> sails, List<String> sideAttached, int minSails) {
            this(immovable, fragile, maxBlocks, maxPoles, maxLine, hanging, sails, sideAttached, minSails, List.of());
        }
    }

    /**
     * {@code model}: modelo fijo; {@code rotorModel}: modelo que gira (cualquiera puede ser null).
     * {@code shape}: cajas de colisión {x0,y0,z0,x1,y1,z1} en píxeles con +Y = orientación; vacío = cubo completo.
     * {@code modelFacing}: hacia dónde mira el modelo fijo tal como viene (null = arriba).
     * {@code rotorPivot}: pivote del rotor en px {x,y,z} (gira sobre −X por ahí, como la hoja de la cosechadora), o null.
     */
    public record BlockDef(String id, String item, String model, String rotorModel, boolean sensesFluid, List<float[]> shape,
            boolean sensesRedstone, String modelFacing, List<Part> parts, ValueDef value, String cog, float[] rotorPivot) {}

    /** Tablero de valores del bloque (como {@code ValueSettingsBoard} de Create), o null. */
    public record ValueDef(String label, List<String> rows, int max, int milestone) {}

    /** Pieza extra del bloque: se mueve con {@code set_part}; {@code spins} = gira con el rotor. */
    /** {@code hinge}: pivote en píxeles (gira en X con {@code set_part.angle}); {@code bob}: amplitud px y divisor de ticks. */
    /** Pieza extra del bloque; {@code hingeAxis} = eje de la bisagra ("x", "y" o "z"; null = x). */
    /** {@code parent}: índice de la pieza de la que cuelga (hereda su desplazamiento y su bisagra), o null. */
    public record Part(String model, boolean spins, float[] hinge, float[] bob, String hingeAxis, float scale, Integer parent) {}

    private static float[] floats(JsonObject o, String key) {
        if (!o.has(key) || o.get(key).isJsonNull()) {
            return null;
        }
        JsonArray a = o.getAsJsonArray(key);
        float[] out = new float[a.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.get(i).getAsFloat();
        }
        return out;
    }

    /** El pivote solo si son 3 valores. */
    private static float[] pivot(float[] p) {
        return p != null && p.length == 3 ? p : null;
    }

    /** {@code head}: se pone en la cabeza (gafas); {@code tool}: agachado también hace clic en bloques (llave). */
    /** {@code selects}: ids de bloque que el ítem marca en vez de usarse (el brazo de Create); vacío = ninguno. */
    /** {@code glue}: pega cajas para las contrapciones (el pegamento de Create); {@code durability}: usos, 0 = sin desgaste. */
    public record ItemDef(String id, String name, String model, boolean head, boolean tool, List<String> selects, boolean glue,
            int durability) {
        public ItemDef(String id, String name, String model, boolean head, boolean tool, List<String> selects) {
            this(id, name, model, head, tool, selects, false, 0);
        }
    }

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
            List<Part> parts = new ArrayList<>();
            for (JsonElement pe : array(o, "parts")) {
                JsonObject po = pe.getAsJsonObject();
                parts.add(new Part(str(po, "model"), po.has("spins") && po.get("spins").getAsBoolean(), floats(po, "hinge"), floats(po, "bob"),
                    po.has("hinge_axis") && !po.get("hinge_axis").isJsonNull() ? po.get("hinge_axis").getAsString() : null,
                    po.has("scale") && !po.get("scale").isJsonNull() ? po.get("scale").getAsFloat() : 1f,
                    po.has("parent") && !po.get("parent").isJsonNull() ? Integer.valueOf(po.get("parent").getAsInt()) : null));
            }
            ValueDef value = null;
            if (o.has("value") && o.get("value").isJsonObject()) {
                JsonObject vo = o.getAsJsonObject("value");
                List<String> rows = new ArrayList<>();
                for (JsonElement re : array(vo, "rows")) {
                    rows.add(re.getAsString());
                }
                value = new ValueDef(str(vo, "label"), List.copyOf(rows), vo.get("max").getAsInt(), vo.get("milestone").getAsInt());
            }
            blocks.add(new BlockDef(str(o, "id"), str(o, "item"), str(o, "model"), str(o, "rotor_model"),
                o.has("senses_fluid") && o.get("senses_fluid").getAsBoolean(), List.copyOf(shape),
                o.has("senses_redstone") && o.get("senses_redstone").getAsBoolean(), str(o, "model_facing"), List.copyOf(parts), value, str(o, "cog"),
                pivot(floats(o, "rotor_pivot"))));
        }
        List<ItemDef> items = new ArrayList<>();
        for (JsonElement e : array(ok, "items")) {
            JsonObject o = e.getAsJsonObject();
            List<String> selects = new ArrayList<>();
            for (JsonElement s : array(o, "selects")) {
                selects.add(s.getAsString());
            }
            items.add(new ItemDef(str(o, "id"), str(o, "name"), str(o, "model"),
                o.has("head") && o.get("head").getAsBoolean(), o.has("tool") && o.get("tool").getAsBoolean(), List.copyOf(selects),
                o.has("glue") && o.get("glue").getAsBoolean(), o.has("durability") ? o.get("durability").getAsInt() : 0));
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
        ContraptionRules rules = null;
        if (ok.has("contraption") && ok.get("contraption").isJsonObject()) {
            JsonObject c = ok.getAsJsonObject("contraption");
            rules = new ContraptionRules(strings(c, "immovable"), strings(c, "fragile"),
                c.get("max_blocks").getAsInt(), c.get("max_poles").getAsInt(), c.get("max_line").getAsInt(), strings(c, "hanging"),
                strings(c, "sails"), strings(c, "side_attached"), c.has("min_sails") ? c.get("min_sails").getAsInt() : 0,
                strings(c, "contacts"), stringMap(c, "actors"));
        }
        return new ModRegistry(List.copyOf(blocks), List.copyOf(items), List.copyOf(recipes), assets, texts(ok, "generated"), texts(ok, "data"), rules);
    }

    /** Mapa ruta -> texto JSON (ya sin base64) como bytes UTF-8; vacío si falta la clave. */
    private static Map<String, byte[]> texts(JsonObject o, String key) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (o.has(key) && o.get(key).isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject(key).entrySet()) {
                out.put(e.getKey(), e.getValue().getAsString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    /** Objeto de textos; vacío si falta la clave. */
    private static Map<String, String> stringMap(JsonObject o, String key) {
        Map<String, String> out = new LinkedHashMap<>();
        if (o.has(key) && o.get(key).isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject(key).entrySet()) {
                out.put(e.getKey(), e.getValue().getAsString());
            }
        }
        return Map.copyOf(out);
    }

    private static List<String> strings(JsonObject o, String key) {
        List<String> out = new ArrayList<>();
        for (JsonElement e : array(o, key)) {
            out.add(e.getAsString());
        }
        return List.copyOf(out);
    }

    private static JsonArray array(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonArray() ? o.getAsJsonArray(key) : new JsonArray();
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }
}
