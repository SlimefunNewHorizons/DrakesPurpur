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
    /// El host manda `Event::Redstone` al colocarlo/cargarlo y cuando cambia la señal que recibe.
    #[serde(default)]
    pub senses_redstone: bool,
    /// Hacia dónde mira el modelo fijo tal como viene (None = arriba, la convención). El host lo rota para que
    /// su frente quede hacia `Cmd::Orient`. Sirve para usar modelos hechos con otro eje (p. ej. el eje en Z).
    #[serde(default)]
    pub model_facing: Option<Face>,
    /// Piezas extra que el cliente dibuja (desplazables con `Cmd::SetPart`; `spins` = giran con el rotor).
    #[serde(default)]
    pub parts: Vec<PartDef>,
    /// Valor que el jugador elige con el tablero de Create (mantener clic derecho), o None.
    #[serde(default)]
    pub value: Option<ValueDef>,
    /// Engranaje "small" o "large": el host coloca engranajes sobre él con las ayudas de Create (fantasma y posición).
    #[serde(default)]
    pub cog: Option<String>,
    /// Pivote del rotor en px, en el espacio de su archivo, o None. Con pivote el rotor se orienta como
    /// `HarvesterRenderer.transform` de Create (el archivo mira al sur; no usa `model_facing`) y gira sobre −X por ese
    /// punto (la hoja de la cosechadora).
    #[serde(default)]
    pub rotor_pivot: Option<[f32; 3]>,
}

/// Tablero de valores (`ValueSettingsBoard` de Create): filas (p. ej. sentido de giro) y valor 0..=max con marcas.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct ValueDef {
    pub label: String,
    pub rows: Vec<String>,
    pub max: u32,
    pub milestone: u32,
}

/// Medio eje dibujado en una cara del bloque, girando a `rpm` (con signo sobre el eje, como `SetRotation`).
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
pub struct Shaft {
    pub face: Face,
    pub rpm: f32,
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
pub struct PartDef {
    pub model: String,
    pub spins: bool,
    /// Bisagra: pivote en píxeles; la pieza gira en X del modelo el `angle` de `Cmd::SetPart`.
    #[serde(default)]
    pub hinge: Option<[f32; 3]>,
    /// Vaivén propio del cliente: `sin(tick / bob[1]) · bob[0]` píxeles hacia +Y.
    #[serde(default)]
    pub bob: Option<[f32; 2]>,
    /// Eje de la bisagra en el modelo (por defecto X).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub hinge_axis: Option<Axis>,
    /// Escala de la pieza alrededor del centro del bloque (el ítem en la mano del desplegador va a 0,5).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub scale: Option<f32>,
    /// Pieza de la que cuelga: hereda su transformación (desplazamiento y bisagra). Las bisagras van en coordenadas del
    /// bloque en reposo.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parent: Option<u8>,
}

/// Borde de color que el cliente dibuja alrededor de un bloque (`Cmd::Highlight`). `color`: `0xAARRGGBB`.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct HighlightBox {
    pub pos: Pos,
    pub color: u32,
}

/// Caja en coordenadas del mundo.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
pub struct Area {
    pub min: [f64; 3],
    pub max: [f64; 3],
}

/// Ítem tirado en el mundo, tal como lo ve el host.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
pub struct ItemEntityRef {
    /// UUID de la entidad.
    pub entity: String,
    pub id: String,
    pub count: u32,
    pub x: f64,
    pub y: f64,
    pub z: f64,
    pub on_ground: bool,
    /// Componentes del stack (parche de `DataComponents` serializado por el host): encantamientos, desgaste, nombre.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub components: Option<String>,
}

/// Receta vanilla de horno que aplica el host en `Cmd::Cook`.
#[derive(Serialize, Deserialize, Debug, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum CookKind {
    Smoking,
    Blasting,
    Smelting,
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct ItemDef {
    pub id: String,
    pub name: String,
    /// Modelo del pack, p. ej. `create:item/shaft`.
    pub model: String,
    /// Se pone en la cabeza; puesto, el cliente muestra el `Cmd::SetInfo` del bloque que se mira (gafas de Create).
    #[serde(default)]
    pub head: bool,
    /// Agachado sobre un bloque del mod también manda `Event::Interact` (la llave de Create).
    #[serde(default)]
    pub tool: bool,
    /// Ids de bloque que este ítem marca en vez de usarse (el brazo de Create): el clic manda `Event::Select`.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub selects: Vec<String>,
    /// Pega cajas de bloques que viajan juntos en las contrapciones (el pegamento de Create): dos clics derechos pegan,
    /// el izquierdo quita; lo lleva el host.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub glue: bool,
    /// Usos del ítem (0 = sin desgaste); con usos no se apila.
    #[serde(default, skip_serializing_if = "is_zero")]
    pub durability: u32,
}

fn is_zero(n: &u32) -> bool {
    *n == 0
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
    /// Componentes del stack (parche de `DataComponents` serializado por el host): encantamientos, desgaste, nombre.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub components: Option<String>,
}

impl ItemStackRef {
    pub fn new(id: impl Into<String>, count: u32) -> Self {
        Self { id: id.into(), count, components: None }
    }

    /// Se pueden juntar en un stack: mismo ítem y mismos componentes.
    pub fn stacks_with(&self, o: &Self) -> bool {
        self.id == o.id && self.components == o.components
    }
}

/// Bloque que pone `Cmd::SetBlocks`; `block == "minecraft:air"` = quitarlo.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct NewBlock {
    pub pos: Pos,
    pub block: String,
    pub data: String,
}

/// Ítem que el cliente dibuja moviéndose sobre el bloque (`Cmd::SetTransported`).
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
pub struct Transported {
    pub id: String,
    pub count: u32,
    /// Avance sobre `step` desde `origin`.
    pub pos: f32,
    /// Corrimiento horizontal perpendicular a `step`.
    pub side: f32,
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Event {
    Placed {
        pos: Pos,
        block: String,
        face: Face,
        player: String,
        #[serde(default)]
        sneaking: bool,
        /// Cara horizontal hacia donde miraba quien lo colocó.
        #[serde(default)]
        look: Option<Face>,
    },
    /// `data`: el bloque ya no está en el host (cayó como ítem al soltar una estructura); el mod tira lo que tenía
    /// según esos datos, sin buscarlo en su mapa.
    Broken {
        pos: Pos,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        data: Option<String>,
        /// Desplegador: sus datos al caer, con la mano de ese momento (vale más que la de `data`).
        #[serde(default, skip_serializing_if = "Option::is_none")]
        deployer: Option<DeployerInfo>,
    },
    /// `moved`: el bloque vuelve de una estructura y sus datos están como cuando se levantó; el mod los gira y corre
    /// y después manda su `SetData`. `structure`: lo que el host tiene guardado de un controlador (nada = sin armar).
    Loaded {
        pos: Pos,
        block: String,
        data: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        moved: Option<Moved>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        structure: Option<StructureInfo>,
    },
    Unloaded { pos: Pos },
    /// `face`: cara clicada; `hit`: punto del clic relativo al bloque (0..1).
    Interact {
        pos: Pos,
        player: String,
        sneaking: bool,
        held: Option<ItemStackRef>,
        #[serde(default)]
        face: Option<Face>,
        #[serde(default)]
        hit: Option<[f32; 3]>,
    },
    /// `flowing`: cara por la que llega agua que fluye, o `None`.
    Fluid { pos: Pos, flowing: Option<Face> },
    /// Señal de redstone que recibe el bloque (0..15). Solo para bloques con `senses_redstone`.
    Redstone { pos: Pos, power: u8 },
    /// Ítems dentro de una zona pedida con `Cmd::WatchItems` (solo si hay alguno).
    Items { pos: Pos, id: u32, items: Vec<ItemEntityRef> },
    /// Respuesta a `Cmd::ScanLine`: por cada bloque de la línea (empezando junto al bloque) su id, el del
    /// fluido si hay agua o lava, `minecraft:air` si es una fogata apagada, o `solid` si su colisión es un cubo entero.
    Line { pos: Pos, blocks: Vec<String> },
    /// El jugador eligió un valor en el tablero del bloque (validado por el host: cerca, fila y máximo).
    Value { pos: Pos, player: String, row: u32, value: u32 },
    /// Respuesta a `Cmd::SetBlocks` (`ok` = se pusieron todos; si no, ninguno).
    BlocksSet { pos: Pos, id: u32, ok: bool },
    /// Respuesta a `Cmd::PullFrom`: lo que se sacó, o None.
    Pulled { pos: Pos, id: u32, item: Option<ItemStackRef> },
    /// Respuesta a `Cmd::PushInto`: lo que no entró; `container` = había un contenedor.
    Pushed { pos: Pos, id: u32, left: u32, container: bool },
    /// Respuesta a `Cmd::CookItem`: el resultado, o None si no tiene receta.
    Cooked { pos: Pos, id: u32, item: Option<ItemStackRef> },
    /// Respuesta a `Cmd::DrainWorld`: el fluido y los mB que se sacaron, o None.
    WorldDrained {
        pos: Pos,
        id: u32,
        #[serde(default)]
        fluid: Option<String>,
        #[serde(default)]
        amount: u32,
    },
    /// Respuesta a `Cmd::FillWorld`: `ok` = el fluido quedó en el mundo (o se evaporó, como en vanilla).
    WorldFilled { pos: Pos, id: u32, ok: bool },
    /// Clic con un ítem de `ItemDef.selects` en uno de sus bloques.
    Select { pos: Pos, player: String, block: String, face: Face },
    /// Respuesta a `Cmd::DeployCheck`.
    DeployChecked { pos: Pos, id: u32, ok: bool, reach: f32 },
    /// Respuesta a `Cmd::Deploy`: lo que quedó en la mano y el resto del inventario del jugador falso.
    Deployed { pos: Pos, id: u32, held: Option<ItemStackRef>, extra: Vec<ItemStackRef> },
    /// Respuesta a `Cmd::Assemble`: cuántos bloques levantó; si falló, el motivo (ver [`reason`]). `sails`: bloques
    /// levantados que cuentan como vela (`ContraptionRules.sails`). `elevator`: solo el ascensor armado.
    Assembled {
        pos: Pos,
        id: u32,
        ok: bool,
        blocks: u32,
        reason: Option<String>,
        #[serde(default)]
        sails: u32,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        elevator: Option<ElevatorInfo>,
    },
    /// Solo pistón: al avanzar la pose, la estructura entra en un lugar que no está libre.
    Collided { pos: Pos },
    /// Un actor (el taladro) frenó la estructura del controlador en `pos` (`true`, con la pose en que quedó) o la
    /// soltó (`false`): mientras tanto el controlador no avanza (`contraption.stalled` de Create).
    Stalled { pos: Pos, stalled: bool, offset: f32, angle: f32 },
    /// Respuesta a `Cmd::Disassemble` (`id` 0 = el host soltó por su cuenta). Sin `reason`, soltó.
    Disassembled { pos: Pos, id: u32, placed: u32, dropped: u32, reason: Option<String> },
}

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Cmd {
    /// Orienta los modelos del bloque: el +Y del modelo apunta hacia `facing`.
    Orient { pos: Pos, facing: Face },
    SetRotation { pos: Pos, rpm: f32, axis: Axis },
    BreakBlock { pos: Pos, drop: bool },
    DropItem {
        pos: Pos,
        item: String,
        count: u32,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        components: Option<String>,
    },
    TakeHeld { player: String, count: u32 },
    /// Darle un ítem al jugador: a la mano si está vacía; si no, al inventario o al suelo.
    GiveItem {
        player: String,
        id: String,
        count: u32,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        components: Option<String>,
    },
    ActionBar { player: String, text: String },
    /// `host_info`: lo que el host lee del bloque al recorrer una estructura (el grupo de una cinta o un tanque).
    SetData {
        pos: Pos,
        data: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        host_info: Option<HostInfo>,
    },
    /// Líneas que el cliente muestra con las gafas puestas al mirar el bloque (admiten códigos `§`); vacío = nada.
    SetInfo { pos: Pos, lines: Vec<String> },
    // En los comandos de abajo, `pos` es el bloque que los manda: le da el mundo al host.
    /// Vigilar una zona: el host manda `Event::Items` cada tick que haya ítems. Se borra al romper/descargar el bloque.
    WatchItems { pos: Pos, id: u32, area: Area },
    Unwatch { pos: Pos, id: u32 },
    /// Pedir una vez los bloques de la línea que sale por la cara `from`.
    ScanLine { pos: Pos, from: Face, len: u8 },
    /// Cambiar un ítem del mundo (count 0 = quitarlo). UUID inexistente = nada.
    SetItem {
        pos: Pos,
        entity: String,
        id: String,
        count: u32,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        components: Option<String>,
    },
    SpawnItem {
        pos: Pos,
        x: f64,
        y: f64,
        z: f64,
        id: String,
        count: u32,
        vx: f64,
        vy: f64,
        vz: f64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        components: Option<String>,
    },
    /// Acercar 1/8 por tick la velocidad de cada ítem y entidad viva de la caja a (vx, vy, vz), con tope 5
    /// (como `AirCurrent` de Create).
    Push { pos: Pos, area: Area, vx: f64, vy: f64, vz: f64 },
    /// Aplicar al ítem su receta vanilla de horno (si tiene).
    Cook { pos: Pos, entity: String, kind: CookKind },
    /// Aplicar al ítem su receta de cortapiedras (primer resultado).
    Cut { pos: Pos, entity: String },
    /// Ítems que el cliente dibuja dentro del bloque.
    SetDisplay { pos: Pos, items: Vec<ItemStackRef> },
    /// Desplazamiento en píxeles (sobre +Y del modelo) de la pieza `part`; el cliente interpola.
    SetPart {
        pos: Pos,
        part: u8,
        offset: f32,
        /// Grados de la bisagra (`PartDef.hinge`).
        #[serde(default)]
        angle: f32,
        /// Pista: desplazamiento de cada tick desde el tick en que el host aplica el comando. El cliente la reproduce
        /// con el tiempo del juego (suave aunque los paquetes lleguen a los tirones) y al terminar queda en el último
        /// valor; `offset` es ese valor final. Vacía = el cliente se acerca a `offset` como siempre.
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        track: Vec<f32>,
        /// Modelo que dibuja el cliente en vez del de la `PartDef` (id de modelo o de ítem); `None` = el de siempre.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        model: Option<String>,
        /// Pista del ángulo de la bisagra (grados por tick), como `track`.
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        angle_track: Vec<f32>,
    },
    /// Bordes que ve `player` mientras tiene `item` en la mano (lista vacía = ninguno).
    Highlight { player: String, item: String, boxes: Vec<HighlightBox> },
    /// Desplegador: ¿sirve hacer clic con `item` en `at`, mirando hacia `face`? (`DeployerHandler.shouldActivate`).
    /// Responde `Event::DeployChecked` con el alcance de la mano. `owner`: perfil del jugador falso. `from`/`to`:
    /// rayo de la mano en coordenadas del mundo; `yaw`/`pitch`: mirada del jugador falso.
    DeployCheck {
        pos: Pos,
        id: u32,
        at: Pos,
        face: Face,
        item: Option<ItemStackRef>,
        owner: String,
        from: [f64; 3],
        to: [f64; 3],
        yaw: f32,
        pitch: f32,
    },
    /// Desplegador: el jugador falso del host (uno por `pos`, perfil `owner`) hace clic derecho (o izquierdo con
    /// `punch`) en `at` con `item`, desde la punta de la mano (`reach` bloques). `from`/`to`/`yaw`/`pitch`: como en
    /// `DeployCheck`. Responde `Event::Deployed`.
    Deploy {
        pos: Pos,
        id: u32,
        at: Pos,
        face: Face,
        item: Option<ItemStackRef>,
        punch: bool,
        reach: f32,
        owner: String,
        from: [f64; 3],
        to: [f64; 3],
        yaw: f32,
        pitch: f32,
    },
    /// Medios ejes que el cliente dibuja en las caras del bloque (reemplaza los anteriores).
    SetShafts { pos: Pos, model: String, shafts: Vec<Shaft> },
    /// Valor actual del tablero, y el texto que se muestra al mirar el bloque.
    SetValue { pos: Pos, row: u32, value: u32, text: String },
    /// Poner o quitar varios bloques, todo o nada: cada destino tiene que ser reemplazable o un bloque de este mod
    /// (esos se quitan sin `Event::Broken` ni drops). Responde `Event::BlocksSet`; después manda `Loaded` con `data`.
    SetBlocks { pos: Pos, id: u32, blocks: Vec<NewBlock> },
    /// Modelos que el cliente dibuja en vez de `BlockDef.model`/`rotor_model`, orientados hacia `facing` en vez del
    /// `FACING` del bloque (que sigue mandando la colisión): los fijos rotados de `model_facing` (None = arriba) a
    /// `facing`, y el rotor con su +Y hacia `facing`. Con `frames` > 0 los nombres llevan `{frame}`: el cliente pone
    /// `floor(rpm × tick × frame_rate) mod frames` (animación por cuadros, p. ej. la cinta).
    SetModels {
        pos: Pos,
        models: Vec<String>,
        rotor: Option<String>,
        model_facing: Option<Face>,
        facing: Face,
        #[serde(default)]
        frames: u32,
        #[serde(default)]
        frame_rate: f32,
        /// Giro explícito `[x, y]` en grados, como un blockstate; manda sobre `model_facing` → `facing`.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        rotation: Option<[f32; 2]>,
        /// Corrimiento en píxeles de cada modelo (en el orden de `models`; los que falten, sin correr).
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        offsets: Vec<[f32; 3]>,
    },
    /// Ítems en movimiento: cada uno en `esquina del bloque + origin + step·pos`, corrido `side`; el cliente lo
    /// avanza `speed` por tick dentro de `[0, len]` y a 1 del de adelante.
    SetTransported { pos: Pos, items: Vec<Transported>, origin: [f32; 3], step: [f32; 3], speed: f32, len: f32 },
    /// Sacar hasta `max` del primer stack del contenedor en `from`, por su cara `face`. Responde `Event::Pulled`.
    /// Con `filter`, solo stacks de ese ítem.
    PullFrom {
        pos: Pos,
        id: u32,
        from: Pos,
        face: Face,
        max: u32,
        #[serde(default)]
        filter: Option<String>,
    },
    /// Meter `item` en el contenedor en `into` por su cara `face`. Responde `Event::Pushed`.
    PushInto { pos: Pos, id: u32, into: Pos, face: Face, item: ItemStackRef },
    /// Sacar fluido del mundo en `at` (`OpenEndedPipe.removeFluidFromSpace` de Create): una fuente de agua o lava,
    /// un bloque con agua adentro, un caldero lleno o una colmena con miel. Responde `Event::WorldDrained`.
    DrainWorld { pos: Pos, id: u32, at: Pos },
    /// Volcar 1000 mB de `fluid` en `at` (`provideFluidToSpace`): fuente o agua adentro del bloque; si hay otro
    /// fluido, la reacción de Create (obsidiana, piedra, adoquín). Responde `Event::WorldFilled`.
    FillWorld { pos: Pos, id: u32, at: Pos, fluid: String },
    /// Sacar 1000 mB del cuerpo de fluido unido a `at` (`FluidDrainingBehaviour` de la polea de manguera): la fuente
    /// más alta y lejana a no más de `range` bloques. Con `threshold` fuentes o más de agua o lava es infinito y no
    /// se quita ninguna. Responde `Event::WorldDrained`.
    DrainBody { pos: Pos, id: u32, at: Pos, range: u32, threshold: u32 },
    /// Poner una fuente de `fluid` en el lugar reemplazable más bajo unido a `at`, a no más de `range` bloques
    /// (`FluidFillingBehaviour`). Responde `Event::WorldFilled`.
    FillBody { pos: Pos, id: u32, at: Pos, fluid: String, range: u32 },
    /// Aletas que el cliente dibuja en esas caras (`FlapStuffs` de Create): 4 segmentos del `model`, girando sobre
    /// `pivot` (en píxeles), corridos `z_offset` bloques hacia afuera. Reemplaza las anteriores.
    SetFlaps { pos: Pos, model: String, pivot: [f32; 3], z_offset: f32, faces: Vec<Face> },
    /// Nivel de fluido que el cliente dibuja en el bloque: la caja `area` (píxeles) se llena de abajo hacia arriba en
    /// proporción `amount / capacity`. `fluid` es el modelo del fluido (un cubo de 16 px con su textura), que se
    /// estira a la caja; `None` = vacío.
    SetFluidLevel { pos: Pos, fluid: Option<String>, amount: u32, capacity: u32, area: [f32; 6] },
    /// Medidor (`GaugeRenderer` de Create): en cada cara dibuja `head` y la aguja `dial`, hechas mirando al este; la aguja
    /// gira `−value × 90°` (el cliente se acerca de a poco a `value`). Reemplaza el anterior.
    SetDials { pos: Pos, head: String, dial: String, faces: Vec<Face>, value: f32 },
    /// Pasó un ítem por esa cara: hacia adentro (`inward`) o hacia afuera. El cliente mueve las aletas.
    Flap { pos: Pos, face: Face, inward: bool },
    /// Receta vanilla de horno para un stack que no es entidad. Responde `Event::Cooked`.
    CookItem { pos: Pos, id: u32, kind: CookKind, item: ItemStackRef },
    /// El host recorre la estructura del controlador en `pos`, la levanta y la guarda. Responde `Event::Assembled`.
    /// `origin`: centro del giro y origen de las posiciones relativas; `dir`: frente del controlador (el corrimiento
    /// del pistón se mide en `dir`, negativo hacia el pistón); `block`: id del controlador que debe haber en `pos`.
    /// `motion`: sentido del primer paso (pistón: `dir` al salir, el opuesto al volver); con él el host revisa que la
    /// cara de adelante no choque (`ContraptionCollider.isCollidingWithWorld` de Create) y responde "trabado". Sin él
    /// (mensajes viejos) solo se revisa en el sentido de `line`.
    Assemble {
        pos: Pos,
        kind: ControllerKind,
        block: String,
        id: u32,
        origin: Pos,
        dir: Face,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        start: Option<Pos>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        line: Option<PistonLine>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        motion: Option<Face>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        always: Vec<AlwaysBlock>,
        /// Bloques del mod con un pedido abierto al host: si el recorrido toca uno, el host responde "esperando".
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        busy: Vec<Pos>,
    },
    /// Pose de la estructura: `offset` bloques en `dir` desde donde se levantó, `angle` grados sobre `axis`; las
    /// pistas son por tick, como las de `SetPart`, desde el tick en que el host lo aplica.
    SetContraption { pos: Pos, offset: f32, angle: f32, axis: Axis, track: Vec<f32>, angle_track: Vec<f32> },
    /// El host suelta la estructura corrida `shift` (en `dir`) y girada `quarter_turns` cuartos sobre `axis`.
    /// Responde `Event::Disassembled`.
    Disassemble { pos: Pos, id: u32, shift: i32, quarter_turns: i32, axis: Axis },
}

#[derive(Serialize, Deserialize, Debug, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ControllerKind {
    Bearing,
    Piston,
    StickyPiston,
    /// Rodamiento de molino de viento: como el rodamiento, pero el host exige `ContraptionRules.min_sails` velas.
    Windmill,
    /// Polea de cuerda: un lineal hacia abajo, como el pistón (choca con el mundo al moverse).
    RopePulley,
    /// Polea de ascensor: un lineal hacia abajo que no choca. Sin `start`, el host busca la cabina debajo y exige un
    /// contacto (`ContraptionRules.contacts`); responde con `Event::Assembled.elevator`.
    ElevatorPulley,
}

/// Ascensor armado: `offset`, celdas libres entre la polea y la cabina; `contact` y `facing`, el contacto de la cabina
/// (posición en el mundo antes de levantarla).
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct ElevatorInfo {
    pub offset: u32,
    pub contact: Pos,
    pub facing: Face,
}

/// Qué hace el recorrido del pistón al topar con un bloque inamovible.
#[derive(Serialize, Deserialize, Debug, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum LineStop {
    Fail,
    Stop,
}

/// Línea que recorre el pistón (solo para el recorrido).
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct PistonLine {
    pub dir: Face,
    pub len: u32,
    pub immovable: LineStop,
}

/// Bloque que el host suma a la estructura; con `lift == false`, sin tocar el mundo y con `FACING = facing`.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct AlwaysBlock {
    pub pos: Pos,
    pub block: String,
    pub facing: Face,
    pub lift: bool,
}

/// Reglas de contrapción (ids o etiquetas `#ns:tag`) y límites.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct ContraptionRules {
    pub immovable: Vec<String>,
    pub fragile: Vec<String>,
    pub max_blocks: u32,
    pub max_poles: u32,
    pub max_line: u32,
    /// Bloques del mod que cuelgan de su cara de atrás (el bloque en `-FACING`), como el embudo.
    #[serde(default)]
    pub hanging: Vec<String>,
    /// Bloques que cuentan como vela del molino (`AllBlockTags.WINDMILL_SAILS` de Create).
    #[serde(default)]
    pub sails: Vec<String>,
    /// Bloques pegados a los vecinos de las caras cuyo eje no es el de su `FACING` (`SailBlock` en
    /// `BlockMovementChecks`).
    #[serde(default)]
    pub side_attached: Vec<String>,
    /// Velas que necesita un molino para armar.
    #[serde(default)]
    pub min_sails: u32,
    /// Bloques del mod que cuentan como contacto de la cabina del ascensor si su `FACING` es horizontal
    /// (`ElevatorContraption.capture`).
    #[serde(default)]
    pub contacts: Vec<String>,
    /// Bloques del mod que actúan en una contrapción y fijos (`MovementBehaviour` de Create): id -> tipo de actor
    /// que el host conoce (`"drill"`).
    #[serde(default)]
    pub actors: BTreeMap<String, String>,
}

/// Datos que el host lee de un bloque del mod: `group`, todas las posiciones del grupo (también la propia) de una
/// cinta o una columna de tanques, que viajan juntas o ninguna; `chassis`, el alcance de un chasis; `deployer`, con qué
/// trabaja un desplegador montado.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct HostInfo {
    #[serde(default)]
    pub group: Vec<Pos>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub chassis: Option<ChassisInfo>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deployer: Option<DeployerInfo>,
}

/// Desplegador montado en una estructura: `punch`, golpea en vez de usar; `owner`, quien lo colocó; `filter`, el id que
/// deja pasar; `held`, la mano; `parts`, el modelo de cada pieza mientras viaja, por índice.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct DeployerInfo {
    pub punch: bool,
    pub owner: String,
    #[serde(default)]
    pub filter: Option<String>,
    #[serde(default)]
    pub held: Option<ItemStackRef>,
    #[serde(default)]
    pub parts: Vec<String>,
}

/// Chasis de Create: `axis` es el eje del bloque; `sticky`, las caras pegajosas; `range`, el alcance en bloques.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct ChassisInfo {
    pub kind: ChassisKind,
    pub axis: Axis,
    pub range: u32,
    pub sticky: Vec<Face>,
}

#[derive(Serialize, Deserialize, Debug, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ChassisKind {
    Linear,
    Secondary,
    Radial,
}

/// Cómo volvió un bloque de una estructura (`ContraptionTransform` del host): cada posición pasa a
/// `center + R(p − center)`, girada `quarter_turns` cuartos sobre `axis`, y después `shift` bloques en `dir`.
/// `deployer`: un desplegador vuelve con la mano que le quedó.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct Moved {
    pub center: Pos,
    pub axis: Axis,
    pub quarter_turns: i32,
    pub dir: Face,
    pub shift: i32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deployer: Option<DeployerInfo>,
}

/// Lo que el host tiene guardado de la estructura de un controlador.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
pub struct StructureInfo {
    pub version: u32,
    pub offset: f32,
    pub angle: f32,
    pub blocks: u32,
}

/// Motivos de `Event::Assembled` y `Event::Disassembled`.
pub mod reason {
    pub const NO_CHUNK: &str = "chunk sin cargar";
    pub const NOTHING: &str = "nada que mover";
    pub const NO_CONTROLLER: &str = "sin controlador";
    pub const ALREADY: &str = "ya armado";
    pub const LIMIT: &str = "demasiados bloques";
    /// 4 MiB de lista u 8 MiB de NBT.
    pub const TOO_BIG: &str = "demasiados datos";
    pub const POLES: &str = "demasiados polos";
    pub const IMMOVABLE: &str = "bloque inamovible";
    pub const STUCK: &str = "trabado";
    pub const WAIT: &str = "esperando";
    pub const OUTSIDE: &str = "fuera del mundo";
    pub const NO_STRUCTURE: &str = "sin estructura";
    /// Molino con menos de `ContraptionRules.min_sails` velas.
    pub const SAILS: &str = "pocas velas";
    /// Ascensor sin contacto en la cabina, o con más de uno (`ContraptionRules.contacts`).
    pub const NO_CONTACTS: &str = "sin contactos";
    pub const TOO_MANY_CONTACTS: &str = "demasiados contactos";
}
