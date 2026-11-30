package org.purpurmc.purpur.mods;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.block.Block;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;

/**
 * Ítems que marcan bloques (el brazo, como {@code ArmInteractionPointHandler.rightClickingBlocksSelectsThem} de Create):
 * el clic en uno de sus bloques no usa el bloque ni el ítem, solo avisa al mod. Mismo efecto que el
 * {@code UseBlockCallback} del loader Fabric.
 */
final class Selects implements Listener {
    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteract(PlayerInteractEvent e) {
        Block b = e.getClickedBlock();
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND || b == null || ModWorld.get() == null) {
            return;
        }
        ServerPlayer player = ((CraftPlayer) e.getPlayer()).getHandle();
        Registration.Selector sel = Registration.selector(player.getMainHandItem().getItem());
        if (sel == null || player.isSpectator()) {
            return;
        }
        ServerLevel level = ((CraftWorld) b.getWorld()).getHandle();
        BlockPos pos = new BlockPos(b.getX(), b.getY(), b.getZ());
        String id = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
        Direction face = CraftBlock.blockFaceToNotch(e.getBlockFace());
        if (!sel.blocks().contains(id) || face == null) {
            return;
        }
        e.setUseInteractedBlock(Event.Result.DENY);
        e.setUseItemInHand(Event.Result.DENY);
        ModWorld.get().select(level, pos, player, face, id, sel.modId());
    }
}
