package org.purpurmc.purpur.mods;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Registra en los registros de Minecraft (antes de congelarlos) los bloques, ítems y la block entity de los mods Rust,
 * en el mismo orden que el Drakes Rust Loader de Fabric: así cliente y server numeran igual. Lo comprueba {@link #fingerprint()}.
 */
public final class Registration {
    public static final String NAMESPACE = "drakes_rust_loader";
    private static BlockEntityType<RustBlockEntity> type;
    private static final List<Block> MOD_BLOCKS = new ArrayList<>();

    /** Ítem que marca bloques en vez de usarse sobre ellos (el brazo de Create): su mod y los ids que marca. */
    public record Selector(String modId, Set<String> blocks) {}

    private static final Map<Item, Selector> SELECTORS = new HashMap<>();

    public static Selector selector(Item item) {
        return SELECTORS.get(item);
    }

    private Registration() {}

    public static BlockEntityType<RustBlockEntity> blockEntityType() {
        return type;
    }

    static void registerAll(List<RustMod> mods) {
        for (RustMod mod : mods) {
            ModRegistry r = mod.registry();
            Map<String, Block> byItem = new HashMap<>();
            for (ModRegistry.BlockDef b : r.blocks()) {
                ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK, Identifier.parse(b.id()));
                BlockBehaviour.Properties props = BlockBehaviour.Properties.of().setId(key).strength(1.5f, 6f).noOcclusion().sound(SoundType.WOOD);
                Block block = Registry.register(BuiltInRegistries.BLOCK, key, new RustBlock(props, mod.id(), b));
                // Igual que Blocks (vanilla) y que Fabric al registrar: los estados nuevos van al final del mapa global.
                for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                    Block.BLOCK_STATE_REGISTRY.add(state);
                    state.initCache();
                }
                MOD_BLOCKS.add(block);
                String actor = r.contraption() == null ? null : r.contraption().actors().get(b.id());
                if (actor != null) {
                    org.purpurmc.purpur.mods.contraption.Actors.KINDS.put(block, actor);
                }
                // BlockItem solo para el ítem con el id del bloque (la cinta suelta el conector, que no la coloca).
                byItem.put(b.id(), block);
            }
            for (ModRegistry.ItemDef i : r.items()) {
                ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, Identifier.parse(i.id()));
                Item.Properties props = new Item.Properties().setId(key);
                Block block = byItem.get(i.id());
                if (block != null) {
                    props.useBlockDescriptionPrefix();
                }
                props.component(DataComponents.ITEM_NAME, Component.literal(i.name()));
                // Gafas: van en la cabeza (el cuadro lo dibuja el cliente); llave: clic agachado en bloques.
                if (i.head()) {
                    props.component(DataComponents.EQUIPPABLE,
                        net.minecraft.world.item.equipment.Equippable.builder(net.minecraft.world.entity.EquipmentSlot.HEAD).build());
                }
                if (i.durability() > 0) {
                    props.durability(i.durability());
                }
                Item item = Registry.register(BuiltInRegistries.ITEM, key,
                    block != null ? new BlockItem(block, props) : i.tool() ? new RustToolItem(props) : new Item(props));
                if (i.glue()) {
                    org.purpurmc.purpur.mods.contraption.Glue.ITEMS.add(item);
                }
                if (item instanceof BlockItem bi) {
                    bi.registerBlocks(Item.BY_BLOCK, bi);
                }
                if (!i.selects().isEmpty()) {
                    SELECTORS.put(item, new Selector(mod.id(), Set.copyOf(i.selects())));
                }
            }
        }
        type = Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, Identifier.fromNamespaceAndPath(NAMESPACE, "rust_block"),
            new BlockEntityType<>(RustBlockEntity::new, Set.copyOf(MOD_BLOCKS)));
    }

    /** Huella de los registros con los ids reales (ver {@link Fingerprint}). */
    static String fingerprint() {
        List<Fingerprint.Entry> entries = new ArrayList<>();
        for (Block b : MOD_BLOCKS) {
            entries.add(new Fingerprint.Entry(BuiltInRegistries.BLOCK.getKey(b).toString(), BuiltInRegistries.BLOCK.getId(b),
                Block.BLOCK_STATE_REGISTRY.getId(b.defaultBlockState())));
        }
        return Fingerprint.of(BuiltInRegistries.BLOCK.size(), BuiltInRegistries.ITEM.size(), BuiltInRegistries.BLOCK_ENTITY_TYPE.size(),
            Block.BLOCK_STATE_REGISTRY.size(), entries);
    }
}
