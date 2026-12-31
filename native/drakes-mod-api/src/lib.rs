//! SDK de mods Rust para DrakesPurpur.
//!
//! Un mod implementa [`Mod`] y llama `drakes_mod!(MiMod);`. El server lo carga desde `mods/` al arrancar,
//! llama a `on_load` (registro de bloques, ítems, recetas y assets) y luego a `on_step` una vez por tick
//! con los eventos del tick. El mod responde con [`Cmd`]: nunca toca el mundo directamente.

mod generated;
mod types;
#[doc(hidden)]
pub mod wire;

pub use types::*;

use base64::Engine;
use std::ffi::CString;

/// Versión de la ABI. El server rechaza mods con otra versión.
pub const API_VERSION: u32 = 1;

/// Namespace de lo que genera el cargador (modelo vacio, recetas).
pub const LOADER_NS: &str = "drakes_rust_loader";

/// Lo que el mod registra en `on_load`.
pub struct ModContext {
    reg: wire::Registration,
    log: Option<wire::LogFn>,
}

impl ModContext {
    #[doc(hidden)]
    pub fn new(log: Option<wire::LogFn>) -> Self {
        Self { reg: wire::Registration::default(), log }
    }

    pub fn register_block(&mut self, b: BlockDef) {
        self.reg.blocks.push(b);
    }

    pub fn register_item(&mut self, i: ItemDef) {
        self.reg.items.push(i);
    }

    pub fn register_recipe(&mut self, r: RecipeDef) {
        self.reg.recipes.push(r);
    }

    /// `path` es la ruta dentro del resource pack, p. ej. `assets/create/models/item/shaft.json`.
    pub fn add_asset(&mut self, path: &str, bytes: &[u8]) {
        self.reg.assets.insert(path.to_owned(), base64::engine::general_purpose::STANDARD.encode(bytes));
    }

    /// Reglas y límites de las contrapciones (los usa el host al recorrer).
    pub fn set_contraption_rules(&mut self, r: ContraptionRules) {
        self.reg.contraption = Some(r);
    }

    /// Archivo propio del data pack (texto JSON), p. ej. `data/create/damage_type/x.json`; lo generado no lo pisa.
    pub fn add_data(&mut self, path: &str, text: &str) {
        self.reg.data.insert(path.to_owned(), text.to_owned());
    }

    /// Texto propio en el idioma generado de `ns` (todos los idiomas, como los nombres), p. ej. un mensaje de muerte.
    pub fn add_text(&mut self, ns: &str, key: &str, text: &str) {
        self.reg.texts.entry(ns.to_owned()).or_default().insert(key.to_owned(), text.to_owned());
    }

    pub fn log(&self, msg: &str) {
        if let (Some(f), Ok(c)) = (self.log, CString::new(msg)) {
            f(c.as_ptr());
        }
    }

    #[doc(hidden)]
    pub fn registered_blocks(&self) -> &[BlockDef] {
        &self.reg.blocks
    }
    #[doc(hidden)]
    pub fn registered_items(&self) -> &[ItemDef] {
        &self.reg.items
    }
    #[doc(hidden)]
    pub fn registered_recipes(&self) -> &[RecipeDef] {
        &self.reg.recipes
    }
    #[doc(hidden)]
    pub fn contraption_rules(&self) -> Option<&ContraptionRules> {
        self.reg.contraption.as_ref()
    }
    #[doc(hidden)]
    pub fn registered_data(&self) -> &std::collections::BTreeMap<String, String> {
        &self.reg.data
    }
    #[doc(hidden)]
    pub fn registered_texts(&self) -> &std::collections::BTreeMap<String, std::collections::BTreeMap<String, String>> {
        &self.reg.texts
    }
    #[doc(hidden)]
    pub fn has_asset(&self, path: &str) -> bool {
        self.reg.assets.contains_key(path)
    }
}

pub trait Mod: Send + 'static {
    fn metadata() -> Metadata
    where
        Self: Sized;
    fn new() -> Self
    where
        Self: Sized;
    fn on_load(&mut self, ctx: &mut ModContext);
    fn on_step(&mut self, tick: u64, events: Vec<Event>, out: &mut Vec<Cmd>);
    fn on_disable(&mut self) {}
}

/// Exporta la ABI C del mod. Úsalo una vez en la raíz del crate `cdylib`.
#[macro_export]
macro_rules! drakes_mod {
    ($t:ty) => {
        #[unsafe(no_mangle)]
        pub static DRAKES_MOD_API_VERSION: u32 = $crate::API_VERSION;

        static __DRAKES_MOD: ::std::sync::Mutex<Option<$t>> = ::std::sync::Mutex::new(None);
        static __DRAKES_META: ::std::sync::OnceLock<::std::ffi::CString> = ::std::sync::OnceLock::new();

        #[unsafe(no_mangle)]
        pub extern "C" fn drakes_mod_metadata() -> *const ::std::ffi::c_char {
            $crate::wire::metadata::<$t>(&__DRAKES_META)
        }

        #[unsafe(no_mangle)]
        pub extern "C" fn drakes_mod_load(log: Option<$crate::wire::LogFn>) -> *mut ::std::ffi::c_char {
            $crate::wire::load::<$t>(&__DRAKES_MOD, log)
        }

        /// # Safety
        /// `input` apunta a `len` bytes válidos de JSON.
        #[unsafe(no_mangle)]
        pub unsafe extern "C" fn drakes_mod_step(input: *const u8, len: usize) -> *mut ::std::ffi::c_char {
            unsafe { $crate::wire::step::<$t>(&__DRAKES_MOD, input, len) }
        }

        /// # Safety
        /// `p` salió de `drakes_mod_load` o `drakes_mod_step`.
        #[unsafe(no_mangle)]
        pub unsafe extern "C" fn drakes_mod_free(p: *mut ::std::ffi::c_char) {
            unsafe { $crate::wire::free(p) }
        }

        #[unsafe(no_mangle)]
        pub extern "C" fn drakes_mod_disable() {
            $crate::wire::disable::<$t>(&__DRAKES_MOD)
        }
    };
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::{CStr, c_char};

    struct TestMod;

    impl Mod for TestMod {
        fn metadata() -> Metadata {
            Metadata { id: "test".into(), name: "Test".into(), version: "0.1.0".into(), authors: vec!["t".into()] }
        }
        fn new() -> Self {
            TestMod
        }
        fn on_load(&mut self, ctx: &mut ModContext) {
            ctx.register_block(BlockDef {
                id: "test:block".into(),
                item: "test:block".into(),
                model: Some("test:item/block".into()),
                rotor_model: None,
                senses_fluid: false,
                shape: vec![],
                senses_redstone: false,
                model_facing: None,
                parts: vec![],
                value: None,
                cog: None,
                rotor_pivot: None,
            });
            ctx.add_asset("assets/test/models/item/block.json", b"{\"parent\":\"x\"}");
        }
        fn on_step(&mut self, _tick: u64, events: Vec<Event>, out: &mut Vec<Cmd>) {
            for ev in events {
                match ev {
                    Event::Placed { player, .. } => out.push(Cmd::ActionBar { player, text: "hola".into() }),
                    Event::Interact { .. } => panic!("boom en interact"),
                    _ => {}
                }
            }
        }
    }

    drakes_mod!(TestMod);

    fn take(p: *mut c_char) -> serde_json::Value {
        let s = unsafe { CStr::from_ptr(p) }.to_str().unwrap().to_owned();
        unsafe { drakes_mod_free(p) };
        serde_json::from_str(&s).unwrap()
    }

    fn step(input: &str) -> serde_json::Value {
        take(drakes_mod_load(None));
        take(unsafe { drakes_mod_step(input.as_ptr(), input.len()) })
    }

    const POS: &str = r#"{"world":"world","x":1,"y":2,"z":3}"#;

    #[test]
    fn blockdef_without_shape_still_parses() {
        let b: BlockDef = serde_json::from_str(
            r#"{"id":"a:b","item":"a:b","model":null,"rotor_model":null,"senses_fluid":false}"#,
        )
        .unwrap();
        assert!(b.shape.is_empty());
    }

    #[test]
    fn redstone_and_model_facing_are_opt_in() {
        let b: BlockDef = serde_json::from_str(
            r#"{"id":"a:b","item":"a:b","model":null,"rotor_model":null,"senses_fluid":false}"#,
        )
        .unwrap();
        assert!(!b.senses_redstone);
        assert_eq!(b.model_facing, None);
        let ev: Event = serde_json::from_str(r#"{"type":"redstone","pos":{"world":"w","x":0,"y":0,"z":0},"power":7}"#).unwrap();
        assert_eq!(ev, Event::Redstone { pos: Pos::new("w", 0, 0, 0), power: 7 });
    }

    #[test]
    fn rotor_pivot_is_opt_in() {
        let b: BlockDef = serde_json::from_str(
            r#"{"id":"a:b","item":"a:b","model":null,"rotor_model":null,"senses_fluid":false}"#,
        )
        .unwrap();
        assert_eq!(b.rotor_pivot, None);
        let b: BlockDef = serde_json::from_str(
            r#"{"id":"a:b","item":"a:b","model":null,"rotor_model":"a:r","senses_fluid":false,"rotor_pivot":[8,6,9]}"#,
        )
        .unwrap();
        assert_eq!(b.rotor_pivot, Some([8.0, 6.0, 9.0]));
    }

    #[test]
    fn old_blockdef_has_no_parts() {
        let b: BlockDef = serde_json::from_str(
            r#"{"id":"a:b","item":"a:b","model":null,"rotor_model":null,"senses_fluid":false}"#,
        )
        .unwrap();
        assert!(b.parts.is_empty());
    }

    #[test]
    fn items_event_roundtrip() {
        let ev: Event = serde_json::from_str(
            r#"{"type":"items","pos":{"world":"w","x":0,"y":0,"z":0},"id":2,"items":[{"entity":"u","id":"minecraft:iron_ingot","count":3,"x":0.5,"y":1.0,"z":0.5,"on_ground":true}]}"#,
        )
        .unwrap();
        let item = ItemEntityRef {
            entity: "u".into(),
            id: "minecraft:iron_ingot".into(),
            count: 3,
            x: 0.5,
            y: 1.0,
            z: 0.5,
            on_ground: true,
            components: None,
        };
        assert_eq!(ev, Event::Items { pos: Pos::new("w", 0, 0, 0), id: 2, items: vec![item] });
    }

    #[test]
    fn value_board_roundtrip() {
        let b: BlockDef = serde_json::from_str(
            r#"{"id":"a:b","item":"a:b","model":null,"rotor_model":null,"senses_fluid":false,
                "value":{"label":"Velocidad","rows":["L","R"],"max":256,"milestone":32}}"#,
        )
        .unwrap();
        assert_eq!(b.value.as_ref().map(|v| v.max), Some(256));
        let ev: Event = serde_json::from_str(
            r#"{"type":"value","pos":{"world":"w","x":0,"y":0,"z":0},"player":"P","row":1,"value":64}"#,
        )
        .unwrap();
        assert_eq!(ev, Event::Value { pos: Pos::new("w", 0, 0, 0), player: "P".into(), row: 1, value: 64 });
        let c = Cmd::SetShafts {
            pos: Pos::new("w", 0, 0, 0),
            model: "m".into(),
            shafts: vec![Shaft { face: Face::East, rpm: 16.0 }],
        };
        assert_eq!(serde_json::to_value(c).unwrap()["shafts"][0]["face"], "east");
    }

    #[test]
    fn cook_kind_is_lowercase() {
        let c = Cmd::Cook { pos: Pos::new("w", 0, 0, 0), entity: "u".into(), kind: CookKind::Blasting };
        assert_eq!(serde_json::to_value(c).unwrap()["kind"], "blasting");
    }

    #[test]
    fn logistics_commands_roundtrip() {
        let p = || Pos::new("w", 1, 2, 3);
        let stack = || ItemStackRef::new("minecraft:iron_ingot", 4);
        let cmds = vec![
            Cmd::SetBlocks {
                pos: p(),
                id: 7,
                blocks: vec![
                    NewBlock { pos: p().offset(1, 0, 0), block: "create:belt".into(), data: "{}".into() },
                    NewBlock { pos: p().offset(2, 0, 0), block: "minecraft:air".into(), data: String::new() },
                ],
            },
            Cmd::SetModels {
                pos: p(),
                models: vec!["create:block/belt/start".into()],
                rotor: Some("create:block/belt_pulley".into()),
                model_facing: Some(Face::West),
                facing: Face::East,
                frames: 16,
                frame_rate: -0.03,
                rotation: None,
                offsets: Vec::new(),
            },
            Cmd::SetTransported {
                pos: p(),
                items: vec![Transported { id: "minecraft:iron_ingot".into(), count: 4, pos: 0.5, side: 0.0 }],
                origin: [0.5, 0.8125, 0.5],
                step: [1.0, 0.0, 0.0],
                speed: 0.1,
                len: 3.0,
            },
            Cmd::PullFrom { pos: p(), id: 8, from: p().offset(0, 1, 0), face: Face::Down, max: 64, filter: None },
            Cmd::PushInto { pos: p(), id: 9, into: p().offset(0, -1, 0), face: Face::Up, item: stack() },
            Cmd::CookItem { pos: p(), id: 10, kind: CookKind::Smoking, item: stack() },
        ];
        for c in cmds {
            let s = serde_json::to_string(&c).unwrap();
            assert_eq!(serde_json::from_str::<Cmd>(&s).unwrap(), c, "{s}");
        }
        let events = vec![
            Event::BlocksSet { pos: p(), id: 7, ok: true },
            Event::Pulled { pos: p(), id: 8, item: Some(stack()) },
            Event::Pushed { pos: p(), id: 9, left: 1, container: true },
            Event::Cooked { pos: p(), id: 10, item: None },
            Event::Placed { pos: p(), block: "create:andesite_funnel".into(), face: Face::Up, player: "P".into(), sneaking: true, look: Some(Face::North) },
        ];
        for e in events {
            let s = serde_json::to_string(&e).unwrap();
            assert_eq!(serde_json::from_str::<Event>(&s).unwrap(), e, "{s}");
        }
        let c = Cmd::SetBlocks { pos: p(), id: 1, blocks: vec![] };
        assert_eq!(serde_json::to_value(c).unwrap()["type"], "set_blocks");
    }

    #[test]
    fn models_rotation_offsets_and_bodies_roundtrip() {
        let w = || Pos::new("w", 1, 2, 3);
        let cmds = vec![
            Cmd::SetModels {
                pos: w(),
                models: vec!["a".into(), "b".into()],
                rotor: None,
                model_facing: None,
                facing: Face::Up,
                frames: 0,
                frame_rate: 0.0,
                rotation: Some([90.0, 270.0]),
                offsets: vec![[0.0, -16.0, 0.0], [0.0, -24.0, 0.0]],
            },
            Cmd::DrainBody { pos: w(), id: 3, at: Pos::new("w", 1, -5, 3), range: 128, threshold: 10000 },
            Cmd::FillBody { pos: w(), id: 4, at: Pos::new("w", 1, -5, 3), fluid: "minecraft:water".into(), range: 128 },
        ];
        for c in cmds {
            let s = serde_json::to_string(&c).unwrap();
            assert_eq!(serde_json::from_str::<Cmd>(&s).unwrap(), c, "{s}");
        }
        // Sin los campos nuevos, `set_models` de antes sigue leyéndose y no los manda.
        let old = r#"{"type":"set_models","pos":{"world":"w","x":1,"y":2,"z":3},"models":[],"rotor":null,"model_facing":null,"facing":"up"}"#;
        let Cmd::SetModels { rotation, offsets, .. } = serde_json::from_str::<Cmd>(old).unwrap() else { panic!() };
        assert!(rotation.is_none() && offsets.is_empty());
        let p: PartDef = serde_json::from_str(r#"{"model":"m","spins":false,"hinge":[8,8,8],"hinge_axis":"y"}"#).unwrap();
        assert_eq!(p.hinge_axis, Some(Axis::Y));
        let half: PartDef = serde_json::from_str(r#"{"model":"m","spins":false,"scale":0.5}"#).unwrap();
        assert_eq!((half.scale, p.scale), (Some(0.5), None));
        let q: PartDef = serde_json::from_str(r#"{"model":"m","spins":false}"#).unwrap();
        assert_eq!(q.hinge_axis, None);
    }

    #[test]
    fn world_fluid_roundtrip() {
        let w = || Pos::new("w", 1, 2, 3);
        let cmds = vec![
            Cmd::DrainWorld { pos: w(), id: 7, at: Pos::new("w", 2, 2, 3) },
            Cmd::FillWorld { pos: w(), id: 8, at: Pos::new("w", 2, 2, 3), fluid: "minecraft:water".into() },
        ];
        for c in cmds {
            let s = serde_json::to_string(&c).unwrap();
            assert_eq!(serde_json::from_str::<Cmd>(&s).unwrap(), c, "{s}");
        }
        let evs = vec![
            Event::WorldDrained { pos: w(), id: 7, fluid: Some("minecraft:lava".into()), amount: 1000 },
            Event::WorldDrained { pos: w(), id: 7, fluid: None, amount: 0 },
            Event::WorldFilled { pos: w(), id: 8, ok: true },
        ];
        for e in evs {
            let s = serde_json::to_string(&e).unwrap();
            assert_eq!(serde_json::from_str::<Event>(&s).unwrap(), e, "{s}");
        }
        // El host manda `world_drained` sin `fluid` ni `amount` cuando no saca nada.
        let none = r#"{"type":"world_drained","pos":{"world":"w","x":1,"y":2,"z":3},"id":9}"#;
        assert_eq!(serde_json::from_str::<Event>(none).unwrap(), Event::WorldDrained { pos: w(), id: 9, fluid: None, amount: 0 });
    }

    #[test]
    fn part_track_roundtrip() {
        let c = Cmd::SetPart { pos: Pos::new("w", 0, 0, 0), part: 0, offset: 0.0, angle: 0.0, track: vec![0.0, -2.5, -19.0, 0.0], model: None, angle_track: Vec::new() };
        let s = serde_json::to_string(&c).unwrap();
        assert_eq!(serde_json::from_str::<Cmd>(&s).unwrap(), c, "{s}");
        // Sin pista: el JSON de antes sigue sirviendo y no se manda "track".
        let old = r#"{"type":"set_part","pos":{"world":"w","x":0,"y":0,"z":0},"part":1,"offset":-3.0}"#;
        let Cmd::SetPart { track, .. } = serde_json::from_str::<Cmd>(old).unwrap() else { panic!() };
        assert!(track.is_empty());
        let plain = Cmd::SetPart { pos: Pos::new("w", 0, 0, 0), part: 1, offset: -3.0, angle: 0.0, track: Vec::new(), model: None, angle_track: Vec::new() };
        assert!(!serde_json::to_string(&plain).unwrap().contains("track"));
    }

    #[test]
    fn fluids_roundtrip() {
        let cmds = vec![
            Cmd::SetFluidLevel {
                pos: Pos::new("w", 0, 0, 0),
                fluid: Some("minecraft:water".into()),
                amount: 4000,
                capacity: 8000,
                area: [1.0, 0.0, 1.0, 15.0, 16.0, 15.0],
            },
            Cmd::GiveItem { player: "P".into(), id: "minecraft:bucket".into(), count: 1, components: None },
        ];
        for c in cmds {
            let s = serde_json::to_string(&c).unwrap();
            assert_eq!(serde_json::from_str::<Cmd>(&s).unwrap(), c, "{s}");
        }
    }

    #[test]
    fn components_roundtrip() {
        let mut s = ItemStackRef::new("minecraft:diamond_sword", 1);
        assert_eq!(s.components, None);
        s.components = Some(r#"{"minecraft:damage":3}"#.into());
        let j = serde_json::to_string(&s).unwrap();
        assert_eq!(serde_json::from_str::<ItemStackRef>(&j).unwrap(), s, "{j}");
        let old: ItemStackRef = serde_json::from_str(r#"{"id":"minecraft:stone","count":2}"#).unwrap();
        assert_eq!(old, ItemStackRef::new("minecraft:stone", 2));
        assert!(!s.stacks_with(&ItemStackRef::new("minecraft:diamond_sword", 1)));
        assert!(old.stacks_with(&ItemStackRef::new("minecraft:stone", 5)));
        let e: ItemEntityRef = serde_json::from_str(
            r#"{"entity":"u","id":"minecraft:stone","count":1,"x":0,"y":0,"z":0,"on_ground":true}"#,
        )
        .unwrap();
        assert_eq!(e.components, None);
        let c = Cmd::DropItem { pos: Pos::new("w", 0, 0, 0), item: "minecraft:stone".into(), count: 1, components: Some("{}".into()) };
        let j = serde_json::to_string(&c).unwrap();
        assert_eq!(serde_json::from_str::<Cmd>(&j).unwrap(), c, "{j}");
    }

    #[test]
    fn arm_roundtrip() {
        let p = Pos::new("w", 0, 0, 0);
        let ev = Event::Select { pos: p.clone(), player: "Steve".into(), block: "create:depot".into(), face: Face::Up };
        let j = serde_json::to_string(&ev).unwrap();
        assert_eq!(serde_json::from_str::<Event>(&j).unwrap(), ev, "{j}");
        let c = Cmd::Highlight {
            player: "Steve".into(),
            item: "create:mechanical_arm".into(),
            boxes: vec![HighlightBox { pos: p.clone(), color: 0xFF7F_CDE0 }],
        };
        let j = serde_json::to_string(&c).unwrap();
        assert_eq!(serde_json::from_str::<Cmd>(&j).unwrap(), c, "{j}");
        let c = Cmd::SetPart { pos: p, part: 1, offset: 0.0, angle: 0.0, track: vec![], model: None, angle_track: vec![0.0, 45.0] };
        let j = serde_json::to_string(&c).unwrap();
        assert_eq!(serde_json::from_str::<Cmd>(&j).unwrap(), c, "{j}");
        let old: ItemDef = serde_json::from_str(r#"{"id":"m:a","name":"A","model":"m:item/a"}"#).unwrap();
        assert!(old.selects.is_empty());
        let part: PartDef = serde_json::from_str(r#"{"model":"m","spins":false,"parent":0}"#).unwrap();
        assert_eq!(part.parent, Some(0));
        let plain: Cmd = serde_json::from_str(r#"{"type":"set_part","pos":{"world":"w","x":0,"y":0,"z":0},"part":0,"offset":0.0}"#).unwrap();
        assert!(matches!(plain, Cmd::SetPart { angle_track, .. } if angle_track.is_empty()));
    }

    #[test]
    fn deployer_roundtrip() {
        let p = Pos::new("w", 0, 0, 0);
        let item = Some(ItemStackRef::new("minecraft:stone", 1));
        let cmds = vec![
            Cmd::DeployCheck { pos: p.clone(), id: 1, at: Pos::new("w", 0, 0, 2), face: Face::South, item: item.clone(), owner: "Steve".into(), from: [0.5, 0.5, 2.0], to: [0.5, 0.5, 3.0], yaw: 0.0, pitch: 0.0 },
            Cmd::Deploy {
                pos: p.clone(),
                id: 2,
                at: Pos::new("w", 0, 0, 2),
                face: Face::South,
                item: item.clone(),
                punch: true,
                reach: 1.25,
                owner: String::new(),
                from: [0.5, 0.5, 2.015625],
                to: [0.5, 0.5, 2.984375],
                yaw: 180.0,
                pitch: -90.0,
            },
            Cmd::SetPart { pos: p.clone(), part: 2, offset: 0.0, angle: 0.0, track: vec![], model: Some("minecraft:stone".into()), angle_track: Vec::new() },
        ];
        for c in cmds {
            let j = serde_json::to_string(&c).unwrap();
            assert_eq!(serde_json::from_str::<Cmd>(&j).unwrap(), c, "{j}");
        }
        let evs = vec![
            Event::DeployChecked { pos: p.clone(), id: 1, ok: true, reach: 1.25 },
            Event::Deployed { pos: p, id: 2, held: None, extra: vec![ItemStackRef::new("minecraft:dirt", 1)] },
        ];
        for e in evs {
            let j = serde_json::to_string(&e).unwrap();
            assert_eq!(serde_json::from_str::<Event>(&j).unwrap(), e, "{j}");
        }
    }

    #[test]
    fn item_glue_durability_default() {
        let old: ItemDef = serde_json::from_str(r#"{"id":"m:w","name":"W","model":"m:item/w"}"#).unwrap();
        assert!(!old.glue);
        assert_eq!(old.durability, 0);
        assert!(!serde_json::to_string(&old).unwrap().contains("glue"));
        let g: ItemDef = serde_json::from_str(r#"{"id":"m:g","name":"G","model":"m:item/g","glue":true,"durability":99}"#).unwrap();
        assert!(g.glue);
        assert_eq!(g.durability, 99);
    }

    #[test]
    fn tools_roundtrip() {
        let item = ItemDef { id: "m:g".into(), name: "G".into(), model: "m:item/g".into(), head: true, tool: false, selects: Vec::new(), glue: false, durability: 0 };
        let s = serde_json::to_string(&item).unwrap();
        assert_eq!(serde_json::from_str::<ItemDef>(&s).unwrap(), item, "{s}");
        let old: ItemDef = serde_json::from_str(r#"{"id":"m:w","name":"W","model":"m:item/w"}"#).unwrap();
        assert!(!old.head && !old.tool);
        let ev = Event::Interact {
            pos: Pos::new("w", 0, 0, 0),
            player: "P".into(),
            sneaking: true,
            held: None,
            face: Some(Face::Up),
            hit: Some([0.5, 1.0, 0.25]),
        };
        let s = serde_json::to_string(&ev).unwrap();
        assert_eq!(serde_json::from_str::<Event>(&s).unwrap(), ev, "{s}");
        let old: Event = serde_json::from_str(
            r#"{"type":"interact","pos":{"world":"w","x":0,"y":0,"z":0},"player":"p","sneaking":false,"held":null}"#,
        )
        .unwrap();
        assert!(matches!(old, Event::Interact { face: None, hit: None, .. }), "{old:?}");
        let c = Cmd::SetInfo { pos: Pos::new("w", 0, 0, 0), lines: vec!["a".into()] };
        let s = serde_json::to_string(&c).unwrap();
        assert_eq!(serde_json::from_str::<Cmd>(&s).unwrap(), c, "{s}");
    }

    #[test]
    fn dials_roundtrip() {
        let c = Cmd::SetDials {
            pos: Pos::new("w", 0, 0, 0),
            head: "create:block/gauge/speedometer/head".into(),
            dial: "create:block/gauge/dial".into(),
            faces: vec![Face::North, Face::South],
            value: 0.45,
        };
        let s = serde_json::to_string(&c).unwrap();
        assert_eq!(serde_json::from_str::<Cmd>(&s).unwrap(), c, "{s}");
    }

    #[test]
    fn flaps_roundtrip() {
        let cmds = vec![
            Cmd::SetFlaps {
                pos: Pos::new("w", 0, 0, 0),
                model: "create:block/belt_tunnel/flap".into(),
                pivot: [0.0, 10.0, 1.0],
                z_offset: 0.0,
                faces: vec![Face::East, Face::West],
            },
            Cmd::Flap { pos: Pos::new("w", 0, 0, 0), face: Face::East, inward: true },
        ];
        for c in cmds {
            let s = serde_json::to_string(&c).unwrap();
            assert_eq!(serde_json::from_str::<Cmd>(&s).unwrap(), c, "{s}");
        }
    }

    #[test]
    fn pull_from_filter_roundtrip() {
        let c = Cmd::PullFrom {
            pos: Pos::new("w", 0, 0, 0),
            id: 1,
            from: Pos::new("w", 0, 1, 0),
            face: Face::Down,
            max: 8,
            filter: Some("x".into()),
        };
        let s = serde_json::to_string(&c).unwrap();
        assert_eq!(serde_json::from_str::<Cmd>(&s).unwrap(), c);
        let old: Cmd = serde_json::from_str(
            r#"{"type":"pull_from","pos":{"world":"w","x":0,"y":0,"z":0},"id":1,"from":{"world":"w","x":0,"y":1,"z":0},"face":"down","max":8}"#,
        )
        .unwrap();
        assert!(matches!(old, Cmd::PullFrom { filter: None, .. }));
    }

    #[test]
    fn placed_without_sneaking_defaults_false() {
        let ev: Event = serde_json::from_str(&format!(
            r#"{{"type":"placed","pos":{POS},"block":"create:shaft","face":"up","player":""}}"#
        ))
        .unwrap();
        assert!(matches!(ev, Event::Placed { sneaking: false, .. }), "{ev:?}");
    }

    #[test]
    fn contraption_commands_roundtrip() {
        let pos = || Pos::new("w", 0, 0, 0);
        let full = Cmd::Assemble {
            pos: pos(),
            kind: ControllerKind::StickyPiston,
            block: "create:sticky_mechanical_piston".into(),
            id: 7,
            origin: pos(),
            dir: Face::East,
            start: Some(pos().offset(1, 0, 0)),
            line: Some(PistonLine { dir: Face::East, len: 16, immovable: LineStop::Fail }),
            motion: Some(Face::West),
            always: vec![AlwaysBlock { pos: pos(), block: "create:mechanical_piston_head".into(), facing: Face::East, lift: false }],
            busy: vec![],
        };
        let v = serde_json::to_value(&full).unwrap();
        assert_eq!(v["type"], "assemble");
        assert_eq!(v["kind"], "sticky_piston");
        assert_eq!(v["line"]["immovable"], "fail");
        assert_eq!(v["motion"], "west");
        assert_eq!(serde_json::from_value::<Cmd>(v).unwrap(), full);
        let bare = Cmd::Assemble {
            pos: pos(),
            kind: ControllerKind::Bearing,
            block: "create:mechanical_bearing".into(),
            id: 1,
            origin: pos(),
            dir: Face::Up,
            start: None,
            line: None,
            motion: None,
            always: vec![],
            busy: vec![],
        };
        let v = serde_json::to_value(&bare).unwrap();
        assert_eq!(v["kind"], "bearing");
        // Sin `motion` en el JSON (mensajes viejos) sigue valiendo: no se manda y se lee como `None`.
        assert!(v.get("motion").is_none());
        assert_eq!(serde_json::from_value::<Cmd>(v).unwrap(), bare);
        let set = Cmd::SetContraption { pos: pos(), offset: 0.5, angle: 90.0, axis: Axis::Y, track: vec![0.25, 0.5], angle_track: vec![1.0] };
        let v = serde_json::to_value(&set).unwrap();
        assert_eq!(v["type"], "set_contraption");
        assert_eq!(serde_json::from_value::<Cmd>(v).unwrap(), set);
        let dis = Cmd::Disassemble { pos: pos(), id: 3, shift: -1, quarter_turns: 2, axis: Axis::Z };
        let v = serde_json::to_value(&dis).unwrap();
        assert_eq!(v["type"], "disassemble");
        assert_eq!(serde_json::from_value::<Cmd>(v).unwrap(), dis);
    }

    #[test]
    fn contraption_events_roundtrip() {
        let ev: Event = serde_json::from_str(&format!(
            r#"{{"type":"assembled","pos":{POS},"id":4,"ok":false,"blocks":0,"reason":"{}"}}"#,
            reason::WAIT
        ))
        .unwrap();
        let pos = Pos::new("world", 1, 2, 3);
        assert_eq!(
            ev,
            Event::Assembled { pos: pos.clone(), id: 4, ok: false, blocks: 0, reason: Some("esperando".into()), sails: 0, elevator: None }
        );
        let ev: Event = serde_json::from_str(&format!(r#"{{"type":"collided","pos":{POS}}}"#)).unwrap();
        assert_eq!(ev, Event::Collided { pos: pos.clone() });
        let ev: Event = serde_json::from_str(&format!(
            r#"{{"type":"disassembled","pos":{POS},"id":0,"placed":5,"dropped":1,"reason":null}}"#
        ))
        .unwrap();
        assert_eq!(ev, Event::Disassembled { pos, id: 0, placed: 5, dropped: 1, reason: None });
    }

    #[test]
    fn contraption_rules_in_registration() {
        struct Rules;
        impl Mod for Rules {
            fn metadata() -> Metadata {
                Metadata { id: "r".into(), name: "R".into(), version: "0".into(), authors: vec![] }
            }
            fn new() -> Self {
                Rules
            }
            fn on_load(&mut self, ctx: &mut ModContext) {
                assert!(ctx.contraption_rules().is_none());
                ctx.set_contraption_rules(ContraptionRules {
                    immovable: vec!["minecraft:bedrock".into()],
                    fragile: vec!["#minecraft:flowers".into()],
                    max_blocks: 979,
                    max_poles: 64,
                    max_line: 16,
                    hanging: vec![],
                    sails: vec![],
                    side_attached: vec![],
                    min_sails: 0,
                    contacts: vec![],
                    actors: Default::default(),
                });
            }
            fn on_step(&mut self, _: u64, _: Vec<Event>, _: &mut Vec<Cmd>) {}
        }
        let mut ctx = ModContext::new(None);
        Rules.on_load(&mut ctx);
        let v = serde_json::to_value(&ctx.reg).unwrap();
        assert_eq!(v["contraption"]["max_blocks"], 979);
        assert_eq!(v["contraption"]["fragile"][0], "#minecraft:flowers");
        let none = serde_json::to_value(wire::Registration::default()).unwrap();
        assert!(none["contraption"].is_null());
    }

    #[test]
    fn stalled_event_json() {
        let ev: Event = serde_json::from_str(&format!(
            r#"{{"type":"stalled","pos":{POS},"stalled":true,"offset":1.5,"angle":90.0}}"#
        ))
        .unwrap();
        let want = Event::Stalled { pos: Pos::new("world", 1, 2, 3), stalled: true, offset: 1.5, angle: 90.0 };
        assert_eq!(ev, want);
        assert_eq!(serde_json::from_value::<Event>(serde_json::to_value(&want).unwrap()).unwrap(), want);
    }

    #[test]
    fn rules_actors_default() {
        let base = r#""immovable":[],"fragile":[],"max_blocks":1,"max_poles":1,"max_line":1"#;
        let r: ContraptionRules = serde_json::from_str(&format!("{{{base}}}")).unwrap();
        assert!(r.actors.is_empty());
        let r: ContraptionRules =
            serde_json::from_str(&format!(r#"{{{base},"actors":{{"create:mechanical_drill":"drill"}}}}"#)).unwrap();
        assert_eq!(r.actors.get("create:mechanical_drill").map(String::as_str), Some("drill"));
    }

    #[test]
    fn add_data_and_text_reach_packs() {
        let mut ctx = ModContext::new(None);
        ctx.add_data("data/t/damage_type/x.json", r#"{"message_id":"t.x"}"#);
        ctx.add_text("t", "death.attack.t.x", "%1$s murió");
        assert_eq!(ctx.registered_data()["data/t/damage_type/x.json"], r#"{"message_id":"t.x"}"#);
        assert_eq!(ctx.registered_texts()["t"]["death.attack.t.x"], "%1$s murió");
        let mut reg = ctx.reg;
        reg.generate("t");
        assert_eq!(reg.data["data/t/damage_type/x.json"], r#"{"message_id":"t.x"}"#);
        for code in ["es_es", "en_us"] {
            let lang: serde_json::Value = serde_json::from_str(&reg.generated[&format!("assets/t/lang/{code}.json")]).unwrap();
            assert_eq!(lang["death.attack.t.x"], "%1$s murió");
        }
        // Los textos no viajan en el registro: ya están en el idioma generado.
        assert!(serde_json::to_value(&reg).unwrap().get("texts").is_none());
    }

    #[test]
    fn stage2_messages_roundtrip() {
        let pos = || Pos::new("w", 0, 0, 0);
        let moved = Moved { center: pos(), axis: Axis::Y, quarter_turns: 1, dir: Face::East, shift: 2, deployer: None };
        let set = Cmd::SetData { pos: pos(), data: "{}".into(), host_info: Some(HostInfo { group: vec![pos(), pos().offset(1, 0, 0)], chassis: None, deployer: None }) };
        let v = serde_json::to_value(&set).unwrap();
        assert_eq!(v["host_info"]["group"][1]["x"], 1);
        assert_eq!(serde_json::from_value::<Cmd>(v).unwrap(), set);
        let loaded = Event::Loaded {
            pos: pos(),
            block: "create:shaft".into(),
            data: Some("{}".into()),
            moved: Some(moved.clone()),
            structure: Some(StructureInfo { version: 3, offset: 1.5, angle: 90.0, blocks: 12 }),
        };
        let v = serde_json::to_value(&loaded).unwrap();
        assert_eq!(v["moved"]["quarter_turns"], 1);
        assert_eq!(v["moved"]["dir"], "east");
        assert_eq!(v["structure"]["blocks"], 12);
        assert_eq!(serde_json::from_value::<Event>(v).unwrap(), loaded);
        let broken = Event::Broken { pos: pos(), data: Some("{\"a\":1}".into()), deployer: None };
        assert_eq!(serde_json::from_value::<Event>(serde_json::to_value(&broken).unwrap()).unwrap(), broken);
        let assemble = Cmd::Assemble {
            pos: pos(),
            kind: ControllerKind::Bearing,
            block: "create:mechanical_bearing".into(),
            id: 1,
            origin: pos(),
            dir: Face::Up,
            start: None,
            line: None,
            motion: None,
            always: vec![],
            busy: vec![pos().offset(0, 1, 0)],
        };
        let v = serde_json::to_value(&assemble).unwrap();
        assert_eq!(v["busy"][0]["y"], 1);
        assert_eq!(serde_json::from_value::<Cmd>(v).unwrap(), assemble);
        // Vacíos: no se escriben.
        let bare = Cmd::SetData { pos: pos(), data: "{}".into(), host_info: None };
        assert!(serde_json::to_value(&bare).unwrap().get("host_info").is_none());
        let bare = Event::Loaded { pos: pos(), block: "create:shaft".into(), data: None, moved: None, structure: None };
        let v = serde_json::to_value(&bare).unwrap();
        assert!(v.get("moved").is_none() && v.get("structure").is_none(), "{v}");
        let v = serde_json::to_value(Event::Broken { pos: pos(), data: None, deployer: None }).unwrap();
        assert!(v.get("data").is_none(), "{v}");
        let v = serde_json::to_value(Cmd::Assemble {
            pos: pos(),
            kind: ControllerKind::Bearing,
            block: "b".into(),
            id: 1,
            origin: pos(),
            dir: Face::Up,
            start: None,
            line: None,
            motion: None,
            always: vec![],
            busy: vec![],
        })
        .unwrap();
        assert!(v.get("busy").is_none(), "{v}");
    }

    #[test]
    fn deployer_info_roundtrip() {
        let pos = || Pos::new("world", 1, 2, 3);
        let info = DeployerInfo {
            punch: true,
            owner: "Steve".into(),
            filter: Some("minecraft:stone".into()),
            held: Some(ItemStackRef { id: "minecraft:cobblestone".into(), count: 3, components: Some("{}".into()) }),
            parts: vec!["a".into(), "b".into(), "c".into()],
        };
        let set = Cmd::SetData {
            pos: pos(),
            data: "{}".into(),
            host_info: Some(HostInfo { group: vec![], chassis: None, deployer: Some(info.clone()) }),
        };
        let v = serde_json::to_value(&set).unwrap();
        assert_eq!(v["host_info"]["deployer"]["held"]["count"], 3);
        assert_eq!(v["host_info"]["deployer"]["parts"][1], "b");
        assert_eq!(serde_json::from_value::<Cmd>(v).unwrap(), set);
        let moved = |deployer| Moved { center: pos(), axis: Axis::Y, quarter_turns: 1, dir: Face::East, shift: 2, deployer };
        let loaded = |m| Event::Loaded { pos: pos(), block: "create:deployer".into(), data: None, moved: Some(m), structure: None };
        let broken = |deployer| Event::Broken { pos: pos(), data: None, deployer };
        for ev in [loaded(moved(Some(info.clone()))), broken(Some(info))] {
            assert_eq!(serde_json::from_value::<Event>(serde_json::to_value(&ev).unwrap()).unwrap(), ev);
        }
        // Sin él no se escribe, y lo viejo (sin la clave) se lee.
        let v = serde_json::to_value(HostInfo { group: vec![], chassis: None, deployer: None }).unwrap();
        assert!(v.get("deployer").is_none(), "{v}");
        let v = serde_json::to_value(loaded(moved(None))).unwrap();
        assert!(v["moved"].get("deployer").is_none(), "{v}");
        assert_eq!(serde_json::from_value::<Event>(v).unwrap(), loaded(moved(None)));
        let v = serde_json::to_value(broken(None)).unwrap();
        assert!(v.get("deployer").is_none(), "{v}");
        assert_eq!(serde_json::from_value::<Event>(v).unwrap(), broken(None));
    }

    #[test]
    fn stage2_old_messages_parse() {
        let ev: Event =
            serde_json::from_str(&format!(r#"{{"type":"loaded","pos":{POS},"block":"create:shaft","data":null}}"#)).unwrap();
        let pos = Pos::new("world", 1, 2, 3);
        assert_eq!(ev, Event::Loaded { pos: pos.clone(), block: "create:shaft".into(), data: None, moved: None, structure: None });
        let ev: Event = serde_json::from_str(&format!(r#"{{"type":"broken","pos":{POS}}}"#)).unwrap();
        assert_eq!(ev, Event::Broken { pos, data: None, deployer: None });
        let r: ContraptionRules =
            serde_json::from_str(r#"{"immovable":[],"fragile":[],"max_blocks":979,"max_poles":64,"max_line":16}"#).unwrap();
        assert!(r.hanging.is_empty());
    }

    #[test]
    fn stage3_messages_roundtrip() {
        let pos = || Pos::new("w", 0, 0, 0);
        let ev = Event::Assembled { pos: pos(), id: 2, ok: true, blocks: 30, reason: None, sails: 16, elevator: None };
        let v = serde_json::to_value(&ev).unwrap();
        assert_eq!(v["sails"], 16);
        assert_eq!(serde_json::from_value::<Event>(v).unwrap(), ev);
        assert_eq!(serde_json::to_value(ControllerKind::Windmill).unwrap(), "windmill");
        let chassis = ChassisInfo { kind: ChassisKind::Secondary, axis: Axis::Y, range: 8, sticky: vec![Face::Up] };
        let set = Cmd::SetData { pos: pos(), data: "{}".into(), host_info: Some(HostInfo { group: vec![], chassis: Some(chassis), deployer: None }) };
        let v = serde_json::to_value(&set).unwrap();
        assert_eq!(v["host_info"]["chassis"]["kind"], "secondary");
        assert_eq!(v["host_info"]["chassis"]["sticky"][0], "up");
        assert_eq!(serde_json::from_value::<Cmd>(v).unwrap(), set);
        // Sin chasis, el host_info de la etapa 2 queda igual.
        let v = serde_json::to_value(HostInfo { group: vec![pos()], chassis: None, deployer: None }).unwrap();
        assert!(v.get("chassis").is_none(), "{v}");
        let r = ContraptionRules {
            immovable: vec![],
            fragile: vec![],
            max_blocks: 979,
            max_poles: 64,
            max_line: 16,
            hanging: vec![],
            sails: vec!["#minecraft:wool".into()],
            side_attached: vec!["create:white_sail".into()],
            min_sails: 8,
            contacts: vec![],
            actors: Default::default(),
        };
        let v = serde_json::to_value(&r).unwrap();
        assert_eq!(v["min_sails"], 8);
        assert_eq!(v["side_attached"][0], "create:white_sail");
        assert_eq!(serde_json::from_value::<ContraptionRules>(v).unwrap(), r);
    }

    #[test]
    fn rope_pulley_kind() {
        assert_eq!(serde_json::to_value(ControllerKind::RopePulley).unwrap(), "rope_pulley");
        assert_eq!(serde_json::from_str::<ControllerKind>(r#""rope_pulley""#).unwrap(), ControllerKind::RopePulley);
    }

    #[test]
    fn elevator_pulley_kind() {
        assert_eq!(serde_json::to_value(ControllerKind::ElevatorPulley).unwrap(), "elevator_pulley");
        assert_eq!(serde_json::from_str::<ControllerKind>(r#""elevator_pulley""#).unwrap(), ControllerKind::ElevatorPulley);
    }

    #[test]
    fn assembled_elevator_info() {
        let ev: Event = serde_json::from_str(&format!(
            r#"{{"type":"assembled","pos":{POS},"id":3,"ok":true,"blocks":4,"reason":null,
                "elevator":{{"offset":2,"contact":{POS},"facing":"east"}}}}"#
        ))
        .unwrap();
        let Event::Assembled { elevator: Some(e), .. } = &ev else { panic!("{ev:?}") };
        assert_eq!((e.offset, e.facing), (2, Face::East));
        assert_eq!(serde_json::from_value::<Event>(serde_json::to_value(&ev).unwrap()).unwrap(), ev);
        // Sin el campo (los demás controladores): None, y no se manda.
        let old: Event = serde_json::from_str(&format!(
            r#"{{"type":"assembled","pos":{POS},"id":1,"ok":true,"blocks":3,"reason":null}}"#
        ))
        .unwrap();
        assert!(matches!(old, Event::Assembled { elevator: None, .. }), "{old:?}");
        assert!(serde_json::to_value(&old).unwrap().get("elevator").is_none());
        assert_eq!((reason::NO_CONTACTS, reason::TOO_MANY_CONTACTS), ("sin contactos", "demasiados contactos"));
    }

    #[test]
    fn rules_contacts_default() {
        let r: ContraptionRules =
            serde_json::from_str(r#"{"immovable":[],"fragile":[],"max_blocks":979,"max_poles":64,"max_line":16}"#).unwrap();
        assert!(r.contacts.is_empty());
        let r: ContraptionRules = serde_json::from_str(
            r#"{"immovable":[],"fragile":[],"max_blocks":979,"max_poles":64,"max_line":16,"contacts":["create:redstone_contact"]}"#,
        )
        .unwrap();
        assert_eq!(r.contacts, ["create:redstone_contact"]);
    }

    #[test]
    fn stage3_old_messages_parse() {
        let ev: Event = serde_json::from_str(&format!(
            r#"{{"type":"assembled","pos":{POS},"id":1,"ok":true,"blocks":3,"reason":null}}"#
        ))
        .unwrap();
        assert!(matches!(ev, Event::Assembled { sails: 0, .. }), "{ev:?}");
        let h: HostInfo = serde_json::from_str("{}").unwrap();
        assert!(h.group.is_empty() && h.chassis.is_none());
        let r: ContraptionRules =
            serde_json::from_str(r#"{"immovable":[],"fragile":[],"max_blocks":979,"max_poles":64,"max_line":16}"#).unwrap();
        assert!(r.sails.is_empty() && r.side_attached.is_empty() && r.min_sails == 0);
    }

    #[test]
    fn api_version_is_1() {
        assert_eq!(DRAKES_MOD_API_VERSION, 1);
    }

    #[test]
    fn metadata_is_json() {
        let s = unsafe { CStr::from_ptr(drakes_mod_metadata()) }.to_str().unwrap();
        let v: serde_json::Value = serde_json::from_str(s).unwrap();
        assert_eq!(v["id"], "test");
    }

    #[test]
    fn load_returns_registrations() {
        let v = take(drakes_mod_load(None));
        assert_eq!(v["ok"]["blocks"][0]["id"], "test:block");
        let b64 = v["ok"]["assets"]["assets/test/models/item/block.json"].as_str().unwrap();
        use base64::Engine;
        let bytes = base64::engine::general_purpose::STANDARD.decode(b64).unwrap();
        assert_eq!(bytes, b"{\"parent\":\"x\"}");
        // Los archivos generados viajan como texto JSON.
        assert!(v["ok"]["generated"]["assets/test/blockstates/block.json"].as_str().unwrap().contains("facing=up"));
        assert!(v["ok"]["generated"]["assets/drakes_rust_loader/models/block/empty.json"].is_string());
        assert!(v["ok"]["data"]["data/test/loot_table/blocks/block.json"].is_string());
    }

    #[test]
    fn step_roundtrip() {
        let input = format!(
            r#"{{"tick":5,"events":[{{"type":"placed","pos":{POS},"block":"test:block","face":"up","player":"Steve"}}]}}"#
        );
        let v = step(&input);
        assert_eq!(v["ok"][0]["type"], "action_bar");
        assert_eq!(v["ok"][0]["player"], "Steve");
    }

    #[test]
    fn panic_becomes_error() {
        let input = format!(
            r#"{{"tick":1,"events":[{{"type":"interact","pos":{POS},"player":"Steve","sneaking":false,"held":null}}]}}"#
        );
        let v = step(&input);
        assert!(v["error"].as_str().unwrap().contains("boom en interact"), "{v}");
    }

    #[test]
    fn bad_json_is_error() {
        let v = step("{");
        assert!(v["error"].is_string(), "{v}");
    }
}
