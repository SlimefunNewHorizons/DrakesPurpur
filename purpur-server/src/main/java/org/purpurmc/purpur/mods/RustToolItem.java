package org.purpurmc.purpur.mods;

import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.context.UseOnContext;

/** Herramienta de un mod Rust (la llave): agachado, vanilla no llama al bloque, así que el clic se manda desde acá. */
public class RustToolItem extends Item {
    public RustToolItem(Properties props) {
        super(props);
    }

    @Override
    public InteractionResult useOn(UseOnContext c) {
        if (!(c.getLevel().getBlockState(c.getClickedPos()).getBlock() instanceof RustBlock b) || c.getPlayer() == null) {
            return InteractionResult.PASS;
        }
        if (!c.getLevel().isClientSide()) {
            ModWorld.get().interact(c.getLevel(), c.getClickedPos(), b, c.getPlayer(), c.getItemInHand(), c.getClickedFace(),
                c.getClickLocation());
        }
        return InteractionResult.SUCCESS;
    }
}
