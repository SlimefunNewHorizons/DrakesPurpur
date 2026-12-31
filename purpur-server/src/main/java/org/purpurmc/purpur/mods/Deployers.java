package org.purpurmc.purpur.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Clic del desplegador de Create con un jugador falso ({@code DeployerHandler}, sin lo propio de NeoForge ni de
 * Create). Romper y colocar van por {@code ServerPlayerGameMode}, como un jugador: en el fork se disparan los eventos
 * de Bukkit. La lógica del desplegador (cuándo, con qué, qué hacer con lo que sobra) vive en el mod Rust.
 */
public final class Deployers {
    private static final GameProfile NOBODY =
        new GameProfile(UUID.nameUUIDFromBytes("drakes-deployer".getBytes(StandardCharsets.UTF_8)), "[Desplegador]");
    /** Rotura en curso por desplegador, como {@code blockBreakingProgress}. */
    private static final Map<String, Breaking> BREAKING = new HashMap<>();

    /** Bloque a medio romper, progreso (0..1) y el id con que se mandaron sus grietas. */
    private record Breaking(BlockPos at, float progress, int id) {}

    private Deployers() {}

    /** Jugador falso con el perfil del dueño (o uno fijo si no hay o no se conoce). */
    public static ServerPlayer player(ServerLevel level, String owner) {
        GameProfile profile = owner == null || owner.isEmpty() ? NOBODY
            : level.getServer().services().nameToIdCache().get(owner).map(n -> new GameProfile(n.id(), n.name())).orElse(NOBODY);
        // Paper no trae jugadores falsos: uno por perfil y mundo, fuera de la lista de jugadores, con una conexión sin canal
        // (lo que manda queda en la cola de la conexión y no sale).
        return FAKES.computeIfAbsent(level.dimension().identifier() + "/" + profile.id(), k -> {
            ServerPlayer p = new ServerPlayer(level.getServer(), level, profile, net.minecraft.server.level.ClientInformation.createDefault());
            p.connection = new net.minecraft.server.network.ServerGamePacketListenerImpl(level.getServer(),
                new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND), p,
                net.minecraft.server.network.CommonListenerCookie.createInitial(profile, false));
            return p;
        });
    }

    private static final Map<String, ServerPlayer> FAKES = new HashMap<>();

    /** Olvida lo que ese desplegador tenía a medio romper y borra sus grietas. */
    public static void forget(Level level, String key) {
        Breaking b = BREAKING.remove(key);
        if (b != null && level instanceof ServerLevel sl) {
            sl.destroyBlockProgress(b.id(), b.at(), -1);
        }
    }

    /** ¿Ese desplegador tiene un bloque a medio romper? */
    public static boolean breaking(String key) {
        return BREAKING.containsKey(key);
    }

    /** {@code shouldActivate}: no, si el bloque ya es el de la mano o el fluido ya es el de su cubo. */
    public static boolean activates(ServerLevel level, BlockPos at, ItemStack held) {
        if (held.getItem() instanceof BlockItem bi && level.getBlockState(at).getBlock() == bi.getBlock()) {
            return false;
        }
        return !(held.getItem() instanceof BucketItem bucket && bucket.getContent() != Fluids.EMPTY
            && level.getFluidState(at).getType() == bucket.getContent());
    }

    /** Pone al jugador falso con los ojos en {@code eye} y mirando según {@code yaw} y {@code pitch} (los calcula el mod). */
    private static void aim(ServerPlayer p, Vec3 eye, float yaw, float pitch) {
        p.setPos(eye.x, eye.y - p.getEyeHeight(), eye.z);
        p.setYRot(yaw);
        p.setYHeadRot(yaw);
        p.setXRot(pitch);
    }

    /** {@code shouldActivate} y el alcance de la mano de {@code DeployerBlockEntity.start()}. */
    static JsonObject check(ServerLevel level, BlockPos at, Vec3 from, Vec3 to, ItemStack held, ServerPlayer p) {
        BlockHitResult r = level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        JsonObject o = new JsonObject();
        o.addProperty("ok", activates(level, at, held));
        o.addProperty("reach", 0.5f + Math.min((float) r.getLocation().subtract(from).length(), 0.75f));
        return o;
    }

    /** Clic derecho ({@code punch} = izquierdo) en {@code at}; responde la mano y el resto del inventario. */
    public static JsonObject deploy(ServerLevel level, BlockPos at, Direction face, ItemStack held, boolean punch,
            Vec3 from, Vec3 to, float yaw, float pitch, ServerPlayer p, String key) {
        p.getInventory().clearContent();
        p.setItemInHand(InteractionHand.MAIN_HAND, held);
        aim(p, from, yaw, pitch);
        Set<UUID> before = new HashSet<>();
        level.getEntitiesOfClass(ItemEntity.class, new AABB(at)).forEach(e -> before.add(e.getUUID()));
        act(level, at, face, punch, p, key, from, to);
        // Lo que soltó la acción va al inventario (Create lo junta igual).
        for (ItemEntity ie : level.getEntitiesOfClass(ItemEntity.class, new AABB(at).inflate(0.25), e -> !before.contains(e.getUUID()))) {
            p.getInventory().placeItemBackInInventory(ie.getItem().copy());
            ie.discard();
        }
        if (!p.getUseItem().isEmpty()) {
            p.setItemInHand(InteractionHand.MAIN_HAND, p.getUseItem().finishUsingItem(level, p));
        }
        p.stopUsingItem();
        JsonObject o = new JsonObject();
        ItemStack hand = p.getMainHandItem();
        if (!hand.isEmpty()) {
            o.add("held", ModWorld.stackJson(hand, level.registryAccess()));
        }
        JsonArray extra = new JsonArray();
        int selected = p.getInventory().getSelectedSlot();
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (i != selected && !s.isEmpty()) {
                extra.add(ModWorld.stackJson(s, level.registryAccess()));
            }
        }
        o.add("extra", extra);
        p.getInventory().clearContent();
        return o;
    }

    private static void act(ServerLevel level, BlockPos at, Direction face, boolean punch, ServerPlayer p, String key, Vec3 from, Vec3 to) {
        ItemStack stack = p.getMainHandItem();
        List<Entity> entities = level.getEntitiesOfClass(Entity.class, new AABB(at),
            e -> e != p && e.isAlive() && !(e instanceof ItemEntity));
        if (!entities.isEmpty()) {
            Entity e = entities.get(level.getRandom().nextInt(entities.size()));
            if (punch) {
                p.resetAttackStrengthTicker();
                p.attack(e);
                return;
            }
            if (e.interact(p, InteractionHand.MAIN_HAND, e.position()).consumesAction()
                || e instanceof LivingEntity le && stack.interactLivingEntity(p, le, InteractionHand.MAIN_HAND).consumesAction()) {
                return;
            }
        }
        BlockHitResult hit = level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        if (!hit.getBlockPos().equals(at)) {
            hit = new BlockHitResult(hit.getLocation(), hit.getDirection(), at, hit.isInside());
        }
        BlockState state = level.getBlockState(at);
        if (punch) {
            if (state.getShape(level, at).isEmpty()) {
                forget(level, key);
                return;
            }
            state.attack(level, at, p);
            if (stack.isEmpty()) {
                return;
            }
            Breaking prev = BREAKING.get(key);
            float before = prev != null && at.equals(prev.at()) ? prev.progress() : 0;
            float progress = before + state.getDestroyProgress(p, level, at) * 16;
            if (progress >= 1) {
                p.gameMode.destroyBlock(at);
                forget(level, key);
            } else if (progress <= before) { // este golpe no le hizo nada
                forget(level, key);
            } else {
                if ((int) (before * 10) != (int) (progress * 10)) {
                    level.destroyBlockProgress(p.getId(), at, (int) (progress * 10));
                }
                BREAKING.put(key, new Breaking(at.immutable(), progress, p.getId()));
            }
            return;
        }
        InteractionResult r = p.gameMode.useItemOn(p, level, stack, InteractionHand.MAIN_HAND, hit);
        if (!r.consumesAction() && !p.getMainHandItem().isEmpty()) {
            p.gameMode.useItem(p, level, p.getMainHandItem(), InteractionHand.MAIN_HAND);
        }
    }
}
