// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.purpurmc.purpur.mods.RustBlock;
import org.purpurmc.purpur.mods.RustBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Actores de Create que hace el host: el taladro y la sierra, fijos ({@code DrillBlockEntity}, {@code SawBlockEntity},
 * {@code BlockBreakingKineticBlockEntity}) y montados en una contrapción ({@code DrillMovementBehaviour},
 * {@code SawMovementBehaviour}, {@code BlockBreakingMovementBehaviour}), y la cosechadora y el arado, solo montados
 * ({@code HarvesterMovementBehaviour}, {@code PloughMovementBehaviour}; fijos no giran, así que {@link #tickFixed} y
 * {@link #touchFixed} no hacen nada).
 */
public final class Actors {
    /** Bloque -> qué hace montado ({@code "drill"}, {@code "saw"}, {@code "harvester"}, {@code "plough"}); cada host lo llena al registrar, con {@code rules.actors()}. */
    public static final Map<Block, String> KINDS = new HashMap<>();
    /** {@code CreateDamageSources.drill} y {@code saw}: los tipos de daño los trae el data pack del mod. */
    private static final ResourceKey<DamageType> DRILL =
        ResourceKey.create(Registries.DAMAGE_TYPE, Identifier.fromNamespaceAndPath("create", "mechanical_drill"));
    private static final ResourceKey<DamageType> SAW =
        ResourceKey.create(Registries.DAMAGE_TYPE, Identifier.fromNamespaceAndPath("create", "mechanical_saw"));
    /** Lo que el arado no rompe y lo que rompe aunque tenga forma de choque (create-rs trae las etiquetas). */
    private static final TagKey<Block> PLOUGH_BLACKLIST = TreeCutter.tag("create", "plough_blacklist");
    private static final TagKey<Block> PLOUGH_WHITELIST = TreeCutter.tag("create", "plough_whitelist");
    /** Sin nada que romper o después de romper: vuelve a mirar a los 10 ticks ({@code lazyTick}). */
    private static final int LOOK_AGAIN = 10;
    private static final AtomicInteger NEXT_ID = new AtomicInteger();
    /** Lo que lleva roto cada taladro fijo (no se guarda: al recargar empieza de cero). */
    private static final Map<RustBlockEntity, Breaking> FIXED = new WeakHashMap<>();

    private Actors() {}

    /** Un bloque a medio romper; {@code id} negativo y único, para las grietas ({@code breakerId}). */
    private static final class Breaking {
        final int id = -NEXT_ID.incrementAndGet();
        int progress;
        int wait;
        BlockPos pos;
    }

    /** Avance (de 0 a 10) tras un golpe con velocidad {@code v} sobre un bloque de esa dureza. */
    static int step(int progress, float v, float hardness) {
        return progress + Mth.clamp((int) (v / hardness), 1, 10 - progress);
    }

    /** Ticks hasta el próximo golpe. */
    static int waitTicks(float v, float hardness) {
        return (int) (hardness / v);
    }

    /** Taladro fijo: {@code |rpm| / 100}. */
    static float fixedSpeed(float rpm) {
        return Math.abs(rpm / 100f);
    }

    /** Taladro montado: {@code getAnimationSpeed} con {@code m} bloques por tick, entre 1/128 y 16. */
    static float mountedSpeed(double m) {
        double length = -Math.abs(m);
        int a = Math.abs(length) < 1 / 512f ? 0 : ((int) (length * 1000 + 100 * Math.signum(length))) / 100 * 100;
        return Mth.clamp(Math.abs(a) / 500f, 1 / 128f, 16f);
    }

    /** {@code DrillBlock.getDamage}. */
    static float fixedDamage(float rpm) {
        float r = Math.abs(rpm);
        return Mth.clamp(Math.min(r / 16, 2) + Math.min(r / 32, 4) + Math.min(r / 64, 4), 1, 10);
    }

    /** Daño del montado, con {@code m} bloques por tick. */
    static float mountedDamage(double m) {
        return (float) Mth.clamp(6 * Math.pow(m, 0.4) + 1, 2, 10);
    }

    /** Va para atrás ({@code VecHelper.isVecPointingTowards} hacia {@code -facing}): no rompe ni lastima. */
    static boolean backwards(Vec3 relMotion, Direction facing) {
        Direction back = facing.getOpposite();
        return new Vec3(back.getStepX(), back.getStepY(), back.getStepZ()).distanceTo(relMotion.normalize()) < .75;
    }

    /** {@code isBreakable}: ni aire, ni líquido, ni irrompible. */
    static boolean breakable(Level level, BlockPos pos, BlockState state) {
        return !state.isAir() && !state.liquid() && state.getDestroySpeed(level, pos) != -1;
    }

    /** El daño del actor ({@code CreateDamageSources.drill} o {@code saw}), o el genérico si el tipo no está registrado. */
    public static DamageSource damage(Level level, String kind) {
        return level.registryAccess().lookupOrThrow(Registries.DAMAGE_TYPE).get("saw".equals(kind) ? SAW : DRILL)
            .map(DamageSource::new).orElseGet(() -> level.damageSources().generic());
    }

    /** {@code BlockHelper.destroyBlock}: lo que suelta (si la regla lo deja) va a {@code drops}; partículas y sonido. */
    public static void destroy(ServerLevel level, BlockPos pos, Consumer<ItemStack> drops) {
        destroy(level, pos, drops, 1);
    }

    /** Igual, con el efecto de rotura solo a veces ({@code effectChance}); queda el fluido que había (kelp: el agua). */
    public static void destroy(ServerLevel level, BlockPos pos, Consumer<ItemStack> drops, float effectChance) {
        destroy(level, pos, drops, effectChance, ItemStack.EMPTY);
    }

    /** Igual, con el botín de esa herramienta ({@code destroyBlockAs}: la cosechadora corta las hojas con tijeras). */
    public static void destroy(ServerLevel level, BlockPos pos, Consumer<ItemStack> drops, float effectChance, ItemStack tool) {
        BlockState state = level.getBlockState(pos);
        if (level.getRandom().nextFloat() < effectChance) {
            level.levelEvent(2001, pos, Block.getId(state));
        }
        if (level.getGameRules().get(GameRules.BLOCK_DROPS)) {
            for (ItemStack s : Block.getDrops(state, level, pos, level.getBlockEntity(pos), null, tool)) {
                if (!s.isEmpty()) {
                    drops.accept(s);
                }
            }
            state.spawnAfterBreak(level, pos, ItemStack.EMPTY, true);
        }
        level.setBlockAndUpdate(pos, level.getFluidState(pos).createLegacyBlock());
    }

    /**
     * Taladro o sierra fijos, cada tick mientras giran: golpea el bloque de adelante y lo rompe al llegar a 10. La sierra
     * solo de lado ({@code shouldRun}), solo lo aserrable, y al romper tala ({@code SawBlockEntity.onBlockBroken}).
     */
    public static void tickFixed(ServerLevel level, BlockPos pos, RustBlockEntity be) {
        float rpm = be.rpm();
        Direction facing = be.getBlockState().getValue(RustBlock.FACING);
        boolean saw = "saw".equals(KINDS.get(be.getBlockState().getBlock()));
        if (rpm == 0 || saw && facing.getAxis().isVertical()) {
            return;
        }
        Breaking b = FIXED.computeIfAbsent(be, k -> new Breaking());
        BlockPos target = pos.relative(facing);
        if (b.progress != 0 && !target.equals(b.pos)) {
            level.destroyBlockProgress(b.id, b.pos, -1);
            b.progress = 0;
        }
        b.pos = target;
        if (b.wait-- > 0) {
            return;
        }
        BlockState state = level.getBlockState(target);
        if (!breakable(level, target, state) || saw && !TreeCutter.sawable(state)) {
            if (b.progress != 0) {
                b.progress = 0;
                level.destroyBlockProgress(b.id, target, -1);
            }
            b.wait = LOOK_AGAIN;
            return;
        }
        float hardness = state.getDestroySpeed(level, target);
        float v = fixedSpeed(rpm);
        b.progress = step(b.progress, v, hardness);
        level.playSound(null, pos, state.getSoundType().getHitSound(), SoundSource.BLOCKS, .25f, 1);
        if (b.progress < 10) {
            b.wait = waitTicks(v, hardness);
            level.destroyBlockProgress(b.id, target, b.progress);
            return;
        }
        b.progress = 0;
        b.wait = LOOK_AGAIN;
        level.destroyBlockProgress(b.id, target, -1);
        Vec3 at = Vec3.atCenterOf(target).add((level.getRandom().nextFloat() - .5f) * .25f,
            (level.getRandom().nextFloat() - .5f) * .25f, (level.getRandom().nextFloat() - .5f) * .25f);
        destroy(level, target, s -> {
            ItemEntity item = new ItemEntity(level, at.x, at.y, at.z, s);
            item.setDefaultPickUpDelay();
            item.setDeltaMovement(Vec3.ZERO);
            level.addFreshEntity(item);
        });
        if (saw) {
            // dropItemFromCutTree: en el centro de cada bloque, hacia adelante según lo lejos que estaba del corte.
            Vec3 front = new Vec3(facing.getStepX(), facing.getStepY(), facing.getStepZ());
            TreeCutter.find(level, target, state).destroy(level, (p, s) -> {
                Vec3 c = Vec3.atCenterOf(p);
                ItemEntity item = new ItemEntity(level, c.x, c.y, c.z, s);
                item.setDeltaMovement(front.scale(Math.sqrt(p.distSqr(target)) / 20));
                level.addFreshEntity(item);
            });
        }
    }

    /** Cambió un vecino del taladro fijo: golpea en el tick siguiente ({@code destroyNextTick}). */
    public static void poke(RustBlockEntity be) {
        Breaking b = FIXED.get(be);
        if (b != null) {
            b.wait = 1;
        }
    }

    // ------------------------------------------------------------------ montado

    /** Actores de cada controlador armado, por mundo; se rehacen si cambia la versión de la estructura. */
    private static final Map<ServerLevel, Map<BlockPos, Mounted>> MOUNTED = new HashMap<>();

    private record Mounted(int version, List<Actor> actors) {}

    /** Un actor de la estructura ({@code MovementContext}): {@code rel} desde el origen, su frente sin girar y su tipo. */
    private static final class Actor {
        final BlockPos rel;
        final Direction facing;
        final String kind;
        final int id = -NEXT_ID.incrementAndGet();
        Vec3 position;
        Vec3 motion = Vec3.ZERO;
        Vec3 relMotion = Vec3.ZERO;
        /** El frente girado por la pose de este tick. */
        Vec3 front = Vec3.ZERO;
        boolean first = true;
        boolean stall;
        BlockPos breaking;
        int progress;
        int wait;
        /** Después de romper un bloque que cae: ticks frenado hasta visitar {@code lastPos} otra vez. */
        BlockPos lastPos;
        int waiting;

        Actor(BlockPos rel, Direction facing, String kind) {
            this.rel = rel;
            this.facing = facing;
            this.kind = kind;
        }
    }

    /**
     * Actor montado: además de romperse, el bloque tiene que tener forma de choque; la sierra, además, solo lo aserrable. El
     * arado ({@code PloughMovementBehaviour.canBreak}) al revés: lo que no tiene forma de choque o está en su lista blanca,
     * nunca su lista negra, ni burbujas ni lo que está sobre tierra de cultivo. La cosechadora no rompe: cosecha.
     */
    static boolean canBreak(Level level, BlockPos pos, BlockState state, String kind) {
        if (!breakable(level, pos, state) || "harvester".equals(kind)) {
            return false;
        }
        if ("plough".equals(kind)) {
            return !(level.getBlockState(pos.below()).getBlock() instanceof FarmlandBlock) && !(state.getBlock() instanceof BubbleColumnBlock)
                && !state.is(PLOUGH_BLACKLIST) && (state.is(PLOUGH_WHITELIST) || state.getCollisionShape(level, pos).isEmpty());
        }
        return !state.getCollisionShape(level, pos).isEmpty() && (!"saw".equals(kind) || TreeCutter.sawable(state));
    }

    private static Mounted mounted(ServerLevel level, BlockPos controller, ContraptionState s) {
        Mounted m = MOUNTED.getOrDefault(level, Map.of()).get(controller);
        if (m != null && m.version() == s.version) {
            return m;
        }
        forget(level, controller);
        List<Actor> actors = new ArrayList<>();
        var lookup = level.registryAccess().lookupOrThrow(Registries.BLOCK);
        List<BlockState> palette = new ArrayList<>();
        s.structure.getListOrEmpty("palette").forEach(t -> palette.add(NbtUtils.readBlockState(lookup, (CompoundTag) t)));
        if (palette.stream().anyMatch(st -> KINDS.containsKey(st.getBlock()))) {
            ListTag blocks = s.structure.getListOrEmpty("blocks");
            for (int i = 0; i < blocks.size(); i++) {
                CompoundTag entry = blocks.getCompoundOrEmpty(i);
                BlockState st = palette.get(entry.getIntOr("state", 0));
                String kind = KINDS.get(st.getBlock());
                if (kind != null) {
                    int[] p = entry.getIntArray("pos").orElseThrow();
                    actors.add(new Actor(new BlockPos(p[0], p[1], p[2]), st.getValue(RustBlock.FACING), kind));
                }
            }
        }
        m = new Mounted(s.version, actors);
        MOUNTED.computeIfAbsent(level, k -> new HashMap<>()).put(controller.immutable(), m);
        return m;
    }

    /**
     * Un tick de los actores de un controlador armado ({@code AbstractContraptionEntity.tickActors}), antes del choque. Si
     * alguno frena, la pose queda donde está, sin pista, y el mod recibe {@code stalled}; al seguir, {@code stalled} false.
     */
    public static void tick(ServerLevel level, BlockPos controller, RustBlockEntity be, ContraptionHost.Out out) {
        ContraptionState s = be.contraption();
        Mounted m = mounted(level, controller, s);
        if (m.actors().isEmpty()) {
            return;
        }
        long now = level.getGameTime();
        ContraptionPose pose = ContraptionPose.of(s, s.pose(now));
        BlockPos origin = BlockPos.of(s.origin);
        boolean stalled = false;
        for (Actor a : m.actors()) {
            Vec3 centre = Vec3.atCenterOf(origin.offset(a.rel));
            Vec3 ahead = new Vec3(a.facing.getStepX(), a.facing.getStepY(), a.facing.getStepZ());
            // getActiveAreaOffset: .65 el taladro y la sierra, .45 la cosechadora y el arado.
            boolean attached = "harvester".equals(a.kind) || "plough".equals(a.kind);
            Vec3 tip = pose.toWorld(centre.add(ahead.scale(attached ? .45 : .65)));
            a.front = pose.toWorld(centre.add(ahead)).subtract(pose.toWorld(centre));
            BlockPos grid = BlockPos.containing(tip);
            boolean visit = false;
            // Frenado, el movimiento queda el del último tick que se movió (los golpes lo usan).
            if (!a.stall && a.position != null) {
                a.motion = tip.subtract(a.position);
                a.relMotion = pose.toLocal(tip).subtract(pose.toLocal(a.position));
                visit = !BlockPos.containing(a.position).equals(grid) || a.first && !a.relMotion.equals(Vec3.ZERO);
            }
            a.position = tip;
            if (backwards(a.relMotion, a.facing)) {
                continue;
            }
            if (visit) {
                visit(level, s, a, grid);
                a.first = false;
            }
            tickBreaker(level, s, a);
            stalled |= a.stall;
        }
        if (stalled == s.stalled) {
            return;
        }
        if (stalled) {
            float[] p = s.pose(now);
            s.offset = p[0];
            s.angle = p[1];
            s.track = new float[0];
            s.angleTrack = new float[0];
            s.trackStart = now;
        }
        s.stalled = stalled;
        ContraptionHost.touched(level, controller, be);
        if (be.getBlockState().getBlock() instanceof RustBlock b) {
            JsonObject e = out.event("stalled", level, controller);
            e.addProperty("stalled", stalled);
            e.addProperty("offset", s.offset);
            e.addProperty("angle", s.angle);
            out.queue(b.modId(), e);
        }
    }

    /**
     * {@code visitNewPosition}: lastima a quien esté ahí y, si puede romper el bloque, frena; la sierra girada hacia arriba
     * o abajo no rompe ni frena ({@code SawMovementBehaviour}). La cosechadora cosecha sin lastimar ni frenar; el arado,
     * después, ara lo que toca su rayo (antes de que se rompa nada).
     */
    private static void visit(ServerLevel level, ContraptionState s, Actor a, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if ("harvester".equals(a.kind)) {
            harvest(level, s, a, pos, state);
            return;
        }
        if (!state.isRedstoneConductor(level, pos)) {
            hurt(level, a, pos);
        }
        if (canBreak(level, pos, state, a.kind)) {
            a.breaking = pos.immutable();
            a.stall = true;
        }
        if ("saw".equals(a.kind) && a.breaking != null && Direction.getApproximateNearest(a.front).getAxis().isVertical()) {
            a.breaking = null;
            a.stall = false;
        }
        if ("plough".equals(a.kind)) {
            till(level, pos);
        }
    }

    /** {@code HarvesterMovementBehaviour.visitNewPosition}: corta lo maduro; el botín, con una semilla menos, va a la estructura. */
    private static void harvest(ServerLevel level, ContraptionState s, Actor a, BlockPos pos, BlockState state) {
        if (!Harvester.harvestable(level, pos, state)) {
            return;
        }
        boolean leaves = state.is(BlockTags.LEAVES);
        // Replanta: de un cultivo se queda una semilla (el ítem del bloque: trigo -> semillas).
        boolean[] seed = {!Harvester.crop(level, pos, state)};
        Item plant = state.getBlock().asItem();
        destroy(level, pos, stack -> {
            if (!seed[0] && stack.is(plant)) {
                stack.shrink(1);
                seed[0] = true;
            }
            collect(level, s, a, stack);
        }, leaves ? .45f : 1, leaves ? new ItemStack(Items.SHEARS) : ItemStack.EMPTY);
        BlockState cut = Harvester.cut(level, pos, state);
        level.setBlockAndUpdate(pos, cut.canSurvive(level, pos) ? cut : Blocks.AIR.defaultBlockState());
    }

    /** {@code PloughMovementBehaviour.visitNewPosition}: un rayo desde el centro hacia abajo y, donde toca, una azada. */
    private static void till(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos.below())) {
            return;
        }
        Vec3 c = Vec3.atCenterOf(pos);
        BlockHitResult ray = level.clip(new ClipContext(c, c.add(0, -1, 0), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE,
            CollisionContext.empty()));
        if (ray.getType() != HitResult.Type.BLOCK) {
            return;
        }
        // Sin jugador la azada no se gasta (la de Create es irrompible por eso).
        ItemStack hoe = new ItemStack(Items.DIAMOND_HOE);
        hoe.useOn(new UseOnContext(level, null, InteractionHand.MAIN_HAND, hoe, ray) {});
    }

    /** {@code damageEntities} y {@code throwEntity}; el arado solo empuja ({@code getDamageSource} null). */
    private static void hurt(ServerLevel level, Actor a, BlockPos pos) {
        DamageSource src = "plough".equals(a.kind) ? null : damage(level, a.kind);
        for (Entity e : level.getEntitiesOfClass(Entity.class, new AABB(pos))) {
            if (e instanceof ItemEntity) {
                continue;
            }
            if (src != null) {
                e.hurtServer(level, src, mountedDamage(a.relMotion.length()));
            }
            Vec3 boost = a.motion.add(0, a.motion.length() / 4, 0);
            if (boost.length() > 4) {
                boost = boost.subtract(boost.normalize().scale(boost.length() - 4));
            }
            e.setDeltaMovement(e.getDeltaMovement().add(boost));
            e.hurtMarked = true;
        }
    }

    /** {@code BlockBreakingMovementBehaviour.tick}: golpes mientras frena y la espera de la columna que cae. */
    private static void tickBreaker(ServerLevel level, ContraptionState s, Actor a) {
        if (a.breaking == null || a.relMotion.equals(Vec3.ZERO)) {
            a.stall = false;
        } else if (a.wait-- <= 0) {
            hit(level, s, a);
        }
        if (a.lastPos == null) {
            return;
        }
        if (a.waiting-- > 0) {
            a.stall = true;
            return;
        }
        BlockPos p = a.lastPos;
        a.lastPos = null;
        a.stall = false;
        visit(level, s, a, p);
    }

    private static void hit(ServerLevel level, ContraptionState s, Actor a) {
        BlockState state = level.getBlockState(a.breaking);
        if (!canBreak(level, a.breaking, state, a.kind)) {
            if (a.progress != 0) {
                level.destroyBlockProgress(a.id, a.breaking, -1);
            }
            a.progress = 0;
            a.breaking = null;
            a.stall = false;
            return;
        }
        float hardness = state.getDestroySpeed(level, a.breaking);
        float v = mountedSpeed(a.motion.length());
        a.progress = step(a.progress, v, hardness);
        level.playSound(null, a.breaking, state.getSoundType().getHitSound(), SoundSource.NEUTRAL, .25f, 1);
        if (a.progress < 10) {
            a.wait = waitTicks(v, hardness);
            level.destroyBlockProgress(a.id, a.breaking, a.progress);
            return;
        }
        level.destroyBlockProgress(a.id, a.breaking, -1);
        // Los bloques que caen se rompen de arriba abajo: primero el de arriba de la columna.
        BlockPos top = a.breaking;
        while (level.getBlockState(top.above()).getBlock() instanceof FallingBlock) {
            top = top.above();
        }
        BlockState broken = level.getBlockState(top);
        a.stall = false;
        destroy(level, top, stack -> collect(level, s, a, stack));
        // La nieve que rompe el arado suelta además lo de una pala (`PloughMovementBehaviour.onBlockBroken`); su tabla de
        // botín pide una entidad: un marcador que no entra al mundo, como el jugador falso de Create.
        if ("plough".equals(a.kind) && broken.is(Blocks.SNOW)) {
            Block.getDrops(broken, level, top, null, new Marker(EntityTypes.MARKER, level), new ItemStack(Items.IRON_SHOVEL))
                .forEach(stack -> collect(level, s, a, stack));
        }
        // La sierra tala lo que queda, salvo si cortó hojas (SawMovementBehaviour.onBlockBroken, con la posición del corte).
        if ("saw".equals(a.kind) && !broken.is(BlockTags.LEAVES)) {
            TreeCutter.find(level, a.breaking, broken).destroy(level, (p, stack) -> fell(level, s, a, p, stack));
        }
        if (broken.getBlock() instanceof FallingBlock) {
            a.lastPos = a.breaking;
            a.waiting = 10;
            a.stall = true;
        }
        a.progress = 0;
        a.wait = 0;
        a.breaking = null;
    }

    /** {@code collectOrDropItem}: a los contenedores de la estructura, o cae en la punta. */
    private static void collect(ServerLevel level, ContraptionState s, Actor a, ItemStack stack) {
        ItemStack rest = store(level, s, stack);
        if (rest.isEmpty()) {
            return;
        }
        ItemEntity item = new ItemEntity(level, a.position.x, a.position.y, a.position.z, rest);
        item.setDeltaMovement(a.motion.add(0, .5, 0).scale(level.getRandom().nextFloat() * .3));
        level.addFreshEntity(item);
    }

    /** {@code dropItemFromCutTree}: a los contenedores de la estructura, o cae en el centro del bloque talado. */
    private static void fell(ServerLevel level, ContraptionState s, Actor a, BlockPos pos, ItemStack stack) {
        ItemStack rest = store(level, s, stack);
        if (rest.isEmpty()) {
            return;
        }
        Vec3 c = Vec3.atCenterOf(pos);
        ItemEntity item = new ItemEntity(level, c.x, c.y, c.z, rest);
        item.setDeltaMovement(a.relMotion.scale(c.distanceTo(a.position) / 20));
        level.addFreshEntity(item);
    }

    /** Mete {@code stack} en los contenedores de la estructura como una tolva y guarda su NBT; devuelve lo que no entró. */
    private static ItemStack store(ServerLevel level, ContraptionState s, ItemStack stack) {
        var lookup = level.registryAccess().lookupOrThrow(Registries.BLOCK);
        ListTag palette = s.structure.getListOrEmpty("palette");
        ListTag blocks = s.structure.getListOrEmpty("blocks");
        BlockPos origin = BlockPos.of(s.origin);
        for (int i = 0; i < blocks.size() && !stack.isEmpty(); i++) {
            CompoundTag entry = blocks.getCompoundOrEmpty(i);
            CompoundTag nbt = entry.getCompound("nbt").orElse(null);
            if (nbt == null) {
                continue;
            }
            int[] p = entry.getIntArray("pos").orElseThrow();
            BlockState state = NbtUtils.readBlockState(lookup, palette.getCompoundOrEmpty(entry.getIntOr("state", 0)));
            BlockEntity be = BlockEntity.loadStatic(origin.offset(p[0], p[1], p[2]), state, nbt, level.registryAccess());
            if (!(be instanceof Container c)) {
                continue;
            }
            int before = stack.getCount();
            stack = HopperBlockEntity.addItem(null, c, stack, null);
            if (stack.getCount() != before) {
                entry.put("nbt", be.saveWithFullMetadata(level.registryAccess()));
            }
        }
        return stack;
    }

    /** {@code ContraptionCollider}: la celda de un actor no choca con lo que puede romper (la cosechadora: cosechar). */
    public static boolean breaks(ServerLevel level, BlockPos controller, BlockPos rel, BlockPos at) {
        Mounted m = MOUNTED.getOrDefault(level, Map.of()).get(controller);
        if (m == null) {
            return false;
        }
        for (Actor a : m.actors()) {
            if (a.rel.equals(rel)) {
                return clears(level, a.kind, at);
            }
        }
        return false;
    }

    /** {@code isCollidingWithWorld}: un actor de ese tipo no choca con lo que puede romper (la cosechadora: cosechar). */
    static boolean clears(ServerLevel level, String kind, BlockPos at) {
        BlockState st = level.getBlockState(at);
        return "harvester".equals(kind) ? Harvester.harvestable(level, at, st) : canBreak(level, at, st, kind);
    }

    /** Suelta, controlador quitado o sin estructura: borra las grietas y lo que sabía de sus actores. */
    public static void forget(ServerLevel level, BlockPos controller) {
        Map<BlockPos, Mounted> byPos = MOUNTED.get(level);
        Mounted m = byPos == null ? null : byPos.remove(controller);
        if (m != null) {
            for (Actor a : m.actors()) {
                if (a.breaking != null) {
                    level.destroyBlockProgress(a.id, a.breaking, -1);
                }
            }
        }
        if (byPos != null && byPos.isEmpty()) {
            MOUNTED.remove(level);
        }
    }

    /** Prueba: el host no guarda nada de los actores de ese controlador. */
    public static boolean idle(ServerLevel level, BlockPos controller) {
        return !MOUNTED.getOrDefault(level, Map.of()).containsKey(controller);
    }

    /** El servidor se detiene. */
    public static void clear() {
        MOUNTED.clear();
    }

    /** Algo toca el taladro o la sierra fijos: si giran, lo lastiman ({@code DrillBlock} y {@code SawBlock.entityInside}). */
    public static void touchFixed(ServerLevel level, BlockPos pos, RustBlockEntity be, Entity entity) {
        if (entity instanceof ItemEntity || be.rpm() == 0 || !new AABB(pos).deflate(.1f).intersects(entity.getBoundingBox())) {
            return;
        }
        entity.hurtServer(level, damage(level, KINDS.get(be.getBlockState().getBlock())), fixedDamage(be.rpm()));
    }
}
