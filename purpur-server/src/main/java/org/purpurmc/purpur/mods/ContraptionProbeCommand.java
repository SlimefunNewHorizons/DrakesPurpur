package org.purpurmc.purpur.mods;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.purpurmc.purpur.mods.contraption.Lifter;
import org.purpurmc.purpur.mods.contraption.ProbeScene;

/**
 * {@code /contraption probe time|nbt write|nbt check x y z}: sonda de factibilidad del hito 7 (solo operadores).
 * Mide levantar y poner la escena de "Tiempos" y la ida y vuelta de 8 MiB en una entidad de bloque.
 */
final class ContraptionProbeCommand extends Command {
    ContraptionProbeCommand() {
        super("contraption", "Sonda del hito 7 (contraptions)", "/contraption probe <time|nbt write|nbt check> <x> <y> <z> | /contraption probe host <x> <y> <z> [n] [mods]"
            + " | /contraption probe <door|stuck|save|boom> <x> <y> <z>", List.of());
    }

    @Override
    public boolean execute(CommandSender sender, String label, String[] args) {
        if (!sender.isOp()) {
            sender.sendMessage("Solo operadores.");
            return true;
        }
        try {
            if (args.length == 5 && args[0].equals("probe") && args[1].equals("time")) {
                time(sender, level(sender), pos(args, 2));
            } else if (args.length >= 5 && args.length <= 7 && args[0].equals("probe") && args[1].equals("host")) {
                int n = args.length >= 6 ? Integer.parseInt(args[5]) : 979;
                int mods = args.length == 7 ? Integer.parseInt(args[6]) : 0;
                if (n < 1 || n > 979 || mods < 0 || mods > 64) sender.sendMessage(getUsage() + " (n entre 1 y 979, mods entre 0 y 64)");
                else host(sender, level(sender), pos(args, 2), n, mods);
            } else if (args.length == 5 && args[0].equals("probe") && List.of("door", "stuck", "save", "boom").contains(args[1])) {
                ServerLevel level = level(sender);
                BlockPos p = pos(args, 2);
                switch (args[1]) {
                    case "door" -> door(sender, level, p);
                    case "stuck" -> stuck(sender, level, p);
                    case "save" -> save(sender, level, p);
                    default -> boom(sender, level, p);
                }
            } else if (args.length == 6 && args[0].equals("probe") && args[1].equals("nbt") && args[2].equals("write")) {
                write(sender, level(sender), pos(args, 3));
            } else if (args.length == 6 && args[0].equals("probe") && args[1].equals("nbt") && args[2].equals("check")) {
                check(sender, level(sender), pos(args, 3));
            } else {
                sender.sendMessage(getUsage());
            }
        } catch (RuntimeException e) {
            DrakesMods.LOG.log(java.util.logging.Level.SEVERE, "[contraption-probe] falló", e);
            sender.sendMessage("Falló: " + e);
        }
        return true;
    }

    private static BlockPos pos(String[] a, int i) {
        return new BlockPos(Integer.parseInt(a[i]), Integer.parseInt(a[i + 1]), Integer.parseInt(a[i + 2]));
    }

    private static ServerLevel level(CommandSender s) {
        var world = s instanceof Player p ? p.getWorld() : Bukkit.getWorlds().get(0);
        return ((org.bukkit.craftbukkit.CraftWorld) world).getHandle();
    }

    private static void say(CommandSender sender, String line) {
        DrakesMods.LOG.info(line);
        sender.sendMessage(line);
    }

    private static void time(CommandSender sender, ServerLevel level, BlockPos origin) {
        List<BlockPos> blocks = ProbeScene.build(level, origin);
        for (int i = 0; i < 3; i++) {
            long t0 = System.nanoTime();
            CompoundTag st = Lifter.capture(level, origin, blocks, java.util.Map.of());
            Lifter.remove(level, blocks, b -> false, q -> {});
            long t1 = System.nanoTime();
            Lifter.place(level, st, new org.purpurmc.purpur.mods.contraption.ContraptionTransform(origin, net.minecraft.core.Direction.Axis.Y, 0, net.minecraft.core.Direction.UP, 0), null, null, b -> false, (q, n) -> {});
            long t2 = System.nanoTime();
            say(sender, String.format(java.util.Locale.ROOT, "[contraption-time] lift=%.2f place=%.2f", (t1 - t0) / 1e6, (t2 - t1) / 1e6));
        }
    }

    private static com.google.gson.JsonObject jpos(BlockPos p) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("world", "minecraft:overworld");
        o.addProperty("x", p.getX());
        o.addProperty("y", p.getY());
        o.addProperty("z", p.getZ());
        return o;
    }

    /**
     * {@code probe host x y z}: la misma escena con n bloques (por defecto 979, de 1 a 979; slime y cofres llenos, esquina en x y z) armada y
     * soltada ocho veces por {@code ContraptionHost}, con un rodamiento de create_rs en x-1. Imprime
     * {@code [contraption-host-time]}. No cambia ninguna configuración del server; deja el lugar vacío.
     */
    private static final ModRegistry.ContraptionRules RULES = new ModRegistry.ContraptionRules(List.of(),
        List.of("minecraft:torch", "minecraft:wall_torch"), 979, 64, 16, List.of());

    /** El motivo de la última respuesta que el host encoló (null = armó o soltó). */
    private static final String[] LAST_REASON = new String[1];

    /** El {@code Out} de la sonda: no manda nada a create_rs (los ids no son suyos). */
    private static final org.purpurmc.purpur.mods.contraption.ContraptionHost.Out SILENT = new org.purpurmc.purpur.mods.contraption.ContraptionHost.Out() {
        @Override
        public com.google.gson.JsonObject event(String type, net.minecraft.world.level.Level l, BlockPos p) {
            return new com.google.gson.JsonObject();
        }

        @Override
        public void queue(String modId, com.google.gson.JsonObject ev) {
            LAST_REASON[0] = ev.has("reason") && !ev.get("reason").isJsonNull() ? ev.get("reason").getAsString() : null;
        }

        @Override
        public void loading(net.minecraft.world.level.Level l, BlockPos p, String data) {}

        @Override
        public void sendList(net.minecraft.server.level.ServerPlayer player, long controller, int version, byte[] list) {}
    };

    private static Block bearingOrNull(CommandSender sender, String tag) {
        Block bearing = BuiltInRegistries.BLOCK.getValue(Identifier.parse("create:mechanical_bearing"));
        if (bearing == Blocks.AIR) say(sender, "[" + tag + "] falló: create:mechanical_bearing no está registrado (falta el mod create_rs)");
        return bearing == Blocks.AIR ? null : bearing;
    }

    private static com.google.gson.JsonObject assembleCmd(BlockPos c, int id, String kind, String dir, BlockPos start) {
        com.google.gson.JsonObject a = new com.google.gson.JsonObject();
        a.addProperty("type", "assemble");
        a.add("pos", jpos(c));
        a.addProperty("kind", kind);
        a.addProperty("block", "create:mechanical_bearing");
        a.addProperty("id", id);
        a.add("origin", jpos(c));
        a.addProperty("dir", dir);
        a.add("start", jpos(start));
        return a;
    }

    private static com.google.gson.JsonObject disassembleCmd(BlockPos c, int id) {
        com.google.gson.JsonObject d = new com.google.gson.JsonObject();
        d.addProperty("type", "disassemble");
        d.add("pos", jpos(c));
        d.addProperty("id", id);
        d.addProperty("shift", 0);
        d.addProperty("quarter_turns", 0);
        d.addProperty("axis", "x");
        return d;
    }

    /** Sin create_rs que confirme los datos: la sonda borra lo que el host deja esperando ({@code drakes_moved}). */
    private static void confirmMoved(ServerLevel level, List<BlockPos> blocks) {
        for (BlockPos p : blocks) {
            if (shaft(level, p) instanceof RustBlockEntity be) be.moved = null;
        }
    }

    private static void clearArea(ServerLevel level, BlockPos a, BlockPos b) {
        for (BlockPos p : BlockPos.betweenClosed(a, b)) {
            if (level.getBlockEntity(p) instanceof net.minecraft.world.level.block.entity.ChestBlockEntity ch) ch.clearContent();
            level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        }
    }

    /**
     * {@code probe door x y z}: cuatro pistones (controladores de prueba, como los GameTests del host) de 64 bloques de slime cada
     * uno, pedidos en el mismo tick: el host arma uno por tick (presupuesto) y los demás esperan; después se arman los que
     * faltan, uno por tick. Sin umbral: imprime {@code [contraption-door]}.
     */
    private static void door(CommandSender sender, ServerLevel level, BlockPos s) {
        Block bearing = bearingOrNull(sender, "contraption-door");
        if (bearing == null) return;
        List<BlockPos> ctrls = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            BlockPos c = s.offset(0, 0, i * 6);
            ctrls.add(c);
            level.setBlock(c, bearing.defaultBlockState().setValue(RustBlock.FACING, net.minecraft.core.Direction.EAST), Block.UPDATE_ALL);
            for (BlockPos p : BlockPos.betweenClosed(c.offset(1, 0, 0), c.offset(4, 3, 3))) {
                level.setBlock(p, Blocks.SLIME_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            }
        }
        java.util.function.IntPredicate armed = i -> shaft(level, ctrls.get(i)) instanceof RustBlockEntity be && be.contraption().structure != null;
        java.util.function.IntConsumer ask = i -> {
            com.google.gson.JsonObject a = assembleCmd(ctrls.get(i), 100 + i, "piston", "east", ctrls.get(i).east());
            com.google.gson.JsonObject line = new com.google.gson.JsonObject();
            line.addProperty("dir", "east");
            line.addProperty("len", 4);
            line.addProperty("immovable", "fail");
            a.add("line", line);
            a.addProperty("motion", "east");
            org.purpurmc.purpur.mods.contraption.ContraptionHost.assemble(level, a, "create", RULES, SILENT);
        };
        long t0 = System.nanoTime();
        List<String> reasons = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ask.accept(i);
            reasons.add(String.valueOf(LAST_REASON[0]));
        }
        long t1 = System.nanoTime();
        int sameTick = (int) java.util.stream.IntStream.range(0, 4).filter(armed).count();
        org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(SILENT);
        StringBuilder later = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            if (armed.test(i)) continue;
            if (shaft(level, ctrls.get(i)) instanceof RustBlockEntity be) be.contraption().lastAssemble = Long.MIN_VALUE / 2;
            long a0 = System.nanoTime();
            ask.accept(i);
            later.append(String.format(java.util.Locale.ROOT, " %.2f", (System.nanoTime() - a0) / 1e6));
            org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(SILENT);
        }
        int total = (int) java.util.stream.IntStream.range(0, 4).filter(armed).count();
        long t2 = System.nanoTime();
        for (int i = 0; i < 4; i++) {
            org.purpurmc.purpur.mods.contraption.ContraptionHost.disassemble(level, disassembleCmd(ctrls.get(i), 200 + i), "create", RULES, SILENT);
            org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(SILENT);
        }
        long t3 = System.nanoTime();
        say(sender, String.format(java.util.Locale.ROOT,
            "[contraption-door] 4 pistones x 64 pedidos en un tick: armados en ese tick=%d (%.2f ms, respuestas %s); los demás, uno por tick:%s ms; armados=%d; soltar los 4=%.2f ms",
            sameTick, (t1 - t0) / 1e6, reasons, later, total, (t3 - t2) / 1e6));
        clearArea(level, s, s.offset(4, 3, 21));
    }

    /**
     * {@code probe stuck x y z}: un pistón trabado (la antorcha de la piedra entraría en bedrock) reintenta ocho veces; cada
     * intento solo recorre. Sin umbral: imprime {@code [contraption-stuck]}.
     */
    private static void stuck(CommandSender sender, ServerLevel level, BlockPos c) {
        Block bearing = bearingOrNull(sender, "contraption-stuck");
        if (bearing == null) return;
        BlockPos start = c.east();
        level.setBlock(c, bearing.defaultBlockState().setValue(RustBlock.FACING, net.minecraft.core.Direction.EAST), Block.UPDATE_ALL);
        level.setBlock(start, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
        level.setBlock(start.east(), Blocks.WALL_TORCH.defaultBlockState()
            .setValue(net.minecraft.world.level.block.WallTorchBlock.FACING, net.minecraft.core.Direction.EAST), Block.UPDATE_ALL);
        level.setBlock(start.east().north(), Blocks.BEDROCK.defaultBlockState(), Block.UPDATE_ALL);
        double worst = 0;
        String reason = null;
        for (int i = 0; i < 8; i++) {
            com.google.gson.JsonObject a = assembleCmd(c, 300 + i, "piston", "east", start);
            com.google.gson.JsonObject line = new com.google.gson.JsonObject();
            line.addProperty("dir", "north");
            line.addProperty("len", 1);
            line.addProperty("immovable", "stop");
            a.add("line", line);
            long t0 = System.nanoTime();
            org.purpurmc.purpur.mods.contraption.ContraptionHost.assemble(level, a, "create", RULES, SILENT);
            worst = Math.max(worst, (System.nanoTime() - t0) / 1e6);
            reason = LAST_REASON[0];
            org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(SILENT);
            if (shaft(level, c) instanceof RustBlockEntity be) be.contraption().lastAssemble = Long.MIN_VALUE / 2;
        }
        say(sender, String.format(java.util.Locale.ROOT, "[contraption-stuck] 8 reintentos de un pistón trabado, uno por tick: peor=%.2f ms (respuesta %s, la piedra %s)",
            worst, reason, level.getBlockState(start).is(Blocks.STONE) ? "quedó" : "se levantó"));
        clearArea(level, c, start.east());
        level.setBlock(start.east().north(), Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
    }

    /**
     * {@code probe save x y z}: la escena de 979 bloques armada; mide guardar la entidad del controlador con la estructura
     * (NBT completo y comprimido, lo que pesa al guardar su chunk). Sin umbral: imprime {@code [contraption-save]}.
     */
    private static void save(CommandSender sender, ServerLevel level, BlockPos s) {
        Block bearing = bearingOrNull(sender, "contraption-save");
        if (bearing == null) return;
        BlockPos c = s.west();
        List<BlockPos> scene = ProbeScene.buildGlued(level, s, 979);
        level.setBlock(c, bearing.defaultBlockState().setValue(RustBlock.FACING, net.minecraft.core.Direction.EAST), Block.UPDATE_ALL);
        org.purpurmc.purpur.mods.contraption.ContraptionHost.assemble(level, assembleCmd(c, 400, "bearing", "east", s), "create", RULES, SILENT);
        org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(SILENT);
        RustBlockEntity be = shaft(level, c);
        if (be == null || be.contraption().structure == null) {
            say(sender, "[contraption-save] falló: no armó");
        } else {
            double worst = 0;
            int bytes = 0;
            for (int i = 0; i < 4; i++) {
                long t0 = System.nanoTime();
                CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                try {
                    net.minecraft.nbt.NbtIo.writeCompressed(tag, buf);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                worst = Math.max(worst, (System.nanoTime() - t0) / 1e6);
                bytes = buf.size();
            }
            say(sender, String.format(java.util.Locale.ROOT, "[contraption-save] controlador con %d bloques: peor=%.2f ms, %d bytes comprimidos",
                scene.size(), worst, bytes));
            org.purpurmc.purpur.mods.contraption.ContraptionHost.disassemble(level, disassembleCmd(c, 401), "create", RULES, SILENT);
            org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(SILENT);
        }
        clearArea(level, s, s.offset(15, 7, 7));
        level.setBlock(c, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
    }

    /**
     * {@code probe boom x y z}: cuatro rodamientos con una columna de 8 slime armada cada uno; una explosión los quita a los
     * cuatro y el host suelta sus estructuras. Sin umbral: imprime {@code [contraption-boom]}.
     */
    private static void boom(CommandSender sender, ServerLevel level, BlockPos s) {
        Block bearing = bearingOrNull(sender, "contraption-boom");
        if (bearing == null) return;
        List<BlockPos> ctrls = List.of(s, s.east(2), s.south(2), s.offset(2, 0, 2));
        int armed = 0;
        for (int i = 0; i < 4; i++) {
            BlockPos c = ctrls.get(i);
            level.setBlock(c, bearing.defaultBlockState().setValue(RustBlock.FACING, net.minecraft.core.Direction.UP), Block.UPDATE_ALL);
            for (int y = 1; y <= 8; y++) level.setBlock(c.above(y), Blocks.SLIME_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            org.purpurmc.purpur.mods.contraption.ContraptionHost.assemble(level, assembleCmd(c, 500 + i, "bearing", "up", c.above()), "create", RULES, SILENT);
            if (shaft(level, c) instanceof RustBlockEntity be && be.contraption().structure != null) armed++;
            org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(SILENT); // el host arma uno por tick
        }
        // Una TNT como fuente (sin entidad, Paper no arma el evento de la explosión).
        var tnt = new net.minecraft.world.entity.item.PrimedTnt(level, s.getX() + 1.5, s.getY() + 0.5, s.getZ() + 1.5, null);
        long t0 = System.nanoTime();
        level.explode(tnt, s.getX() + 1.5, s.getY() + 0.5, s.getZ() + 1.5, 6f, net.minecraft.world.level.Level.ExplosionInteraction.TNT);
        long t1 = System.nanoTime();
        org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(SILENT);
        long gone = ctrls.stream().filter(c -> !(level.getBlockEntity(c) instanceof RustBlockEntity)).count();
        long back = ctrls.stream().filter(c -> level.getBlockState(c.above(4)).is(Blocks.SLIME_BLOCK)).count();
        say(sender, String.format(java.util.Locale.ROOT, "[contraption-boom] armados=%d quitados=%d estructuras de vuelta=%d explosión=%.2f ms",
            armed, gone, back, (t1 - t0) / 1e6));
        clearArea(level, s.offset(-3, -3, -3), s.offset(5, 9, 5));
        for (net.minecraft.world.entity.item.ItemEntity e : level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
            new net.minecraft.world.phys.AABB(s).inflate(12))) e.discard();
    }

    private static void host(CommandSender sender, ServerLevel level, BlockPos s, int n, int mods) {
        Block bearing = BuiltInRegistries.BLOCK.getValue(Identifier.parse("create:mechanical_bearing"));
        if (bearing == Blocks.AIR) {
            say(sender, "[contraption-host-time] falló: create:mechanical_bearing no está registrado (falta el mod create_rs)");
            return;
        }
        BlockPos c = s.west();
        List<BlockPos> scene = ProbeScene.buildGlued(level, s, n);
        // Bloques del mod en la escena (ejes bajo los cofres, pegados al slime), como la escena del spec con 64.
        Block shaftBlock = BuiltInRegistries.BLOCK.getValue(Identifier.parse("create:shaft"));
        List<BlockPos> modBlocks = scene.stream()
            .filter(p -> (p.getX() - s.getX()) % 2 == 0 && (p.getZ() - s.getZ()) % 2 == 0 && (p.getY() - s.getY() == 5 || p.getY() - s.getY() == 4))
            .limit(mods).toList();
        for (BlockPos p : modBlocks) level.setBlock(p, shaftBlock.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        long chests = scene.stream().filter(p -> level.getBlockEntity(p) instanceof net.minecraft.world.level.block.entity.ChestBlockEntity).count();
        level.setBlock(c, bearing.defaultBlockState().setValue(RustBlock.FACING, net.minecraft.core.Direction.EAST), Block.UPDATE_ALL);
        var rules = RULES;
        var out = new org.purpurmc.purpur.mods.contraption.ContraptionHost.Out() {
            @Override
            public com.google.gson.JsonObject event(String type, net.minecraft.world.level.Level l, BlockPos p) {
                return new com.google.gson.JsonObject();
            }

            @Override
            public void queue(String modId, com.google.gson.JsonObject ev) {}

            @Override
            public void loading(net.minecraft.world.level.Level l, BlockPos p, String data) {}

            @Override
            public void sendList(net.minecraft.server.level.ServerPlayer player, long controller, int version, byte[] list) {}
        };
        double worstArm = 0, worstRel = 0; // regla del spec: la peor ronda sin contar la primera
        for (int round = 1; round <= 8; round++) {
            com.google.gson.JsonObject a = new com.google.gson.JsonObject();
            a.addProperty("type", "assemble");
            a.add("pos", jpos(c));
            a.addProperty("kind", "bearing");
            a.addProperty("block", "create:mechanical_bearing");
            a.addProperty("id", round * 2);
            a.add("origin", jpos(s));
            a.addProperty("dir", "east");
            a.add("start", jpos(s));
            long t0 = System.nanoTime();
            org.purpurmc.purpur.mods.contraption.ContraptionHost.assemble(level, a, "create", rules, out);
            long t1 = System.nanoTime();
            long[] armPh = org.purpurmc.purpur.mods.contraption.ContraptionHost.PHASES.clone();
            org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(out);
            com.google.gson.JsonObject d = new com.google.gson.JsonObject();
            d.addProperty("type", "disassemble");
            d.add("pos", jpos(c));
            d.addProperty("id", round * 2 + 1);
            d.addProperty("shift", 0);
            d.addProperty("quarter_turns", 0);
            d.addProperty("axis", "x");
            long t2 = System.nanoTime();
            org.purpurmc.purpur.mods.contraption.ContraptionHost.disassemble(level, d, "create", rules, out);
            long t3 = System.nanoTime();
            long[] relPh = org.purpurmc.purpur.mods.contraption.ContraptionHost.PHASES.clone();
            org.purpurmc.purpur.mods.contraption.ContraptionHost.endTick(out);
            confirmMoved(level, modBlocks);
            if (shaft(level, c) != null) shaft(level, c).contraption().lastAssemble = Long.MIN_VALUE / 2;
            say(sender, String.format(java.util.Locale.ROOT, "[contraption-host-time] ronda %d: arma=%.2f suelta=%.2f ms (bloques=%d, del mod=%d)",
                round, (t1 - t0) / 1e6, (t3 - t2) / 1e6, scene.size(), modBlocks.size()));
            StringBuilder ph = new StringBuilder("[contraption-host-phases] ronda " + round + ":");
            for (int i = 0; i < org.purpurmc.purpur.mods.contraption.ContraptionHost.PHASE_NAMES.length; i++) {
                ph.append(String.format(java.util.Locale.ROOT, " %s=%.2f", org.purpurmc.purpur.mods.contraption.ContraptionHost.PHASE_NAMES[i], (i < 7 ? armPh[i] : relPh[i]) / 1e6));
            }
            say(sender, ph + " ms");
            if (round > 1) {
                worstArm = Math.max(worstArm, (t1 - t0) / 1e6);
                worstRel = Math.max(worstRel, (t3 - t2) / 1e6);
            }
        }
        say(sender, String.format(java.util.Locale.ROOT, "[contraption-host-time] peor ronda sin la primera: arma=%.2f suelta=%.2f ms", worstArm, worstRel));
        long items = 0;
        for (BlockPos p : scene) {
            if (level.getBlockEntity(p) instanceof net.minecraft.world.level.block.entity.ChestBlockEntity ch) {
                for (int i = 0; i < ch.getContainerSize(); i++) items += ch.getItem(i).getCount();
                ch.clearContent();
            }
            level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        }
        level.setBlock(c, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        say(sender, "[contraption-host-time] ítems en los cofres al final: " + items + " (esperados " + chests * 27 * 64 + ")");
    }

    private static RustBlockEntity shaft(ServerLevel level, BlockPos pos) {
        return level.getBlockEntity(pos) instanceof RustBlockEntity be ? be : null;
    }

    private static void write(CommandSender sender, ServerLevel level, BlockPos pos) {
        Block shaft = BuiltInRegistries.BLOCK.getValue(Identifier.parse("create:shaft"));
        if (shaft == Blocks.AIR) {
            say(sender, "[contraption-nbt] write falló: create:shaft no está registrado (falta el mod create_rs)");
            return;
        }
        level.setBlock(pos, shaft.defaultBlockState(), Block.UPDATE_ALL);
        RustBlockEntity be = shaft(level, pos);
        if (be == null) {
            say(sender, "[contraption-nbt] write falló: el eje no tiene entidad de bloque");
            return;
        }
        CompoundTag t = new CompoundTag();
        t.put("bytes", ProbeScene.bigNbt());
        be.structure(t);
        say(sender, "[contraption-nbt] write ok");
    }

    private static void check(CommandSender sender, ServerLevel level, BlockPos pos) {
        RustBlockEntity be = shaft(level, pos);
        ListTag got = be == null || be.structure() == null ? null : be.structure().getListOrEmpty("bytes");
        say(sender, "[contraption-nbt] check " + (got != null && ProbeScene.isBigNbt(got) ? "igual" : "distinto"));
    }
}
