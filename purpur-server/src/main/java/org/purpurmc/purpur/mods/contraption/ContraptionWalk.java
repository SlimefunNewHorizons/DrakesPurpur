// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.purpurmc.purpur.mods.ModRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DiodeBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.RedstoneWallTorchBlock;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.WoolCarpetBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BellAttachType;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.material.PushReaction;

/**
 * Recorrido de la estructura (port de {@code Contraption.searchMovedStructure} y {@code moveBlock}, de las reglas de
 * apego de {@code BlockMovementChecksImpl} y de {@code PistonContraption.addToInitialFrontier}): bloques de vanilla y del
 * mod (con sus grupos, como {@code moveBelt} y {@code captureMultiblock}); sin chasis ni pegamento todavía. Solo tipos
 * de Minecraft y de Java: se copia tal cual al fork. Opera sobre {@link BlockGetter} para poder probarlo con un mapa.
 */
public final class ContraptionWalk {
    private ContraptionWalk() {}

    private static final Direction[] DIRS = Direction.values(); // values() copia el arreglo en cada llamada

    /**
     * {@code controller} no se recorre; {@code origin} lo usa quien captura (aquí no se mira); {@code dir} es la
     * dirección forzada (null en el rodamiento); {@code start} (puede ser null) es el primer bloque; con
     * {@code lineDir} (null = sin línea) se suman hasta {@code lineLen} bloques en línea desde {@code start}, y
     * {@code lineFails} hace que un bloque inamovible en la línea falle en vez de cortarla. {@code busy}: bloques del
     * mod con un pedido abierto ({@code Cmd::Assemble.busy}); tocar uno responde "esperando".
     */
    public record Request(BlockPos controller, BlockPos origin, Direction dir, BlockPos start, Direction lineDir, int lineLen,
            boolean lineFails, List<Always> always, Set<BlockPos> busy) {
        public Request(BlockPos controller, BlockPos origin, Direction dir, BlockPos start, Direction lineDir, int lineLen,
                boolean lineFails, List<Always> always) {
            this(controller, origin, dir, start, lineDir, lineLen, lineFails, always, Set.of());
        }
    }

    /**
     * Lo que el recorrido sabe de los bloques del mod (el host lo lee de sus entidades de bloque): un controlador armado
     * no se mueve; {@code group}, las posiciones de su grupo (cinta o columna de tanques, {@code host_info}), vacío si
     * no tiene; {@code waiting}, volvió de una estructura y todavía no llegó su {@code SetData} ({@code moved}).
     */
    public interface ModBlocks {
        boolean isMod(BlockState s);

        default boolean armed(BlockPos p) {
            return false;
        }

        default List<BlockPos> group(BlockPos p) {
            return List.of();
        }

        default boolean waiting(BlockPos p) {
            return false;
        }

        /** Alcance del chasis en {@code p} ({@code host_info.chassis}), o null si no es un chasis. */
        default ChassisReach chassis(BlockPos p) {
            return null;
        }

        /** La caja de pegamento que une {@code p} con su vecino en {@code d} ({@code SuperGlueEntity.isGlued}), o null. */
        default Glue.Box glued(BlockPos p, Direction d) {
            return null;
        }
    }

    /**
     * Chasis de create-rs: {@code kind} es {@code linear}, {@code secondary} o {@code radial}; {@code axis}, su eje;
     * {@code sticky}, las caras pegajosas en el mundo; {@code range}, el alcance en bloques.
     */
    public record ChassisReach(String kind, Direction.Axis axis, int range, Set<Direction> sticky) {}

    /** Bloque del mod que viaja: se levanta si {@code lift}; si no, solo se dibuja (estado virtual con FACING). */
    public record Always(BlockPos pos, String block, Direction facing, boolean lift) {}

    /**
     * {@code sails}: bloques levantados que cuentan como vela ({@code ContraptionRules.sails}); {@code contacts}: los levantados
     * que cumplen {@code ContraptionRules.contacts} con {@code FACING} horizontal (el contacto de la cabina del ascensor);
     * {@code glue}: las cajas de pegamento que unieron bloques ({@code glueToRemove}), salen del mundo al armar.
     */
    public record Walk(List<BlockPos> lift, Map<BlockPos, BlockState> virtual, String reason, int sails, List<BlockPos> contacts,
            Set<Glue.Box> glue) {
        public Walk(List<BlockPos> lift, Map<BlockPos, BlockState> virtual, String reason) {
            this(lift, virtual, reason, 0, List.of(), Set.of());
        }
    }

    /** Corta el recorrido con el motivo (como {@code AssemblyException}). */
    private static final class Fail extends Exception {
        Fail(String reason) {
            super(reason, null, false, false);
        }
    }

    public static Walk walk(BlockGetter level, Predicate<BlockPos> loaded, ModBlocks mods, Request req,
            ModRegistry.ContraptionRules rules) {
        try {
            return new Ctx(level, loaded, mods, req, rules).run();
        } catch (Fail f) {
            return new Walk(List.of(), Map.of(), f.getMessage());
        }
    }

    /** Ids o etiquetas ({@code #ns:tag}) como un predicado sobre el estado. */
    static Predicate<BlockState> matcher(List<String> entries) {
        Set<String> ids = new HashSet<>();
        List<TagKey<Block>> tags = new ArrayList<>();
        for (String e : entries) {
            if (e.startsWith("#")) tags.add(TagKey.create(Registries.BLOCK, Identifier.parse(e.substring(1))));
            else ids.add(e);
        }
        // El resultado depende solo del bloque (ids y etiquetas): se guarda por bloque durante la vida del predicado.
        Map<Block, Boolean> seen = new IdentityHashMap<>();
        return s -> seen.computeIfAbsent(s.getBlock(),
            b -> ids.contains(BuiltInRegistries.BLOCK.getKey(b).toString()) || tags.stream().anyMatch(s::is));
    }

    private static final class Ctx {
        final BlockGetter level;
        final Predicate<BlockPos> loaded;
        final ModBlocks mods;
        final Request req;
        final ModRegistry.ContraptionRules rules;
        final Predicate<BlockState> fragile, immovable, hanging, sails, sideAttached, contact, actor;
        int sailCount;
        final List<BlockPos> contacts = new ArrayList<>();
        final Set<Glue.Box> glue = new LinkedHashSet<>();
        final Set<BlockPos> anchors = new HashSet<>();
        final Set<BlockPos> visited = new HashSet<>();
        // como UniqueLinkedList de Create: no repite lo que ya espera
        final LinkedHashSet<BlockPos> frontier = new LinkedHashSet<>();
        final List<BlockPos> lift = new ArrayList<>();

        Ctx(BlockGetter level, Predicate<BlockPos> loaded, ModBlocks mods, Request req, ModRegistry.ContraptionRules rules) {
            this.level = level;
            this.loaded = loaded;
            this.mods = mods;
            this.req = req;
            this.rules = rules;
            fragile = matcher(rules.fragile());
            immovable = matcher(rules.immovable());
            hanging = matcher(rules.hanging());
            sails = matcher(rules.sails());
            sideAttached = matcher(rules.sideAttached());
            contact = matcher(rules.contacts());
            // El desplegador sí sostiene hacia su frente: `isNotSupportive` no lo incluye.
            actor = matcher(rules.actors().entrySet().stream().filter(a -> !"deployer".equals(a.getValue())).map(Map.Entry::getKey).toList());
            // isAnchoringBlockAt: el controlador y los bloques del mod que viajan no se recorren
            anchors.add(req.controller());
            for (Always a : req.always()) anchors.add(a.pos());
        }

        Walk run() throws Fail {
            if (req.start() != null) {
                if (req.lineDir() == null) {
                    if (!brittle(level.getBlockState(req.start()))) frontier.add(req.start());
                } else {
                    addLine();
                }
            }
            for (int limit = 100000; limit > 0; limit--) {
                if (frontier.isEmpty()) return finish();
                moveBlock();
            }
            throw new Fail("demasiados bloques");
        }

        Walk finish() throws Fail {
            Map<BlockPos, BlockState> virtual = new LinkedHashMap<>();
            for (Always a : req.always()) {
                Block b = BuiltInRegistries.BLOCK.getValue(Identifier.parse(a.block()));
                if (a.lift()) {
                    if (level.getBlockState(a.pos()).is(b)) lift.add(a.pos());
                } else {
                    BlockState s = b.defaultBlockState();
                    if (s.hasProperty(BlockStateProperties.FACING)) s = s.setValue(BlockStateProperties.FACING, a.facing());
                    virtual.put(a.pos(), s);
                }
            }
            if (lift.isEmpty() && virtual.isEmpty()) throw new Fail("nada que mover");
            if (lift.size() > rules.maxBlocks()) throw new Fail("demasiados bloques");
            return new Walk(lift, virtual, null, sailCount, contacts, glue);
        }

        /** {@code addToInitialFrontier} del pistón: los bloques en línea desde {@code start}. */
        void addLine() throws Fail {
            Direction d = req.lineDir();
            for (int i = 0; i < req.lineLen(); i++) {
                BlockPos cur = req.start().relative(d, i);
                if (anchors.contains(cur)) continue;
                if (level.isOutsideBuildHeight(cur)) return;
                if (!loaded.test(cur)) throw new Fail("chunk sin cargar");
                BlockState state = level.getBlockState(cur);
                if (!movementNecessary(state, cur)) return;
                if (brittle(state) && !(state.getBlock() instanceof WoolCarpetBlock)) return;
                if (!movementAllowed(state, cur)) {
                    if (req.lineFails()) throw new Fail("bloque inamovible");
                    return;
                }
                if (!req.lineFails() && state.getPistonPushReaction() == PushReaction.PUSH_ONLY) return;
                frontier.add(cur);
                if (notSupportive(state, d)) return;
            }
        }

        /** {@code Contraption.moveBlock}: toma el primero de la cola y suma sus vecinos. */
        void moveBlock() throws Fail {
            Iterator<BlockPos> it = frontier.iterator();
            BlockPos pos = it.next();
            it.remove();
            visited.add(pos);

            if (level.isOutsideBuildHeight(pos)) return;
            if (!loaded.test(pos)) throw new Fail("chunk sin cargar");
            if (anchors.contains(pos)) return;
            BlockState state = level.getBlockState(pos);
            if (!movementNecessary(state, pos)) return;
            if (!movementAllowed(state, pos)) throw new Fail("bloque inamovible");

            if (mods.isMod(state)) {
                // Un pedido abierto o datos sin confirmar: levantarlo ahora perdería o duplicaría lo último que cambió.
                if (req.busy().contains(pos) || mods.waiting(pos)) throw new Fail("esperando");
                // Una cinta o una columna de tanques viaja entera (moveBelt, captureMultiblock).
                for (BlockPos g : mods.group(pos)) {
                    if (!visited.contains(g)) frontier.add(g.immutable());
                }
                ChassisReach ch = mods.chassis(pos);
                if (ch != null) moveChassis(pos, ch);
            }

            // las dos mitades de un cofre doble viajan juntas
            if (state.hasProperty(ChestBlock.TYPE) && state.hasProperty(ChestBlock.FACING) && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                BlockPos attached = pos.relative(ChestBlock.getConnectedDirection(state));
                if (!visited.contains(attached)) frontier.add(attached);
            }

            // el slime y la miel arrastran lo que tocan, y lo que cuelga de este bloque
            for (Direction offset : DIRS) {
                BlockPos offsetPos = pos.relative(offset);
                if (anchors.contains(offsetPos)) continue;
                BlockState blockState = level.getBlockState(offsetPos);
                if (!movementAllowed(blockState, offsetPos)) {
                    if (offset == req.dir()) throw new Fail("bloque inamovible");
                    continue;
                }
                boolean attachedTowards = attachedTowards(blockState, offset.getOpposite());
                Glue.Box box = mods.glued(pos, offset);
                if (box != null) glue.add(box);
                boolean canStick = !brittle(blockState) && canStickTo(state, blockState);
                if (canStick) {
                    if (state.getPistonPushReaction() == PushReaction.PUSH_ONLY || blockState.getPistonPushReaction() == PushReaction.PUSH_ONLY
                        || notSupportive(state, offset) || notSupportive(blockState, offset.getOpposite())) {
                        canStick = false;
                    }
                }
                if (!visited.contains(offsetPos) && (canStick || attachedTowards || box != null
                    || (offset == req.dir() && !notSupportive(state, req.dir())))) {
                    frontier.add(offsetPos);
                }
            }

            lift.add(pos);
            if (sails.test(state)) sailCount++;
            // `ElevatorContraption.capture`: solo cuenta el contacto que mira a un costado.
            if (contact.test(state) && state.hasProperty(BlockStateProperties.FACING)
                && state.getValue(BlockStateProperties.FACING).getAxis().isHorizontal()) {
                contacts.add(pos);
            }
            if (lift.size() > rules.maxBlocks()) throw new Fail("demasiados bloques");
        }

        /**
         * {@code Contraption.moveChassis}: los chasis unidos ({@code ChassisBlockEntity.addAttachedChasses}: lineales del
         * mismo tipo y eje al lado; radiales del mismo eje en la columna) y lo que alcanza
         * ({@code getIncludedBlockPositions}) van al frente.
         */
        void moveChassis(BlockPos pos, ChassisReach ch) throws Fail {
            boolean radial = "radial".equals(ch.kind());
            for (Direction d : DIRS) {
                if (radial && d.getAxis() != ch.axis()) continue;
                BlockPos n = pos.relative(d);
                if (visited.contains(n) || !loaded.test(n) || !mods.isMod(level.getBlockState(n))) continue;
                ChassisReach o = mods.chassis(n);
                if (o != null && o.kind().equals(ch.kind()) && o.axis() == ch.axis()) frontier.add(n);
            }
            if (radial) radialReach(pos, ch);
            else linearReach(pos, ch);
        }

        /** Lineal: desde cada punta pegajosa (o la que avanza hacia {@code dir}), la línea hasta el alcance. */
        void linearReach(BlockPos pos, ChassisReach ch) throws Fail {
            Direction positive = Direction.get(Direction.AxisDirection.POSITIVE, ch.axis());
            for (Direction facing : new Direction[] {positive, positive.getOpposite()}) {
                if (facing != req.dir() && !ch.sticky().contains(facing)) continue;
                for (int i = 1; i <= ch.range(); i++) {
                    BlockPos cur = pos.relative(facing, i);
                    if (level.isOutsideBuildHeight(cur)) break;
                    if (!loaded.test(cur)) throw new Fail("chunk sin cargar");
                    BlockState s = level.getBlockState(cur);
                    if (!movementNecessary(s, cur) || brittle(s)) break;
                    if (!visited.contains(cur)) frontier.add(cur);
                    if (notSupportive(s, facing)) break;
                }
            }
        }

        /** Radial: desde cada costado pegajoso, lo conectado en su plano a menos de alcance + 0,5 ({@code closerThan}). */
        void radialReach(BlockPos pos, ChassisReach ch) throws Fail {
            for (Direction facing : DIRS) {
                if (facing.getAxis() == ch.axis() || !ch.sticky().contains(facing)) continue;
                java.util.ArrayDeque<BlockPos> local = new java.util.ArrayDeque<>();
                Set<BlockPos> seen = new HashSet<>();
                local.add(pos.relative(facing));
                while (!local.isEmpty()) {
                    BlockPos p = local.poll();
                    if (seen.contains(p) || !p.closerThan(pos, ch.range() + .5) || level.isOutsideBuildHeight(p)) continue;
                    if (!loaded.test(p)) throw new Fail("chunk sin cargar");
                    BlockState s = level.getBlockState(p);
                    if (!movementNecessary(s, p) || brittle(s)) continue;
                    seen.add(p);
                    if (!p.equals(pos) && !visited.contains(p)) frontier.add(p);
                    for (Direction o : DIRS) {
                        if (o.getAxis() == ch.axis() || (p.equals(pos) && o != facing) || notSupportive(s, o)) continue;
                        local.add(p.relative(o));
                    }
                }
            }
        }

        boolean brittle(BlockState s) {
            return fragile.test(s);
        }

        boolean movementNecessary(BlockState state, BlockPos pos) {
            if (brittle(state)) return true;
            if (state.getCollisionShape(level, pos).isEmpty()) return false;
            return !state.canBeReplaced();
        }

        boolean movementAllowed(BlockState state, BlockPos pos) {
            if (immovable.test(state)) return false;
            // Todo bloque del mod viaja salvo un controlador armado.
            if (mods.isMod(state)) return !mods.armed(pos);
            if (state.getDestroySpeed(level, pos) == -1) return false;
            if (state.getBlock() instanceof GrindstoneBlock) return true;
            return state.getPistonPushReaction() != PushReaction.BLOCK;
        }

        /** Vanilla: slime y miel pegan, pero no entre sí ({@code canStickTo}). */
        static boolean canStickTo(BlockState a, BlockState b) {
            if (a.is(Blocks.HONEY_BLOCK) && b.is(Blocks.SLIME_BLOCK) || a.is(Blocks.SLIME_BLOCK) && b.is(Blocks.HONEY_BLOCK)) return false;
            return a.is(Blocks.SLIME_BLOCK) || a.is(Blocks.HONEY_BLOCK) || b.is(Blocks.SLIME_BLOCK) || b.is(Blocks.HONEY_BLOCK);
        }

        boolean notSupportive(BlockState state, Direction facing) {
            if (state.getBlock() instanceof WoolCarpetBlock) return facing == Direction.UP;
            // La vela no sostiene hacia su frente ni hacia atrás (`SailBlock` en `isNotSupportive`).
            if (sideAttachedMod(state)) return facing.getAxis() == state.getValue(BlockStateProperties.FACING).getAxis();
            // Los actores no sostienen hacia su frente (el taladro, la sierra y los `AttachedActorBlock` en `isNotSupportive`).
            if (mods.isMod(state) && actor.test(state) && state.hasProperty(BlockStateProperties.FACING)) {
                return facing == state.getValue(BlockStateProperties.FACING);
            }
            return brittle(state);
        }

        boolean sideAttachedMod(BlockState state) {
            return mods.isMod(state) && sideAttached.test(state) && state.hasProperty(BlockStateProperties.FACING);
        }

        /** {@code isBlockAttachedTowardsFallback}: el bloque va pegado a lo que está en {@code direction}. */
        boolean attachedTowards(BlockState state, Direction direction) {
            Block block = state.getBlock();
            // Bloques del mod que cuelgan de su cara de atrás (la manivela, el embudo): las reglas de create-rs.
            if (mods.isMod(state) && hanging.test(state) && state.hasProperty(BlockStateProperties.FACING)) {
                return direction == state.getValue(BlockStateProperties.FACING).getOpposite();
            }
            // Velas: van pegadas a lo que está en su plano (`SailBlock` en `isBlockAttachedTowards`).
            if (sideAttachedMod(state)) return direction.getAxis() != state.getValue(BlockStateProperties.FACING).getAxis();
            if (block instanceof LadderBlock) return state.getValue(LadderBlock.FACING) == direction.getOpposite();
            if (block instanceof WallTorchBlock) return state.getValue(WallTorchBlock.FACING) == direction.getOpposite();
            if (block instanceof WallSignBlock) return state.getValue(WallSignBlock.FACING) == direction.getOpposite();
            if (block instanceof StandingSignBlock) return direction == Direction.DOWN;
            if (block instanceof BasePressurePlateBlock) return direction == Direction.DOWN;
            // puertas, plantas altas y otras mitades dobles: la de abajo lleva a la de arriba y al revés
            if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
                if (state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER && direction == Direction.UP) return true;
                return direction == Direction.DOWN;
            }
            if (block instanceof BedBlock) {
                Direction facing = state.getValue(BedBlock.FACING);
                if (state.getValue(BedBlock.PART) == BedPart.HEAD) facing = facing.getOpposite();
                return direction == facing;
            }
            if (block instanceof FlowerPotBlock) return direction == Direction.DOWN;
            if (block instanceof DiodeBlock) return direction == Direction.DOWN;
            if (block instanceof RedStoneWireBlock) return direction == Direction.DOWN;
            if (block instanceof WoolCarpetBlock) return direction == Direction.DOWN;
            if (block instanceof RedstoneWallTorchBlock) return state.getValue(RedstoneWallTorchBlock.FACING) == direction.getOpposite();
            if (block instanceof BaseTorchBlock) return direction == Direction.DOWN;
            if (block instanceof FaceAttachedHorizontalDirectionalBlock) {
                AttachFace face = state.getValue(FaceAttachedHorizontalDirectionalBlock.FACE);
                if (face == AttachFace.CEILING) return direction == Direction.UP;
                if (face == AttachFace.FLOOR) return direction == Direction.DOWN;
                return direction.getOpposite() == state.getValue(FaceAttachedHorizontalDirectionalBlock.FACING);
            }
            if (state.hasProperty(BlockStateProperties.HANGING)) return direction == (state.getValue(BlockStateProperties.HANGING) ? Direction.UP : Direction.DOWN);
            if (block instanceof BaseRailBlock) return direction == Direction.DOWN;
            if (block instanceof BellBlock) {
                BellAttachType attachment = state.getValue(BlockStateProperties.BELL_ATTACHMENT);
                if (attachment == BellAttachType.FLOOR) return direction == Direction.DOWN;
                if (attachment == BellAttachType.CEILING) return direction == Direction.UP;
                return direction == state.getValue(HorizontalDirectionalBlock.FACING);
            }
            return false;
        }
    }
}
