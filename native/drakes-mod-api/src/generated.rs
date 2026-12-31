//! Archivos del resource pack y del data pack que se arman a partir de lo que registra el mod.
//! Mismo contenido (como JSON) que armaba `Generated.java`, en el formato de Minecraft 26.2.

use crate::{BlockDef, Face, ItemDef, LOADER_NS, RecipeDef};
use serde_json::{Value, json};
use std::collections::BTreeMap;

fn name(f: Face) -> &'static str {
    match f {
        Face::Down => "down",
        Face::Up => "up",
        Face::North => "north",
        Face::South => "south",
        Face::West => "west",
        Face::East => "east",
    }
}

fn ns(id: &str) -> &str {
    id.split_once(':').map_or(id, |(n, _)| n)
}

fn path(id: &str) -> &str {
    id.split_once(':').map_or(id, |(_, p)| p)
}

/// Primer giro (x y luego y, de a 90 grados) que lleva `from` a `to`. Desde arriba da la tabla de siempre.
fn rotation(from: Face, to: Face) -> (u32, u32) {
    for x in 0..4 {
        for y in 0..4 {
            let mut d = from;
            for _ in 0..x {
                d = match d {
                    Face::Up => Face::North,
                    Face::North => Face::Down,
                    Face::Down => Face::South,
                    Face::South => Face::Up,
                    o => o,
                };
            }
            for _ in 0..y {
                d = match d {
                    Face::North => Face::East,
                    Face::East => Face::South,
                    Face::South => Face::West,
                    Face::West => Face::North,
                    o => o,
                };
            }
            if d == to {
                return (x * 90, y * 90);
            }
        }
    }
    unreachable!("{from:?} -> {to:?}")
}

/// Variantes por `facing`: el +Y del modelo (o su frente `model_facing`) apunta hacia la cara.
pub fn blockstate(model: Option<&str>, model_facing: Option<Face>) -> String {
    let m = model.map_or_else(|| format!("{LOADER_NS}:block/empty"), str::to_owned);
    let from = model_facing.unwrap_or(Face::Up);
    let mut variants = serde_json::Map::new();
    for to in [Face::Up, Face::Down, Face::North, Face::South, Face::East, Face::West] {
        let (x, y) = rotation(from, to);
        let mut v = json!({"model": m});
        if x != 0 {
            v["x"] = x.into();
        }
        if y != 0 {
            v["y"] = y.into();
        }
        variants.insert(format!("facing={}", name(to)), v);
    }
    json!({"variants": variants}).to_string()
}

fn item_definition(model: &str) -> String {
    json!({"model": {"type": "minecraft:model", "model": model}}).to_string()
}

/// Receta de la ABI -> JSON de data pack. Los ingredientes ya vienen como `ns:id` o `#ns:tag`.
pub fn recipe(r: &RecipeDef) -> Value {
    match r {
        RecipeDef::Shaped { result, count, pattern, keys } => json!({
            "type": "minecraft:crafting_shaped", "pattern": pattern, "key": keys,
            "category": "misc", "result": {"id": result, "count": count},
        }),
        RecipeDef::Shapeless { result, count, ingredients } => json!({
            "type": "minecraft:crafting_shapeless", "ingredients": ingredients,
            "category": "misc", "result": {"id": result, "count": count},
        }),
    }
}

/// Lo que el cargador agrega al resource pack: blockstates, definiciones de ítems, idiomas y modelo vacío.
/// Blockstates, idiomas y modelo vacío pisan a `mod_assets`; las definiciones de ítem no (gana la del mod).
pub fn resources(blocks: &[BlockDef], items: &[ItemDef], mod_assets: &BTreeMap<String, String>) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for b in blocks {
        out.insert(format!("assets/{}/blockstates/{}.json", ns(&b.id), path(&b.id)), blockstate(b.model.as_deref(), b.model_facing));
    }
    // Definiciones de ítem: la primera que llega a una ruta se queda (primero las de cada ítem, luego las de cada modelo).
    let mut defs = BTreeMap::new();
    for i in items {
        defs.entry(format!("assets/{}/items/{}.json", ns(&i.id), path(&i.id))).or_insert_with(|| item_definition(&i.model));
    }
    let mut models: Vec<&str> = Vec::new();
    for b in blocks {
        models.extend(b.model.as_deref());
        models.extend(b.rotor_model.as_deref());
        models.extend(b.parts.iter().map(|p| p.model.as_str()));
    }
    models.extend(items.iter().map(|i| i.model.as_str()));
    // Cualquier modelo del mod se puede dibujar suelto (p. ej. los medios ejes de set_shafts).
    let from_assets: Vec<String> = mod_assets
        .keys()
        .filter_map(|k| {
            let rest = k.strip_prefix("assets/")?.strip_suffix(".json")?;
            let (n, p) = rest.split_once("/models/")?;
            (!n.is_empty()).then(|| format!("{n}:{p}"))
        })
        .collect();
    for m in models.into_iter().chain(from_assets.iter().map(String::as_str)) {
        if let Some((n, p)) = m.split_once(':') {
            defs.entry(format!("assets/{n}/items/{p}.json")).or_insert_with(|| item_definition(m));
        }
    }
    out.extend(defs.into_iter().filter(|(k, _)| !mod_assets.contains_key(k)));
    // Nombres de bloques e ítems (los mods Rust traen un solo nombre; sirve para todos los idiomas).
    let mut langs: BTreeMap<&str, serde_json::Map<String, Value>> = BTreeMap::new();
    for i in items {
        let lang = langs.entry(ns(&i.id)).or_default();
        let key = format!("{}.{}", ns(&i.id), path(&i.id));
        lang.insert(format!("item.{key}"), i.name.clone().into());
        if blocks.iter().any(|b| b.id == i.id) {
            lang.insert(format!("block.{key}"), i.name.clone().into());
        }
    }
    for (n, lang) in langs {
        let text = Value::Object(lang).to_string();
        for code in ["en_us", "es_es"] {
            out.insert(format!("assets/{n}/lang/{code}.json"), text.clone());
        }
    }
    out.insert(
        format!("assets/{LOADER_NS}/models/block/empty.json"),
        r#"{"textures":{"particle":"minecraft:block/stone"},"elements":[]}"#.to_owned(),
    );
    out
}

/// Suma los textos propios (`ns` -> clave -> texto) a `assets/{ns}/lang/{en_us,es_es}.json`, junto a los nombres.
pub fn add_texts(out: &mut BTreeMap<String, String>, texts: &BTreeMap<String, BTreeMap<String, String>>) {
    for (ns, keys) in texts {
        for code in ["en_us", "es_es"] {
            let path = format!("assets/{ns}/lang/{code}.json");
            let mut lang: serde_json::Map<String, Value> =
                out.get(&path).and_then(|t| serde_json::from_str(t).ok()).unwrap_or_default();
            for (k, v) in keys {
                lang.insert(k.clone(), v.clone().into());
            }
            out.insert(path, Value::Object(lang).to_string());
        }
    }
}

/// Data pack: loot table de cada bloque (suelta su ítem) y las recetas del mod.
pub fn data(blocks: &[BlockDef], recipes: &[RecipeDef], mod_id: &str) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    // Sin tabla, el bloque no suelta nada; 26.2 rechaza una tabla con `minecraft:air`.
    for b in blocks.iter().filter(|b| b.item != "minecraft:air") {
        let loot = json!({"type": "minecraft:block", "pools": [{"rolls": 1,
            "entries": [{"type": "minecraft:item", "name": b.item}],
            "conditions": [{"condition": "minecraft:survives_explosion"}]}]});
        out.insert(format!("data/{}/loot_table/blocks/{}.json", ns(&b.id), path(&b.id)), loot.to_string());
    }
    for (i, r) in recipes.iter().enumerate() {
        out.insert(format!("data/{LOADER_NS}/recipe/{mod_id}_{i}.json"), recipe(r).to_string());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{Value, json};

    fn block(id: &str, item: &str, model: Option<&str>, rotor: Option<&str>) -> BlockDef {
        serde_json::from_value(json!({"id": id, "item": item, "model": model, "rotor_model": rotor, "senses_fluid": false})).unwrap()
    }

    fn item(id: &str, name: &str, model: &str) -> ItemDef {
        serde_json::from_value(json!({"id": id, "name": name, "model": model})).unwrap()
    }

    fn j(s: &str) -> Value {
        serde_json::from_str(s).unwrap()
    }

    #[test]
    fn blockstate_has_six_facings() {
        let v = j(&blockstate(Some("create:item/gearbox"), None))["variants"].clone();
        assert_eq!(v.as_object().unwrap().len(), 6);
        assert_eq!(v["facing=up"]["model"], "create:item/gearbox");
        assert_eq!(v["facing=down"]["x"], 180);
        assert_eq!(v["facing=north"]["x"], 90);
        assert_eq!(v["facing=east"]["y"], 90);
    }

    #[test]
    fn empty_blockstate_uses_loader_model() {
        let v = j(&blockstate(None, None));
        assert_eq!(v["variants"]["facing=up"]["model"], "drakes_rust_loader:block/empty");
    }

    #[test]
    fn mod_item_definition_wins() {
        // Las gafas traen su definición: no se reemplaza por la genérica del ítem.
        let assets = BTreeMap::from([("assets/t/items/g.json".to_owned(), "e30=".to_owned())]);
        let r = resources(&[], &[item("t:g", "G", "t:item/g")], &assets);
        assert!(!r.contains_key("assets/t/items/g.json"));
        assert!(r.contains_key("assets/t/items/item/g.json"));
    }

    #[test]
    fn blockstate_rotates_model_with_other_front() {
        let v = j(&blockstate(Some("create:block/x"), Some(Face::South)))["variants"].clone();
        assert_eq!(v["facing=south"].as_object().unwrap().len(), 1);
        assert_eq!(v["facing=east"]["y"], 270);
        assert_eq!(v["facing=up"]["x"], 90);
    }

    #[test]
    fn blockstate_up_front_is_default() {
        assert_eq!(blockstate(Some("m"), None), blockstate(Some("m"), Some(Face::Up)));
    }

    #[test]
    fn shaped_recipe_to_json() {
        let r: RecipeDef = serde_json::from_value(
            json!({"type": "shaped", "result": "create:shaft", "count": 8, "pattern": ["A", "A"], "keys": {"A": "create:andesite_alloy"}}),
        )
        .unwrap();
        let v = recipe(&r);
        assert_eq!(v["type"], "minecraft:crafting_shaped");
        assert_eq!(v["key"]["A"], "create:andesite_alloy");
        assert_eq!(v["pattern"], json!(["A", "A"]));
        assert_eq!(v["result"]["id"], "create:shaft");
        assert_eq!(v["result"]["count"], 8);
        assert_eq!(v["category"], "misc");
    }

    #[test]
    fn shapeless_recipe_keeps_tags() {
        let r: RecipeDef = serde_json::from_value(
            json!({"type": "shapeless", "result": "create:cogwheel", "count": 1, "ingredients": ["create:shaft", "#minecraft:planks"]}),
        )
        .unwrap();
        let v = recipe(&r);
        assert_eq!(v["type"], "minecraft:crafting_shapeless");
        assert_eq!(v["ingredients"][1], "#minecraft:planks");
    }

    #[test]
    fn resources_cover_items_blocks_and_models() {
        let res = resources(
            &[block("t:a", "t:a", Some("t:block/base"), Some("t:item/a"))],
            &[item("t:a", "A", "t:item/a")],
            &BTreeMap::new(),
        );
        assert!(res.contains_key("assets/t/blockstates/a.json"));
        assert!(res["assets/t/items/a.json"].contains("\"t:item/a\""));
        assert!(res.contains_key("assets/t/items/block/base.json"));
        assert!(res.contains_key("assets/drakes_rust_loader/models/block/empty.json"));
        assert_eq!(j(&res["assets/t/lang/es_es.json"])["block.t.a"], "A");
        assert!(res.contains_key("assets/t/lang/en_us.json"));
    }

    #[test]
    fn loot_table_drops_the_block_item() {
        let rec: RecipeDef = serde_json::from_value(
            json!({"type": "shapeless", "result": "t:a", "count": 1, "ingredients": ["minecraft:stone"]}),
        )
        .unwrap();
        let d = data(&[block("t:a", "t:a", None, None)], &[rec], "t");
        assert!(d["data/t/loot_table/blocks/a.json"].contains("\"t:a\""));
        assert!(d.contains_key("data/drakes_rust_loader/recipe/t_0.json"));
        // Un bloque que no suelta nada no lleva tabla (26.2 rechaza `minecraft:air` en una).
        let d = data(&[block("t:b", "minecraft:air", None, None)], &[], "t");
        assert!(!d.contains_key("data/t/loot_table/blocks/b.json"), "{d:?}");
    }

    #[test]
    fn item_definitions_cover_every_model() {
        let defs = resources(
            &[block("t:a", "t:a", Some("t:block/base"), Some("t:item/a"))],
            &[item("t:a", "A", "t:item/a")],
            &BTreeMap::new(),
        );
        assert!(defs["assets/t/items/item/a.json"].contains("\"t:item/a\""));
        assert!(defs.contains_key("assets/t/items/block/base.json"));
        // Modelos que solo existen como asset del mod (medios ejes) y piezas de bloque.
        let assets = BTreeMap::from([("assets/t/models/block/shaft_half.json".to_owned(), "e30=".to_owned())]);
        let b: BlockDef = serde_json::from_value(json!({"id": "t:p", "item": "t:p", "model": "t:block/p", "rotor_model": null,
            "senses_fluid": false, "parts": [{"model": "t:block/head", "spins": false}, {"model": "t:block/whisk", "spins": true}]}))
        .unwrap();
        let defs = resources(&[b], &[], &assets);
        assert!(defs.contains_key("assets/t/items/block/shaft_half.json"));
        assert!(defs.contains_key("assets/t/items/block/whisk.json"));
    }

    #[test]
    fn lang_keeps_non_ascii() {
        let res = resources(&[], &[item("t:g", "Engranaje pequeño", "t:item/g")], &BTreeMap::new());
        for code in ["es_es", "en_us"] {
            let v = j(&res[&format!("assets/t/lang/{code}.json")]);
            assert_eq!(v["item.t.g"], "Engranaje pequeño");
        }
    }

    #[test]
    fn add_texts_merges_with_names() {
        let mut res = resources(&[], &[item("t:g", "G", "t:item/g")], &BTreeMap::new());
        let texts = BTreeMap::from([
            ("t".to_owned(), BTreeMap::from([("death.attack.t.x".to_owned(), "%1$s fue empalado".to_owned())])),
            ("u".to_owned(), BTreeMap::from([("k".to_owned(), "v".to_owned())])),
        ]);
        add_texts(&mut res, &texts);
        for code in ["es_es", "en_us"] {
            let v = j(&res[&format!("assets/t/lang/{code}.json")]);
            assert_eq!(v["item.t.g"], "G");
            assert_eq!(v["death.attack.t.x"], "%1$s fue empalado");
            assert_eq!(j(&res[&format!("assets/u/lang/{code}.json")])["k"], "v");
        }
    }
}
