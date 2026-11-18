//! SDK de mods Rust para DrakesPurpur.
//!
//! Un mod implementa [`Mod`] y llama `drakes_mod!(MiMod);`. El server lo carga desde `mods/` al arrancar,
//! llama a `on_load` (registro de bloques, ítems, recetas y assets) y luego a `on_step` una vez por tick
//! con los eventos del tick. El mod responde con [`Cmd`]: nunca toca el mundo directamente.

mod types;
#[doc(hidden)]
pub mod wire;

pub use types::*;

use base64::Engine;
use std::ffi::CString;

/// Versión de la ABI. El server rechaza mods con otra versión.
pub const API_VERSION: u32 = 1;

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
