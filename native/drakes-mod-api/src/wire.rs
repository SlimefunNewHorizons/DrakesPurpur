//! Funciones detrás de las exportaciones C que genera `drakes_mod!`. El autor del mod no las usa.

use crate::{BlockDef, Cmd, ContraptionRules, Event, ItemDef, Mod, ModContext, RecipeDef};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::ffi::{CString, c_char};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Mutex, OnceLock};

pub type LogFn = extern "C" fn(*const c_char);

#[derive(Serialize, Default)]
pub struct Registration {
    pub blocks: Vec<BlockDef>,
    pub items: Vec<ItemDef>,
    pub recipes: Vec<RecipeDef>,
    /// Ruta dentro del pack -> bytes en base64.
    pub assets: BTreeMap<String, String>,
    /// Resource pack generado (texto JSON); pisa a `assets`.
    pub generated: BTreeMap<String, String>,
    /// Data pack (texto JSON): los archivos del mod (`add_data`) más loot tables y recetas generadas.
    pub data: BTreeMap<String, String>,
    /// Reglas de contrapción; `null` si el mod no las registró.
    pub contraption: Option<ContraptionRules>,
    /// Textos propios por namespace (`add_text`); van al idioma generado, no al JSON.
    #[serde(skip)]
    pub texts: BTreeMap<String, BTreeMap<String, String>>,
}

impl Registration {
    /// Completa lo generado: el resource pack (con los textos propios) y el data pack (sin pisar los archivos del mod).
    pub fn generate(&mut self, mod_id: &str) {
        self.generated = crate::generated::resources(&self.blocks, &self.items, &self.assets);
        crate::generated::add_texts(&mut self.generated, &self.texts);
        for (k, v) in crate::generated::data(&self.blocks, &self.recipes, mod_id) {
            self.data.entry(k).or_insert(v);
        }
    }
}

#[derive(Serialize)]
enum Reply<T> {
    #[serde(rename = "ok")]
    Ok(T),
    #[serde(rename = "error")]
    Error(String),
}

#[derive(Deserialize)]
struct StepInput {
    tick: u64,
    events: Vec<Event>,
}

fn reply<T: Serialize>(r: Result<T, String>) -> *mut c_char {
    let r = match r {
        Ok(v) => Reply::Ok(v),
        Err(e) => Reply::Error(e),
    };
    let json = serde_json::to_string(&r).unwrap_or_else(|e| format!("{{\"error\":\"serializar: {e}\"}}"));
    CString::new(json).unwrap_or_default().into_raw()
}

fn panic_msg(p: &(dyn std::any::Any + Send)) -> String {
    p.downcast_ref::<&str>()
        .map(|s| (*s).to_owned())
        .or_else(|| p.downcast_ref::<String>().cloned())
        .unwrap_or_else(|| "panic sin mensaje".to_owned())
}

pub fn metadata<T: Mod>(cache: &'static OnceLock<CString>) -> *const c_char {
    cache
        .get_or_init(|| {
            let json = catch_unwind(|| serde_json::to_string(&T::metadata()).unwrap_or_default()).unwrap_or_default();
            CString::new(json).unwrap_or_default()
        })
        .as_ptr()
}

pub fn load<T: Mod>(slot: &'static Mutex<Option<T>>, log: Option<LogFn>) -> *mut c_char {
    reply(
        catch_unwind(AssertUnwindSafe(|| {
            let mut m = T::new();
            let mut ctx = ModContext::new(log);
            m.on_load(&mut ctx);
            *slot.lock().unwrap_or_else(std::sync::PoisonError::into_inner) = Some(m);
            let mut reg = ctx.reg;
            reg.generate(&T::metadata().id);
            reg
        }))
        .map_err(|p| panic_msg(p.as_ref())),
    )
}

/// # Safety
/// `input` apunta a `len` bytes válidos.
pub unsafe fn step<T: Mod>(slot: &'static Mutex<Option<T>>, input: *const u8, len: usize) -> *mut c_char {
    let bytes = if input.is_null() { &[][..] } else { unsafe { std::slice::from_raw_parts(input, len) } };
    let parsed: StepInput = match serde_json::from_slice(bytes) {
        Ok(v) => v,
        Err(e) => return reply::<()>(Err(format!("entrada invalida: {e}"))),
    };
    let r = catch_unwind(AssertUnwindSafe(|| {
        let mut guard = slot.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let m = guard.as_mut().ok_or("el mod no esta cargado")?;
        let mut out = Vec::new();
        m.on_step(parsed.tick, parsed.events, &mut out);
        Ok::<Vec<Cmd>, String>(out)
    }));
    reply(r.map_err(|p| panic_msg(p.as_ref())).and_then(|x| x))
}

/// # Safety
/// `p` salió de `load` o `step` y no se liberó antes.
pub unsafe fn free(p: *mut c_char) {
    if !p.is_null() {
        drop(unsafe { CString::from_raw(p) });
    }
}

pub fn disable<T: Mod>(slot: &'static Mutex<Option<T>>) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(mut m) = slot.lock().unwrap_or_else(std::sync::PoisonError::into_inner).take() {
            m.on_disable();
        }
    }));
}
