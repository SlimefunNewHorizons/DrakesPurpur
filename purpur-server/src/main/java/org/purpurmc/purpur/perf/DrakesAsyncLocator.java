package org.purpurmc.purpur.perf;

import com.mojang.datafixers.util.Pair;
import io.papermc.paper.event.world.StructuresLocateEvent;
import io.papermc.paper.util.MCUtil;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.item.component.MapDecorations;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.saveddata.maps.MapDecorationType;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.AABB;
import org.bukkit.craftbukkit.generator.structure.CraftStructure;
import org.bukkit.craftbukkit.util.CraftLocation;
import org.jspecify.annotations.Nullable;

/**
 * Structure searches for {@code /locate structure} and exploration maps, off the main thread.
 *
 * <p>{@link StructuresLocateEvent} is synchronous, so it fires here on the main thread and only the search itself runs
 * on the pool. {@code ChunkGenerator.findNearestMapStructure} skips the event for searches coming from the pool.
 * With {@code async-locator.enabled: false} in perf.yml the search runs in place, as in Paper.
 */
public final class DrakesAsyncLocator {
    private static final int MAX_FINISHED_MAPS = 1024;

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2, LocatorThread::new);

    /** Finished maps by id, for stacks that were moved while the search was running. Main thread only. */
    private static final Map<MapId, ItemStack> FINISHED_MAPS = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<MapId, ItemStack> eldest) {
            return this.size() > MAX_FINISHED_MAPS;
        }
    };

    private DrakesAsyncLocator() {}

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

    public static Search begin(
        final ServerLevel level, final TagKey<Structure> tag, final BlockPos origin, final int radius, final boolean createReference
    ) {
        final HolderSet<Structure> structures = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).get(tag).orElse(null);
        return structures == null ? finished(level, null) : begin(level, structures, origin, radius, createReference);
    }

    /** Starts a search. The returned one is either finished already or still needs {@link Search#start}. */
    public static Search begin(
        final ServerLevel level, final HolderSet<Structure> structures, final BlockPos origin, final int radius, final boolean createReference
    ) {
        if (!DrakesPerf.enabled() || !DrakesPerf.cfg().getBoolean("async-locator.enabled", true)) {
            return finished(level, level.getChunkSource().getGenerator().findNearestMapStructure(level, structures, origin, radius, createReference));
        }
        if (!level.worldGenSettings.options().generateStructures()) {
            return finished(level, null);
        }
        final List<org.bukkit.generator.structure.Structure> apiStructures = structures.stream().map(CraftStructure::minecraftHolderToBukkit).toList();
        if (apiStructures.isEmpty()) {
            return finished(level, null);
        }
        final StructuresLocateEvent event = new StructuresLocateEvent(
            level.getWorld(), CraftLocation.toBukkit(origin, level), apiStructures, radius, createReference
        );
        if (!event.callEvent()) {
            return finished(level, null);
        }
        if (event.getResult() != null) {
            return finished(level, Pair.of(
                MCUtil.toBlockPos(event.getResult().pos()), CraftStructure.bukkitToMinecraftHolder(event.getResult().structure())
            ));
        }
        final HolderSet<Structure> wanted = HolderSet.direct(CraftStructure::bukkitToMinecraftHolder, event.getStructures());
        final BlockPos from = CraftLocation.toBlockPos(event.getOrigin());
        final int maxRadius = event.getRadius();
        final boolean reference = event.shouldFindUnexplored();
        return new Search(level, null, () -> level.getChunkSource().getGenerator().findNearestMapStructure(level, wanted, from, maxRadius, reference));
    }

    private static Search finished(final ServerLevel level, final @Nullable Pair<BlockPos, Holder<Structure>> result) {
        return new Search(level, result, null);
    }

    /** Adds the marker to a carried map whose search ended after the stack had been moved. */
    public static void refresh(final ItemStack stack) {
        if (FINISHED_MAPS.isEmpty()) return;
        final MapId id = stack.get(DataComponents.MAP_ID);
        final ItemStack finished = id == null ? null : FINISHED_MAPS.get(id);
        if (finished != null) copyMarker(finished, stack);
    }

    private static void copyMarker(final ItemStack finished, final ItemStack stack) {
        // the client reads these from the stack, the rest of the map lives in the saved data
        if (!stack.getOrDefault(DataComponents.MAP_DECORATIONS, MapDecorations.EMPTY).decorations().isEmpty()) return;
        stack.set(DataComponents.MAP_DECORATIONS, finished.get(DataComponents.MAP_DECORATIONS));
        stack.set(DataComponents.MAP_COLOR, finished.get(DataComponents.MAP_COLOR));
    }

    @FunctionalInterface
    private interface Task {
        @Nullable Pair<BlockPos, Holder<Structure>> run();
    }

    public static final class Search {
        private final ServerLevel level;
        private final @Nullable Pair<BlockPos, Holder<Structure>> result;
        private final @Nullable Task task;

        private Search(final ServerLevel level, final @Nullable Pair<BlockPos, Holder<Structure>> result, final @Nullable Task task) {
            this.level = level;
            this.result = result;
            this.task = task;
        }

        public boolean pending() {
            return this.task != null;
        }

        public @Nullable Pair<BlockPos, Holder<Structure>> result() {
            return this.result;
        }

        public @Nullable BlockPos position() {
            return this.result == null ? null : this.result.getFirst();
        }

        /** Runs the search on the pool and hands the result, or the error, back to the main thread. */
        public void start(final BiConsumer<@Nullable Pair<BlockPos, Holder<Structure>>, @Nullable Throwable> onComplete) {
            final MinecraftServer server = this.level.getServer();
            EXECUTOR.execute(() -> {
                Pair<BlockPos, Holder<Structure>> found = null;
                Throwable error = null;
                try {
                    found = this.task.run();
                } catch (final Throwable t) {
                    error = t;
                    MinecraftServer.LOGGER.warn("[DrakesAsyncLocator] Structure search failed", t);
                }
                final Pair<BlockPos, Holder<Structure>> result = found;
                final Throwable failure = error;
                server.execute(() -> onComplete.accept(result, failure));
            });
        }

        /** Returns a map at once and completes it when the search ends. */
        public ItemStack startMap(
            final BlockPos origin, final byte zoom, final Holder<MapDecorationType> decoration, final @Nullable Entity holder
        ) {
            final ItemStack map = MapItem.create(this.level, origin.getX(), origin.getZ(), zoom, true, true);
            final MapId id = map.get(DataComponents.MAP_ID);
            this.start((found, error) -> {
                if (found != null) {
                    final BlockPos target = found.getFirst();
                    this.level.setMapData(id, MapItemSavedData.createFresh(target.getX(), target.getZ(), zoom, true, true, this.level.dimension()));
                    final ItemStack finished = new ItemStack(Items.FILLED_MAP);
                    finished.set(DataComponents.MAP_ID, id);
                    MapItem.renderBiomePreviewMap(this.level, finished);
                    MapItemSavedData.addTargetDecoration(finished, target, "+", decoration);
                    FINISHED_MAPS.put(id, finished);
                    this.forEachCopy(id, origin, holder, stack -> {
                        copyMarker(finished, stack);
                        return stack;
                    });
                } else if (error == null) {
                    // nothing in range: Paper leaves the blank map in loot and drops the trade
                    this.forEachCopy(id, origin, holder, stack -> {
                        final ItemStack blank = stack.transmuteCopy(Items.MAP);
                        blank.remove(DataComponents.MAP_ID);
                        return blank;
                    });
                }
            });
            return map;
        }

        private void forEachCopy(
            final MapId id, final BlockPos origin, final @Nullable Entity holder, final UnaryOperator<ItemStack> change
        ) {
            if (holder instanceof AbstractVillager villager && !villager.isRemoved()) {
                for (final MerchantOffer offer : new ArrayList<>(villager.getOffers())) {
                    if (matches(offer.getResult(), id) && change.apply(offer.getResult()) != offer.getResult()) {
                        villager.getOffers().remove(offer);
                    }
                }
            }
            for (final ServerPlayer player : this.level.getServer().getPlayerList().getPlayers()) {
                changeIn(player.getInventory(), id, change);
                changeIn(player.getEnderChestInventory(), id, change);
                for (final Slot slot : player.containerMenu.slots) {
                    if (matches(slot.getItem(), id)) changeIn(slot.container, id, change); // also covers chest minecarts
                }
                final ItemStack carried = player.containerMenu.getCarried();
                if (matches(carried, id)) player.containerMenu.setCarried(change.apply(carried));
            }
            for (final BlockPos pos : BlockPos.betweenClosed(origin.offset(-2, -2, -2), origin.offset(2, 2, 2))) {
                if (!this.level.isLoaded(pos)) continue;
                final BlockEntity blockEntity = this.level.getBlockEntity(pos);
                // reading a container with a pending loot table would roll its loot
                if (blockEntity instanceof RandomizableContainer loot && loot.getLootTable() != null) continue;
                if (blockEntity instanceof Container container) changeIn(container, id, change);
            }
            for (final Entity entity : this.level.getEntities((Entity) null, new AABB(origin).inflate(8.0), e -> e instanceof ItemEntity || e instanceof Container)) {
                if (entity instanceof ItemEntity item) {
                    if (matches(item.getItem(), id)) item.setItem(change.apply(item.getItem()));
                } else if (!(entity instanceof ContainerEntity loot && loot.getContainerLootTable() != null)) {
                    changeIn((Container) entity, id, change);
                }
            }
        }

        private static void changeIn(final Container container, final MapId id, final UnaryOperator<ItemStack> change) {
            for (int i = 0; i < container.getContainerSize(); i++) {
                final ItemStack stack = container.getItem(i);
                if (matches(stack, id)) container.setItem(i, change.apply(stack));
            }
        }

        private static boolean matches(final ItemStack stack, final MapId id) {
            return stack.is(Items.FILLED_MAP) && id.equals(stack.get(DataComponents.MAP_ID));
        }
    }
}
