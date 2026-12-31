// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import org.purpurmc.purpur.mods.RustBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * Pegamento de Create ({@code SuperGlueEntity}) sin entidades: cajas de bloques guardadas por dimensión. Dos bloques
 * vecinos están pegados si alguna caja contiene a los dos; el recorrido de la contrapción los lleva juntos.
 * Solo tipos de Minecraft: se copia tal cual al fork.
 */
public final class Glue extends SavedData {
    /** Caja de bloques, {@code min} y {@code max} incluidos. */
    public record Box(BlockPos min, BlockPos max) {
        public static final Codec<Box> CODEC = RecordCodecBuilder.create(i -> i.group(
            BlockPos.CODEC.fieldOf("min").forGetter(Box::min), BlockPos.CODEC.fieldOf("max").forGetter(Box::max)).apply(i, Box::new));

        public static Box span(BlockPos a, BlockPos b) {
            return new Box(BlockPos.min(a, b), BlockPos.max(a, b));
        }

        public boolean contains(BlockPos p) {
            return p.getX() >= min.getX() && p.getY() >= min.getY() && p.getZ() >= min.getZ()
                && p.getX() <= max.getX() && p.getY() <= max.getY() && p.getZ() <= max.getZ();
        }
    }

    private static final Codec<Glue> CODEC = RecordCodecBuilder.create(i -> i.group(
        Box.CODEC.listOf().fieldOf("boxes").forGetter(g -> List.copyOf(g.boxes))).apply(i, Glue::new));
    // shortcut: el pegamento no tiene arreglador de datos propio; se usa el de command storage, que no toca estas claves.
    public static final SavedDataType<Glue> TYPE = new SavedDataType<>(Identifier.fromNamespaceAndPath("drakes", "glue"), Glue::new,
        CODEC, DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

    private final Set<Box> boxes = new LinkedHashSet<>();
    /** Cajas por chunk que tocan (una caja grande está en varios). */
    private final Map<Long, List<Box>> byChunk = new HashMap<>();

    private Glue() {}

    private Glue(List<Box> saved) {
        saved.forEach(this::index);
    }

    public static Glue of(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(TYPE);
    }

    public void add(Box b) {
        if (index(b)) setDirty();
    }

    private boolean index(Box b) {
        if (!boxes.add(b)) return false;
        forChunks(b, k -> byChunk.computeIfAbsent(k, x -> new ArrayList<>()).add(b));
        return true;
    }

    public void remove(Box b) {
        if (!boxes.remove(b)) return;
        forChunks(b, k -> {
            List<Box> l = byChunk.get(k);
            if (l != null && l.remove(b) && l.isEmpty()) byChunk.remove(k);
        });
        setDirty();
    }

    private static void forChunks(Box b, java.util.function.LongConsumer f) {
        for (int x = SectionPos.blockToSectionCoord(b.min.getX()); x <= SectionPos.blockToSectionCoord(b.max.getX()); x++)
            for (int z = SectionPos.blockToSectionCoord(b.min.getZ()); z <= SectionPos.blockToSectionCoord(b.max.getZ()); z++)
                f.accept(ChunkPos.pack(x, z));
    }

    public Collection<Box> boxes() {
        return java.util.Collections.unmodifiableSet(boxes);
    }

    /** Cajas que contienen {@code p}. */
    public List<Box> at(BlockPos p) {
        return byChunk.getOrDefault(ChunkPos.pack(p), List.of()).stream().filter(b -> b.contains(p)).toList();
    }

    /** {@code SuperGlueEntity.isGlued}: la caja que pega {@code a} con su vecino en {@code d}, o null. */
    public Box glued(BlockPos a, Direction d) {
        BlockPos n = a.relative(d);
        for (Box b : byChunk.getOrDefault(ChunkPos.pack(a), List.of()))
            if (b.contains(a) && b.contains(n)) return b;
        return null;
    }

    /**
     * Las cajas que viajan, relativas a {@code origin} ({@code Contraption.removeBlocksFromWorld}): cada una se achica a
     * los bloques levantados que contiene; la que queda de un solo bloque (o de ninguno) se descarta.
     */
    public static ListTag capture(Collection<Box> used, BlockPos origin, Collection<BlockPos> lifted) {
        ListTag out = new ListTag();
        for (Box b : used) {
            BlockPos min = null, max = null;
            for (BlockPos p : lifted) {
                if (!b.contains(p)) continue;
                min = min == null ? p : BlockPos.min(min, p);
                max = max == null ? p : BlockPos.max(max, p);
            }
            if (min == null || min.equals(max)) continue;
            BlockPos a = min.subtract(origin), z = max.subtract(origin);
            out.add(new IntArrayTag(new int[] {a.getX(), a.getY(), a.getZ(), z.getX(), z.getY(), z.getZ()}));
        }
        return out;
    }

    // ------------------------------------------------------------------ el ítem: clics y resaltado

    /** Ítems con {@code glue} (los anota cada {@code Registration}). */
    public static final Set<Item> ITEMS = new HashSet<>();
    /** Colores de Create ({@code SuperGlueSelectionHandler}): cajas y primera esquina. */
    private static final long PASSIVE = 0xFF4D9162L, HIGHLIGHT = 0xFF68C586L;

    private record Corner(ResourceKey<Level> world, BlockPos pos) {}

    private static final Map<UUID, Corner> FIRST = new HashMap<>();
    /** Último resaltado mandado (se reenvía solo si cambia); débil: el jugador que se va no queda. */
    private static final Map<ServerPlayer, String> SENT = new WeakHashMap<>();
    /** Jugadores que hicieron clic: su resaltado sale en el próximo tick, sin esperar la ronda de 10. */
    private static final Set<UUID> DIRTY = new HashSet<>();

    /**
     * Clic derecho con el pegamento en la cara {@code face} de {@code pos}: primera esquina, o pega la caja hasta ella
     * (gasta un uso); agachado, cancela. false = no es del pegamento: la cara pegable de un chasis del mod, que hace lo
     * de la bola de slime ({@code AbstractChassisBlock}) y la maneja el mod.
     */
    public static boolean use(ServerLevel level, ServerPlayer player, BlockPos pos, Direction face) {
        if (level.getBlockEntity(pos) instanceof RustBlockEntity be && be.chassisReach() instanceof ContraptionWalk.ChassisReach ch
                && ("radial".equals(ch.kind()) ? face.getAxis() != ch.axis() : face.getAxis() == ch.axis())) {
            return false;
        }
        UUID id = player.getUUID();
        DIRTY.add(id);
        Corner first = FIRST.get(id);
        if (player.isShiftKeyDown()) {
            if (FIRST.remove(id) != null) player.sendOverlayMessage(Component.literal("Selección cancelada"));
        } else if (first == null || !first.world().equals(level.dimension()) || first.pos().equals(pos)) {
            // El mismo bloque otra vez no pega nada (`searchGlueGroup` con un bloque): se vuelve a marcar, sin gastar.
            FIRST.put(id, new Corner(level.dimension(), pos.immutable()));
            player.sendOverlayMessage(Component.literal("Primer bloque: elegí el otro extremo"));
        } else if (!first.pos().closerThan(pos, 25)) {
            player.sendOverlayMessage(Component.literal("Muy lejos del primer bloque"));
        } else {
            FIRST.remove(id);
            of(level).add(Box.span(first.pos(), pos));
            player.getMainHandItem().hurtAndBreak(1, player, EquipmentSlot.MAINHAND);
            player.sendOverlayMessage(Component.literal("Pegado"));
        }
        return true;
    }

    /** Clic izquierdo con el pegamento: quita la caja más chica que contiene {@code pos}. */
    public static void attack(ServerLevel level, ServerPlayer player, BlockPos pos) {
        Glue g = of(level);
        g.at(pos).stream().min(Comparator.comparingLong(Glue::volume)).ifPresent(b -> {
            g.remove(b);
            DIRTY.add(player.getUUID());
            player.sendOverlayMessage(Component.literal("Pegamento quitado"));
        });
    }

    private static long volume(Box b) {
        return (long) (b.max.getX() - b.min.getX() + 1) * (b.max.getY() - b.min.getY() + 1) * (b.max.getZ() - b.min.getZ() + 1);
    }

    /** Cada 10 ticks (o enseguida tras un clic): a quien tiene el pegamento en la mano, las cajas cercanas, si cambiaron. */
    public static void tick(MinecraftServer server, ContraptionHost.Out out) {
        boolean round = server.getTickCount() % 10 == 0;
        if (ITEMS.isEmpty() || (!round && DIRTY.isEmpty() && FIRST.isEmpty())) return;
        // Quien se fue pierde la primera esquina (en Create vive en el cliente).
        FIRST.keySet().removeIf(id -> server.getPlayerList().getPlayer(id) == null);
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            Item held = p.getMainHandItem().getItem();
            if (!ITEMS.contains(held)) {
                // `SuperGlueSelectionHandler.tick`: soltar el pegamento cancela la primera esquina.
                if (FIRST.remove(p.getUUID()) != null) p.sendOverlayMessage(Component.literal("Selección cancelada"));
                continue;
            }
            if (!round && !DIRTY.contains(p.getUUID())) continue;
            String json = highlight(p, held, out);
            if (!json.equals(SENT.put(p, json))) out.highlight(p, json);
        }
        DIRTY.clear();
    }

    /** {@code {item, boxes:[{pos, to, color}]}}: cajas a menos de 32 bloques (16 en altura) y la primera esquina. */
    private static String highlight(ServerPlayer p, Item held, ContraptionHost.Out out) {
        ServerLevel level = p.level();
        Glue g = of(level);
        BlockPos c = p.blockPosition();
        Set<Box> near = new LinkedHashSet<>();
        int cx = SectionPos.blockToSectionCoord(c.getX()), cz = SectionPos.blockToSectionCoord(c.getZ());
        for (int dx = -2; dx <= 2; dx++)
            for (int dz = -2; dz <= 2; dz++)
                for (Box b : g.byChunk.getOrDefault(ChunkPos.pack(cx + dx, cz + dz), List.of()))
                    if (b.max.getX() >= c.getX() - 32 && b.min.getX() <= c.getX() + 32 && b.max.getZ() >= c.getZ() - 32
                        && b.min.getZ() <= c.getZ() + 32 && b.max.getY() >= c.getY() - 16 && b.min.getY() <= c.getY() + 16) near.add(b);
        JsonArray boxes = new JsonArray();
        for (Box b : near) boxes.add(json(level, b.min, b.max, PASSIVE, out));
        Corner f = FIRST.get(p.getUUID());
        if (f != null && f.world().equals(level.dimension())) boxes.add(json(level, f.pos(), f.pos(), HIGHLIGHT, out));
        JsonObject o = new JsonObject();
        o.addProperty("item", BuiltInRegistries.ITEM.getKey(held).toString());
        o.add("boxes", boxes);
        return o.toString();
    }

    private static JsonObject json(ServerLevel level, BlockPos min, BlockPos max, long color, ContraptionHost.Out out) {
        JsonObject b = new JsonObject();
        b.add("pos", out.event("glue", level, min).get("pos"));
        b.add("to", out.event("glue", level, max).get("pos"));
        b.addProperty("color", color);
        return b;
    }

    /** Vuelven al mundo las cajas de {@link #capture}, giradas y corridas como los bloques. */
    public static void place(ServerLevel level, ListTag saved, ContraptionTransform t) {
        if (saved.isEmpty()) return;
        Glue g = of(level);
        for (int i = 0; i < saved.size(); i++) {
            int[] c = saved.getIntArray(i).orElse(null);
            if (c == null || c.length != 6) continue;
            g.add(Box.span(t.apply(new BlockPos(c[0], c[1], c[2])), t.apply(new BlockPos(c[3], c[4], c[5]))));
        }
    }
}
