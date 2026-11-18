//! Datos que cruzan entre el server y el mod (JSON).

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct Pos {
    pub world: String,
    pub x: i32,
    pub y: i32,
    pub z: i32,
}

impl Pos {
    pub fn new(world: &str, x: i32, y: i32, z: i32) -> Self {
        Self { world: world.to_owned(), x, y, z }
    }

    #[must_use]
    pub fn offset(&self, dx: i32, dy: i32, dz: i32) -> Self {
        Self { world: self.world.clone(), x: self.x + dx, y: self.y + dy, z: self.z + dz }
    }
}

#[derive(Serialize, Deserialize, Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[serde(rename_all = "lowercase")]
pub enum Axis {
    X,
    Y,
    Z,
}

#[derive(Serialize, Deserialize, Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[serde(rename_all = "lowercase")]
pub enum Face {
    Down,
    Up,
    North,
    South,
    West,
    East,
}

impl Face {
    pub const fn axis(self) -> Axis {
        match self {
            Self::Down | Self::Up => Axis::Y,
            Self::North | Self::South => Axis::Z,
            Self::West | Self::East => Axis::X,
        }
    }
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct Metadata {
    pub id: String,
    pub name: String,
    pub version: String,
    pub authors: Vec<String>,
}

/// Bloque del mod: modelo fijo (`model`) y modelo que gira (`rotor_model`).
/// Cada host lo representa a su manera (bloque real en Fabric; barrera + displays en el modo sin cliente).
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
pub struct BlockDef {
    pub id: String,
    /// Ítem que se suelta al romperlo.
    pub item: String,
    pub model: Option<String>,
    pub rotor_model: Option<String>,
    /// El server avisa con `Event::Fluid` cuando cambia el agua que fluye al lado.
    pub senses_fluid: bool,
    /// Cajas de colisión en píxeles (0..16), en el espacio del modelo (+Y = `Cmd::Orient`).
    /// Vacío = cubo completo. Los hosts sin bloques reales lo ignoran.
    #[serde(default)]
    pub shape: Vec<[f32; 6]>,
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct ItemDef {
    pub id: String,
    pub name: String,
    /// Modelo del pack, p. ej. `create:item/shaft`.
    pub model: String,
}

/// Ingredientes: `minecraft:x` o `<modid>:x`.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum RecipeDef {
    Shaped { result: String, count: u32, pattern: Vec<String>, keys: BTreeMap<char, String> },
    Shapeless { result: String, count: u32, ingredients: Vec<String> },
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct ItemStackRef {
    pub id: String,
    pub count: u32,
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Event {
    Placed { pos: Pos, block: String, face: Face, player: String },
    Broken { pos: Pos },
    Loaded { pos: Pos, block: String, data: Option<String> },
    Unloaded { pos: Pos },
    Interact { pos: Pos, player: String, sneaking: bool, held: Option<ItemStackRef> },
    /// `flowing`: cara por la que llega agua que fluye, o `None`.
    Fluid { pos: Pos, flowing: Option<Face> },
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Cmd {
    /// Orienta los modelos del bloque: el +Y del modelo apunta hacia `facing`.
    Orient { pos: Pos, facing: Face },
    SetRotation { pos: Pos, rpm: f32, axis: Axis },
    BreakBlock { pos: Pos, drop: bool },
    DropItem { pos: Pos, item: String, count: u32 },
    TakeHeld { player: String, count: u32 },
    ActionBar { player: String, text: String },
    SetData { pos: Pos, data: String },
}
