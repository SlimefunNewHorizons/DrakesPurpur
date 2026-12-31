package org.purpurmc.purpur.perf;

import com.mojang.datafixers.util.Pair;
import io.papermc.paper.event.world.StructuresLocateEvent;
import io.papermc.paper.util.MCUtil;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.saveddata.maps.MapDecorationType;
import net.minecraft.world.level.saveddata.maps.MapDecorationTypes;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.bukkit.craftbukkit.generator.structure.CraftStructure;
import org.bukkit.craftbukkit.util.CraftLocation;
import org.jspecify.annotations.Nullable;

/**
 * Structure searches off the main thread, for {@code /locate structure} typed by a player and for exploration maps in loot.
 *
 * <p>{@link StructuresLocateEvent} is synchronous, so it fires here on the main thread and only the search runs on the
 * pool. {@code ChunkGenerator.findNearestMapStructure} skips the event for searches coming from the pool.
 *
 * <p>A map keeps its pending search in its custom data and is completed while a player carries it, so it survives
 * restarts and being moved around. A villager shows a pending map as out of stock until it has a target. Functions,
 * command blocks and the console search in place, as in Paper: they need the result at once.
 * So do maps that must point to unexplored structures ({@code treasure-maps.find-already-discovered: false}), because
 * that search marks the structure and could not be repeated with the same result.
 * {@code async-locator.enabled: false} in perf.yml does the same for everything.
 */
public final class DrakesAsyncLocator {
    private static final String PENDING = "drakes_map_search";
    private static final int MAX_FINISHED_MAPS = 1024;
    private static final int CHUNK_TIMEOUT_SECONDS = 60;

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2, LocatorThread::new);

    // Main thread only
    private static final Set<MapId> SEARCHING = new HashSet<>();
    private static final Map<MapId, FinishedMap> FINISHED = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<MapId, FinishedMap> eldest) {
            return this.size() > MAX_FINISHED_MAPS;
        }
    };

    private DrakesAsyncLocator() {}

    /** The structure position, or null if nothing was in range. */
    private record FinishedMap(@Nullable BlockPos target) {}

    private static final class LocatorThread extends Thread {
        private LocatorThread(final Runnable task) {
            super(task, "Drakes-AsyncLocator");
            this.setDaemon(true);
        }
    }

    /** Whether the event for the running search was already fired on the main thread. */
    public static boolean isLocatorThread() {
        return Thread.currentThread() instanceof LocatorThread;
    }

    /** A chunk of a world that is being unloaded never arrives: do not let it hold a pool thread. */
    public static void limitWait(final CompletableFuture<?> chunk) {
        if (isLocatorThread()) chunk.orTimeout(CHUNK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    public static boolean enabled() {
        return DrakesPerf.enabled() && DrakesPerf.cfg().getBoolean("async-locator.enabled", true);
    }

    /** Fires the event now and hands the result, or the error, to the callback on the main thread. */
    public static void search(
        final ServerLevel level, final HolderSet<Structure> structures, final BlockPos origin, final int radius,
        final BiConsumer<@Nullable Pair<BlockPos, Holder<Structure>>, @Nullable Throwable> onComplete
    ) {
        final List<org.bukkit.generator.structure.Structure> apiStructures = structures.stream().map(CraftStructure::minecraftHolderToBukkit).toList();
        if (!level.worldGenSettings.options().generateStructures() || apiStructures.isEmpty()) {
            onComplete.accept(null, null);
            return;
        }
        final StructuresLocateEvent event = new StructuresLocateEvent(
            level.getWorld(), CraftLocation.toBukkit(origin, level), apiStructures, radius, false
        );
        if (!event.callEvent()) {
            onComplete.accept(null, null);
            return;
        }
        if (event.getResult() != null) {
            onComplete.accept(Pair.of(
                MCUtil.toBlockPos(event.getResult().pos()), CraftStructure.bukkitToMinecraftHolder(event.getResult().structure())
            ), null);
            return;
        }
        final HolderSet<Structure> wanted = HolderSet.direct(CraftStructure::bukkitToMinecraftHolder, event.getStructures());
        final BlockPos from = CraftLocation.toBlockPos(event.getOrigin());
        final int maxRadius = event.getRadius();
        final boolean unexplored = event.shouldFindUnexplored();
        final MinecraftServer server = level.getServer();
        EXECUTOR.execute(() -> {
            Pair<BlockPos, Holder<Structure>> found = null;
            Throwable error = null;
            try {
                found = level.getChunkSource().getGenerator().findNearestMapStructure(level, wanted, from, maxRadius, unexplored);
            } catch (final Throwable t) {
                error = t;
                MinecraftServer.LOGGER.warn("[DrakesAsyncLocator] Structure search failed", t);
            }
            final Pair<BlockPos, Holder<Structure>> result = found;
            final Throwable failure = error;
            server.execute(() -> {
                // once the server has stopped, tasks run in place on the calling thread
                if (server.isSameThread()) onComplete.accept(result, failure);
            });
        });
    }

    /** Returns a map without a target yet, whose search has started, or the blank map if there is nothing to search. */
    public static ItemStack createPendingMap(
        final ItemStack original, final @Nullable Entity holder, final ServerLevel level, final TagKey<Structure> destination, final BlockPos origin, final int radius,
        final byte zoom, final Holder<MapDecorationType> decoration
    ) {
        final ItemStack map = MapItem.create(level, origin.getX(), origin.getZ(), zoom, true, true);
        final CompoundTag request = new CompoundTag();
        request.putString("destination", destination.location().toString());
        request.putString("decoration", decoration.getRegisteredName());
        request.putInt("x", origin.getX());
        request.putInt("y", origin.getY());
        request.putInt("z", origin.getZ());
        request.putInt("radius", radius);
        CustomData.update(DataComponents.CUSTOM_DATA, map, tag -> tag.put(PENDING, request));
        startMapSearch(level, map.get(DataComponents.MAP_ID), request, holder instanceof AbstractVillager villager ? villager : null);
        final ItemStack result = complete(map, level, null);
        return result == map ? map : original;
    }

    public static boolean isPending(final ItemStack stack) {
        final CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data != null && data.contains(PENDING);
    }

    /** Called for every map a player carries. */
    public static void tickMap(final ItemStack stack, final Player player) {
        if (!isPending(stack)) return;
        final ItemStack result = complete(stack, player.level(), null);
        if (result == stack) return;
        final Inventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (inventory.getItem(slot) == stack) {
                inventory.setItem(slot, result);
                return;
            }
        }
    }

    /** Called before a player sees the trades and when a search for this villager ends. */
    public static void updateOffers(final AbstractVillager villager) {
        // the open screen refers to trades by index, so nothing is removed until it is opened again
        final boolean mayRemove = !(villager.getTradingPlayer() instanceof ServerPlayer player && player.containerMenu instanceof MerchantMenu);
        villager.getOffers().removeIf(offer -> {
            final ItemStack result = offer.getResult();
            return isPending(result) && complete(result, villager.level(), villager) != result && mayRemove;
        });
    }

    /**
     * Completes a pending map if its search has ended, or restarts a search that a server stop cut short.
     * Returns the same stack, or a blank map if nothing was in range, as Paper leaves it.
     */
    private static ItemStack complete(final ItemStack stack, final Level anyLevel, final @Nullable AbstractVillager villager) {
        final CompoundTag request = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().getCompoundOrEmpty(PENDING);
        final MapId id = stack.get(DataComponents.MAP_ID);
        final MapItemSavedData saved = MapItem.getSavedData(id, anyLevel);
        if (saved == null) return stack;
        final FinishedMap finished = FINISHED.get(id);
        if (finished == null) {
            final ServerLevel level = anyLevel.getServer().getLevel(saved.dimension);
            if (level != null) startMapSearch(level, id, request, villager);
            return stack;
        }
        if (finished.target() == null) {
            final ItemStack blank = stack.transmuteCopy(Items.MAP);
            blank.remove(DataComponents.MAP_ID);
            CustomData.update(DataComponents.CUSTOM_DATA, blank, tag -> tag.remove(PENDING));
            return blank;
        }
        CustomData.update(DataComponents.CUSTOM_DATA, stack, tag -> tag.remove(PENDING));
        final Identifier decoration = Identifier.tryParse(request.getStringOr("decoration", ""));
        MapItemSavedData.addTargetDecoration(stack, finished.target(), "+", decoration == null
            ? MapDecorationTypes.RED_X
            : BuiltInRegistries.MAP_DECORATION_TYPE.get(decoration).<Holder<MapDecorationType>>map(h -> h).orElse(MapDecorationTypes.RED_X));
        return stack;
    }

    private static void startMapSearch(
        final ServerLevel level, final MapId id, final CompoundTag request, final @Nullable AbstractVillager villager
    ) {
        if (!SEARCHING.add(id)) return; // a failed search also stays here, so it is retried only after a restart
        final Identifier destination = Identifier.tryParse(request.getStringOr("destination", ""));
        final HolderSet<Structure> structures = destination == null ? null
            : level.registryAccess().lookupOrThrow(Registries.STRUCTURE).get(TagKey.create(Registries.STRUCTURE, destination)).orElse(null);
        if (structures == null) {
            finishMap(level, id, null);
            return;
        }
        final BlockPos origin = new BlockPos(request.getIntOr("x", 0), request.getIntOr("y", 0), request.getIntOr("z", 0));
        final boolean[] returned = new boolean[1];
        search(level, structures, origin, request.getIntOr("radius", 50), (found, error) -> {
            if (error != null) return;
            finishMap(level, id, found == null ? null : found.getFirst());
            // an immediate result is used by the caller, which may be building or walking the offers
            if (returned[0] && villager != null && !villager.isRemoved()) updateOffers(villager);
        });
        returned[0] = true;
    }

    private static void finishMap(final ServerLevel level, final MapId id, final @Nullable BlockPos target) {
        SEARCHING.remove(id);
        FINISHED.put(id, new FinishedMap(target));
        final MapItemSavedData old = MapItem.getSavedData(id, level);
        if (target == null || old == null) return;
        level.setMapData(id, MapItemSavedData.createFresh(target.getX(), target.getZ(), old.scale, true, true, level.dimension()));
        final ItemStack map = new ItemStack(Items.FILLED_MAP);
        map.set(DataComponents.MAP_ID, id);
        MapItem.renderBiomePreviewMap(level, map);
    }
}
