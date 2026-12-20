package org.purpurmc.purpur.perf;

import com.mojang.datafixers.util.Pair;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.item.component.MapDecorations;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.saveddata.maps.MapDecorationType;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

public final class DrakesAsyncLocator {
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(
        2,
        Thread.ofPlatform().name("Drakes-AsyncLocator-", 0).daemon(true).factory()
    );

    private DrakesAsyncLocator() {}

    public static void locateStructureTagAsync(
        final ServerLevel level,
        final TagKey<Structure> destination,
        final BlockPos origin,
        final int searchRadius,
        final boolean skipKnownStructures,
        final Consumer<@Nullable BlockPos> onComplete
    ) {
        final MinecraftServer server = level.getServer();
        EXECUTOR.execute(() -> {
            BlockPos found = null;
            try {
                found = level.findNearestMapStructure(destination, origin, searchRadius, skipKnownStructures);
            } catch (Throwable t) {
                MinecraftServer.LOGGER.warn("[DrakesAsyncLocator] Failed async structure lookup for {}", destination.location(), t);
            }
            final BlockPos result = found;
            server.execute(() -> onComplete.accept(result));
        });
    }

    public static void locateStructureSetAsync(
        final ServerLevel level,
        final HolderSet<Structure> target,
        final BlockPos origin,
        final int searchRadius,
        final boolean skipKnownStructures,
        final Consumer<@Nullable Pair<BlockPos, Holder<Structure>>> onComplete
    ) {
        final MinecraftServer server = level.getServer();
        EXECUTOR.execute(() -> {
            Pair<BlockPos, Holder<Structure>> found = null;
            try {
                found = level.getChunkSource().getGenerator().findNearestMapStructure(
                    level, target, origin, searchRadius, skipKnownStructures
                );
            } catch (Throwable t) {
                MinecraftServer.LOGGER.warn("[DrakesAsyncLocator] Failed async /locate structure lookup", t);
            }
            final Pair<BlockPos, Holder<Structure>> result = found;
            server.execute(() -> onComplete.accept(result));
        });
    }

    public static void applyFoundStructureToMap(
        final ServerLevel level,
        final MapId mapId,
        final BlockPos targetPos,
        final byte zoom,
        final Holder<MapDecorationType> decoration,
        final @Nullable Vec3 lootPos
    ) {
        final MapItemSavedData fresh = MapItemSavedData.createFresh(
            targetPos.getX(), targetPos.getZ(), zoom, true, true, level.dimension()
        );
        level.setMapData(mapId, fresh);

        final ItemStack template = new ItemStack(Items.FILLED_MAP);
        template.set(DataComponents.MAP_ID, mapId);
        MapItem.renderBiomePreviewMap(level, template);
        MapItemSavedData.addTargetDecoration(template, targetPos, "+", decoration);
        final MapDecorations decorations = template.get(DataComponents.MAP_DECORATIONS);

        if (decorations == null) {
            return;
        }

        // Update matching map stacks in online players' inventories and carried slots
        for (ServerPlayer player : level.getServer().getPlayerList().getPlayers()) {
            updateContainer(player.getInventory(), mapId, decorations);
            updateContainer(player.getEnderChestInventory(), mapId, decorations);
            final ItemStack carried = player.containerMenu.getCarried();
            if (matchesMapId(carried, mapId)) {
                carried.set(DataComponents.MAP_DECORATIONS, decorations);
            }
        }

        // Update nearby chest/container block entities around lootPos if applicable
        if (lootPos != null) {
            final BlockPos center = BlockPos.containing(lootPos);
            for (int dx = -2; dx <= 2; dx++) {
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        final BlockPos bp = center.offset(dx, dy, dz);
                        if (!level.isLoaded(bp)) continue;
                        final BlockEntity be = level.getBlockEntity(bp);
                        if (be instanceof Container container) {
                            updateContainer(container, mapId, decorations);
                        }
                    }
                }
            }
        }
    }

    private static void updateContainer(final Container container, final MapId mapId, final MapDecorations decorations) {
        final int size = container.getContainerSize();
        for (int i = 0; i < size; i++) {
            final ItemStack stack = container.getItem(i);
            if (matchesMapId(stack, mapId)) {
                stack.set(DataComponents.MAP_DECORATIONS, decorations);
            }
        }
    }

    private static boolean matchesMapId(final ItemStack stack, final MapId mapId) {
        return !stack.isEmpty() && stack.is(Items.FILLED_MAP) && mapId.equals(stack.get(DataComponents.MAP_ID));
    }
}
