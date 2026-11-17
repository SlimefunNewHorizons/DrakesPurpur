package org.purpurmc.purpur.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Levelled;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Traduce los bloques de los mods a clientes vanilla: una barrera (colisión) más uno o dos
 * {@code item_display} con los modelos del pack. Envía los eventos del mundo a cada mod y aplica
 * sus comandos una vez por tick. Los bloques se guardan en el PDC del chunk.
 */
final class ModWorld implements Listener {
    private static final NamespacedKey ITEM_KEY = new NamespacedKey("drakes", "mod_item");
    private static final NamespacedKey BLOCKS_KEY = new NamespacedKey("drakes", "mod_blocks");
    private static final BlockFace[] FACES = {BlockFace.DOWN, BlockFace.UP, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.WEST, BlockFace.EAST};

    private final List<RustMod> mods;
    private final Map<String, ModRegistry.BlockDef> blocks = new HashMap<>();
    private final Map<String, ModRegistry.ItemDef> items = new HashMap<>();
    private final Map<String, JsonArray> pending = new HashMap<>();
    private final Map<Pos, Placed> placed = new HashMap<>();
    private final Set<Pos> fluidDirty = new HashSet<>();
    private final Set<Chunk> dirtyChunks = new HashSet<>();
    private long tick;

    private record Pos(String world, int x, int y, int z) {
        static Pos of(Block b) {
            return new Pos(b.getWorld().getName(), b.getX(), b.getY(), b.getZ());
        }

        Block block() {
            World w = Bukkit.getWorld(world);
            return w == null ? null : w.getBlockAt(x, y, z);
        }

        boolean in(Chunk c) {
            return world.equals(c.getWorld().getName()) && x >> 4 == c.getX() && z >> 4 == c.getZ();
        }

        JsonObject json() {
            JsonObject o = new JsonObject();
            o.addProperty("world", world);
            o.addProperty("x", x);
            o.addProperty("y", y);
            o.addProperty("z", z);
            return o;
        }

        static Pos fromJson(JsonObject o) {
            return new Pos(o.get("world").getAsString(), o.get("x").getAsInt(), o.get("y").getAsInt(), o.get("z").getAsInt());
        }
    }

    private static final class Placed {
        final String block;
        String data;
        String facing = "up";
        ItemDisplay fixed;
        ItemDisplay rotor;
        float rpm;
        String axis = "y";
        float angle;
        long nextSend;
        String fluid;
        boolean fluidSent;

        Placed(String block) {
            this.block = block;
        }
    }

    ModWorld(List<RustMod> mods) {
        this.mods = mods;
        for (RustMod m : mods) {
            m.registry().blocks().forEach(b -> blocks.put(b.id(), b));
            m.registry().items().forEach(i -> items.put(i.id(), i));
        }
    }

    // ---------------------------------------------------------------- ítems y recetas

    private ItemStack stack(String id, int count) {
        ModRegistry.ItemDef def = items.get(id);
        if (def != null) {
            ItemStack it = new ItemStack(Material.PAPER, count);
            it.editMeta(meta -> {
                meta.setItemModel(NamespacedKey.fromString(def.model()));
                meta.displayName(Component.text(def.name()).decoration(TextDecoration.ITALIC, false));
                meta.getPersistentDataContainer().set(ITEM_KEY, PersistentDataType.STRING, def.id());
            });
            return it;
        }
        Material mat = Material.matchMaterial(id);
        return mat == null ? null : new ItemStack(mat, count);
    }

    private static String modItemId(ItemStack it) {
        if (it == null || !it.hasItemMeta()) {
            return null;
        }
        return it.getItemMeta().getPersistentDataContainer().get(ITEM_KEY, PersistentDataType.STRING);
    }

    private RecipeChoice choice(String ingredient) {
        if (ingredient.startsWith("#")) {
            Tag<Material> tag = Bukkit.getTag(Tag.REGISTRY_ITEMS, NamespacedKey.fromString(ingredient.substring(1)), Material.class);
            return tag == null ? null : new RecipeChoice.MaterialChoice(tag);
        }
        if (items.containsKey(ingredient)) {
            return RecipeChoice.exactChoice(stack(ingredient, 1));
        }
        Material mat = Material.matchMaterial(ingredient);
        return mat == null ? null : new RecipeChoice.MaterialChoice(mat);
    }

    void registerRecipes() {
        int n = 0;
        for (RustMod m : mods) {
            int i = 0;
            for (JsonObject r : m.registry().recipes()) {
                NamespacedKey key = new NamespacedKey("drakes", m.id() + "_" + i++);
                ItemStack result = stack(r.get("result").getAsString(), r.get("count").getAsInt());
                if (result == null) {
                    DrakesMods.LOG.warning("[Mods] receta " + key + ": resultado desconocido " + r.get("result"));
                    continue;
                }
                try {
                    if ("shaped".equals(r.get("type").getAsString())) {
                        ShapedRecipe sr = new ShapedRecipe(key, result);
                        JsonArray rows = r.getAsJsonArray("pattern");
                        String[] shape = new String[rows.size()];
                        for (int k = 0; k < shape.length; k++) {
                            shape[k] = rows.get(k).getAsString();
                        }
                        sr.shape(shape);
                        for (Map.Entry<String, JsonElement> e : r.getAsJsonObject("keys").entrySet()) {
                            sr.setIngredient(e.getKey().charAt(0), Objects.requireNonNull(choice(e.getValue().getAsString()), e.getValue().getAsString()));
                        }
                        Bukkit.addRecipe(sr);
                    } else {
                        ShapelessRecipe sr = new ShapelessRecipe(key, result);
                        for (JsonElement e : r.getAsJsonArray("ingredients")) {
                            sr.addIngredient(Objects.requireNonNull(choice(e.getAsString()), e.getAsString()));
                        }
                        Bukkit.addRecipe(sr);
                    }
                    n++;
                } catch (RuntimeException e) {
                    DrakesMods.LOG.warning("[Mods] receta " + key + " invalida: " + e.getMessage());
                }
            }
        }
        DrakesMods.LOG.info("[Mods] " + n + " recetas registradas");
    }

    // ---------------------------------------------------------------- displays

    private static Transformation transform(String facing, String axis, float angleDeg) {
        Quaternionf align = switch (facing) {
            case "down" -> new Quaternionf().rotateX((float) Math.PI);
            case "north" -> new Quaternionf().rotateX((float) -Math.PI / 2);
            case "south" -> new Quaternionf().rotateX((float) Math.PI / 2);
            case "east" -> new Quaternionf().rotateZ((float) -Math.PI / 2);
            case "west" -> new Quaternionf().rotateZ((float) Math.PI / 2);
            default -> new Quaternionf();
        };
        Vector3f spinAxis = switch (axis) {
            case "x" -> new Vector3f(1, 0, 0);
            case "z" -> new Vector3f(0, 0, 1);
            default -> new Vector3f(0, 1, 0);
        };
        Quaternionf left = new Quaternionf().rotateAxis((float) Math.toRadians(angleDeg), spinAxis).mul(align);
        return new Transformation(new Vector3f(), left, new Vector3f(1, 1, 1), new Quaternionf());
    }

    private static ItemDisplay spawnDisplay(Block b, String model, Placed p) {
        Location loc = b.getLocation().add(0.5, 0.5, 0.5);
        return b.getWorld().spawn(loc, ItemDisplay.class, d -> {
            d.setPersistent(false); // se recrean desde el PDC del chunk al cargarlo
            ItemStack it = new ItemStack(Material.PAPER);
            it.editMeta(meta -> meta.setItemModel(NamespacedKey.fromString(model)));
            d.setItemStack(it);
            d.setTransformation(transform(p.facing, p.axis, p.angle));
        });
    }

    private void spawnDisplays(Block b, Placed p) {
        ModRegistry.BlockDef def = blocks.get(p.block);
        if (def == null) {
            return;
        }
        if (def.model() != null) {
            p.fixed = spawnDisplay(b, def.model(), p);
        }
        if (def.rotorModel() != null) {
            p.rotor = spawnDisplay(b, def.rotorModel(), p);
        }
    }

    private static void removeDisplays(Placed p) {
        if (p.fixed != null) {
            p.fixed.remove();
        }
        if (p.rotor != null) {
            p.rotor.remove();
        }
    }

    // ---------------------------------------------------------------- eventos de Bukkit

    private void queue(String block, JsonObject ev) {
        String modId = block.substring(0, Math.max(0, block.indexOf(':')));
        pending.computeIfAbsent(modId, k -> new JsonArray()).add(ev);
    }

    private static JsonObject event(String type, Pos pos) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.add("pos", pos.json());
        return o;
    }

    private static String face(BlockFace f) {
        return switch (f) {
            case DOWN -> "down";
            case NORTH -> "north";
            case SOUTH -> "south";
            case WEST -> "west";
            case EAST -> "east";
            default -> "up";
        };
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = false)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || e.getClickedBlock() == null) {
            return;
        }
        Block clicked = e.getClickedBlock();
        Player player = e.getPlayer();
        ItemStack hand = e.getItem();
        String modItem = modItemId(hand);
        Pos pos = Pos.of(clicked);
        Placed p = placed.get(pos);

        if (e.getAction() == Action.LEFT_CLICK_BLOCK) {
            if (p != null) {
                e.setCancelled(true);
                // shortcut: rotura instantánea, sin tiempo de minado; agregar progreso si molesta en survival.
                remove(pos, p, player.getGameMode() != GameMode.CREATIVE);
                queue(p.block, event("broken", pos));
            }
            return;
        }
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        if (modItem != null && blocks.containsKey(modItem)) {
            e.setCancelled(true);
            place(player, clicked.getRelative(e.getBlockFace()), e.getBlockFace(), modItem, hand);
        } else if (p != null) {
            e.setCancelled(true);
            JsonObject ev = event("interact", pos);
            ev.addProperty("player", player.getName());
            ev.addProperty("sneaking", player.isSneaking());
            if (hand != null && !hand.getType().isAir()) {
                JsonObject held = new JsonObject();
                held.addProperty("id", modItem != null ? modItem : hand.getType().getKey().toString());
                held.addProperty("count", hand.getAmount());
                ev.add("held", held);
            }
            queue(p.block, ev);
        }
    }

    private void place(Player player, Block target, BlockFace clickedFace, String id, ItemStack hand) {
        if (!target.isReplaceable() || placed.containsKey(Pos.of(target))) {
            return;
        }
        target.setType(Material.BARRIER, false);
        Pos pos = Pos.of(target);
        Placed p = new Placed(id);
        placed.put(pos, p);
        spawnDisplays(target, p);
        if (player.getGameMode() != GameMode.CREATIVE) {
            hand.subtract(1);
        }
        dirtyChunks.add(target.getChunk());
        JsonObject ev = event("placed", pos);
        ev.addProperty("block", id);
        ev.addProperty("face", face(clickedFace));
        ev.addProperty("player", player.getName());
        queue(id, ev);
        if (blocks.get(id).sensesFluid()) {
            fluidDirty.add(pos);
        }
    }

    private void remove(Pos pos, Placed p, boolean drop) {
        removeDisplays(p);
        placed.remove(pos);
        Block b = pos.block();
        if (b == null) {
            return;
        }
        if (b.getType() == Material.BARRIER) {
            b.setType(Material.AIR);
        }
        ModRegistry.BlockDef def = blocks.get(p.block);
        ItemStack it = def == null ? null : stack(def.item(), 1);
        if (drop && it != null) {
            b.getWorld().dropItemNaturally(b.getLocation().add(0.5, 0.5, 0.5), it);
        }
        dirtyChunks.add(b.getChunk());
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent e) {
        load(e.getChunk());
    }

    void loadExistingChunks() {
        for (World w : Bukkit.getWorlds()) {
            for (Chunk c : w.getLoadedChunks()) {
                load(c);
            }
        }
    }

    private void load(Chunk c) {
        String raw = c.getPersistentDataContainer().get(BLOCKS_KEY, PersistentDataType.STRING);
        if (raw == null) {
            return;
        }
        JsonObject all = JsonParser.parseString(raw).getAsJsonObject();
        for (Map.Entry<String, JsonElement> entry : all.entrySet()) {
            String[] xyz = entry.getKey().split(",");
            Pos pos = new Pos(c.getWorld().getName(), Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]), Integer.parseInt(xyz[2]));
            JsonObject rec = entry.getValue().getAsJsonObject();
            Block b = pos.block();
            String id = rec.get("block").getAsString();
            if (placed.containsKey(pos) || b == null || !blocks.containsKey(id)) {
                continue;
            }
            if (b.getType() != Material.BARRIER) {
                dirtyChunks.add(c); // alguien reemplazó la barrera: se olvida el bloque
                continue;
            }
            Placed p = new Placed(id);
            p.data = rec.has("data") && !rec.get("data").isJsonNull() ? rec.get("data").getAsString() : null;
            p.facing = rec.has("facing") ? rec.get("facing").getAsString() : "up";
            placed.put(pos, p);
            spawnDisplays(b, p);
            JsonObject ev = event("loaded", pos);
            ev.addProperty("block", id);
            if (p.data != null) {
                ev.addProperty("data", p.data);
            }
            queue(id, ev);
            if (blocks.get(id).sensesFluid()) {
                fluidDirty.add(pos);
            }
        }
    }

    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent e) {
        Chunk c = e.getChunk();
        if (dirtyChunks.remove(c)) {
            save(c);
        }
        for (Pos pos : new ArrayList<>(placed.keySet())) {
            if (pos.in(c)) {
                Placed p = placed.remove(pos);
                removeDisplays(p);
                queue(p.block, event("unloaded", pos));
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onFlow(BlockFromToEvent e) {
        for (BlockFace f : FACES) {
            Pos n = Pos.of(e.getToBlock().getRelative(f));
            Placed p = placed.get(n);
            if (p != null && blocks.get(p.block).sensesFluid()) {
                fluidDirty.add(n);
            }
        }
    }

    private static String flowing(Block b) {
        for (BlockFace f : FACES) {
            Block n = b.getRelative(f);
            if (n.getType() == Material.WATER && n.getBlockData() instanceof Levelled l && l.getLevel() != 0) {
                return face(f);
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- tick

    void tick() {
        tick++;
        if (tick % 20 == 0) {
            placed.forEach((pos, p) -> {
                if (blocks.get(p.block).sensesFluid()) {
                    fluidDirty.add(pos);
                }
            });
        }
        for (Pos pos : fluidDirty) {
            Placed p = placed.get(pos);
            Block b = pos.block();
            if (p == null || b == null) {
                continue;
            }
            String f = flowing(b);
            if (!p.fluidSent || !Objects.equals(f, p.fluid)) {
                p.fluid = f;
                p.fluidSent = true;
                JsonObject ev = event("fluid", pos);
                if (f != null) {
                    ev.addProperty("flowing", f);
                }
                queue(p.block, ev);
            }
        }
        fluidDirty.clear();

        for (RustMod m : mods) {
            JsonArray events = pending.remove(m.id());
            if (m.active()) {
                apply(m.step(tick, events == null ? new JsonArray() : events));
            }
        }
        animate();
        for (Chunk c : dirtyChunks) {
            save(c);
        }
        dirtyChunks.clear();
    }

    private void withPlaced(JsonObject cmd, BiConsumer<Pos, Placed> fn) {
        Pos pos = Pos.fromJson(cmd.getAsJsonObject("pos"));
        Placed p = placed.get(pos);
        if (p != null) {
            fn.accept(pos, p);
        }
    }

    private void apply(JsonArray cmds) {
        for (JsonElement el : cmds) {
            JsonObject c = el.getAsJsonObject();
            switch (c.get("type").getAsString()) {
                case "orient" -> withPlaced(c, (pos, p) -> {
                    p.facing = c.get("facing").getAsString();
                    if (p.fixed != null) {
                        p.fixed.setTransformation(transform(p.facing, p.axis, 0));
                    }
                    if (p.rotor != null) {
                        p.rotor.setTransformation(transform(p.facing, p.axis, p.angle));
                    }
                    markDirty(pos);
                });
                case "set_rotation" -> withPlaced(c, (pos, p) -> {
                    p.rpm = c.get("rpm").getAsFloat();
                    p.axis = c.get("axis").getAsString();
                    p.nextSend = tick;
                });
                case "break_block" -> withPlaced(c, (pos, p) -> remove(pos, p, c.get("drop").getAsBoolean()));
                case "drop_item" -> {
                    Block b = Pos.fromJson(c.getAsJsonObject("pos")).block();
                    ItemStack it = stack(c.get("item").getAsString(), 1);
                    if (b != null && it != null) {
                        for (int left = c.get("count").getAsInt(); left > 0; left -= it.getMaxStackSize()) {
                            ItemStack part = it.clone();
                            part.setAmount(Math.min(left, it.getMaxStackSize()));
                            b.getWorld().dropItemNaturally(b.getLocation().add(0.5, 1.0, 0.5), part);
                        }
                    }
                }
                case "take_held" -> {
                    Player pl = Bukkit.getPlayerExact(c.get("player").getAsString());
                    if (pl != null && pl.getGameMode() != GameMode.CREATIVE) {
                        pl.getInventory().getItemInMainHand().subtract(c.get("count").getAsInt());
                    }
                }
                case "action_bar" -> {
                    Player pl = Bukkit.getPlayerExact(c.get("player").getAsString());
                    if (pl != null) {
                        pl.sendActionBar(Component.text(c.get("text").getAsString()));
                    }
                }
                case "set_data" -> withPlaced(c, (pos, p) -> {
                    p.data = c.get("data").getAsString();
                    markDirty(pos);
                });
                default -> DrakesMods.LOG.fine("[Mods] comando desconocido: " + c);
            }
        }
    }

    private void markDirty(Pos pos) {
        Block b = pos.block();
        if (b != null) {
            dirtyChunks.add(b.getChunk());
        }
    }

    /** Gira los rotores: un objetivo cada {@code interval} ticks, menos de 120 grados por salto para que el cliente interpole bien. */
    private void animate() {
        for (Placed p : placed.values()) {
            if (p.rotor == null || p.rpm == 0 || tick < p.nextSend) {
                continue;
            }
            float perTick = p.rpm * 0.3f; // rpm * 360 / 60 / 20
            int interval = Math.max(1, Math.min(20, (int) Math.floor(120 / Math.abs(perTick))));
            p.angle = (p.angle + perTick * interval) % 360;
            p.rotor.setInterpolationDelay(0);
            p.rotor.setInterpolationDuration(interval);
            p.rotor.setTransformation(transform(p.facing, p.axis, p.angle));
            p.nextSend = tick + interval;
        }
    }

    private void save(Chunk c) {
        JsonObject all = new JsonObject();
        placed.forEach((pos, p) -> {
            if (pos.in(c)) {
                JsonObject rec = new JsonObject();
                rec.addProperty("block", p.block);
                rec.addProperty("data", p.data);
                rec.addProperty("facing", p.facing);
                all.add(pos.x() + "," + pos.y() + "," + pos.z(), rec);
            }
        });
        if (all.size() == 0) {
            c.getPersistentDataContainer().remove(BLOCKS_KEY);
        } else {
            c.getPersistentDataContainer().set(BLOCKS_KEY, PersistentDataType.STRING, all.toString());
        }
    }
}
