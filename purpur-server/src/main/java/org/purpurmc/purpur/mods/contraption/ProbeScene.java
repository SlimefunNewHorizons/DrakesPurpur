// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Escena de "Tiempos" de la etapa 0 del hito 7 y los bytes del NBT de 8 MiB. Solo tipos de Minecraft y de Java. */
public final class ProbeScene {
    private ProbeScene() {}

    /** Caja de 16 x 8 x 16 con esquina en {@code origin}: 64 cofres llenos arriba, 64 ejes debajo, el resto piedra. */
    public static List<BlockPos> build(ServerLevel level, BlockPos origin) {
        BlockState shaft = BuiltInRegistries.BLOCK.getValue(Identifier.parse("create:shaft")).defaultBlockState();
        List<BlockPos> out = new ArrayList<>(2048);
        for (int x = 0; x < 16; x++) for (int y = 0; y < 8; y++) for (int z = 0; z < 16; z++) {
            BlockPos p = origin.offset(x, y, z);
            boolean cell = x % 2 == 0 && z % 2 == 0;
            BlockState s = cell && y == 7 ? Blocks.CHEST.defaultBlockState() : cell && y == 6 ? shaft : Blocks.STONE.defaultBlockState();
            level.setBlock(p, s, Block.UPDATE_CLIENTS);
            if (level.getBlockEntity(p) instanceof ChestBlockEntity chest) {
                for (int i = 0; i < 27; i++) chest.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
            out.add(p);
        }
        return out;
    }

    /**
     * Escena de "Tiempos" para armar de verdad (el recorrido solo lleva lo que está pegado): una caja de 16 x 8 x 8 con
     * esquina en {@code origin}, de slime, con 64 cofres llenos (x y z pares, arriba), y solo los primeros {@code count}
     * bloques (por x, y, z). Los bloques del mod todavía no viajan, así que no hay ejes.
     */
    public static List<BlockPos> buildGlued(ServerLevel level, BlockPos origin, int count) {
        List<BlockPos> out = new ArrayList<>(count);
        for (int x = 0; x < 16 && out.size() < count; x++) for (int y = 0; y < 8 && out.size() < count; y++) for (int z = 0; z < 8 && out.size() < count; z++) {
            BlockPos p = origin.offset(x, y, z);
            boolean chest = x % 2 == 0 && z % 2 == 0 && y >= 6;
            level.setBlock(p, (chest ? Blocks.CHEST : Blocks.SLIME_BLOCK).defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            if (level.getBlockEntity(p) instanceof ChestBlockEntity c) {
                for (int i = 0; i < 27; i++) c.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
            out.add(p);
        }
        return out;
    }

    /** 128 arreglos de 65536 bytes (8 MiB) con semilla fija: la prueba de escritura y la de lectura rehacen los mismos. */
    public static ListTag bigNbt() {
        Random r = new Random(8_388_608L);
        ListTag list = new ListTag();
        for (int i = 0; i < 128; i++) {
            byte[] b = new byte[65536];
            r.nextBytes(b);
            list.add(new ByteArrayTag(b));
        }
        return list;
    }

    /** ¿Tiene {@code got} exactamente los bytes de {@link #bigNbt()}? */
    public static boolean isBigNbt(ListTag got) {
        ListTag want = bigNbt();
        if (got.size() != want.size()) return false;
        for (int i = 0; i < want.size(); i++) {
            if (!(got.get(i) instanceof ByteArrayTag a) || !java.util.Arrays.equals(a.getAsByteArray(), ((ByteArrayTag) want.get(i)).getAsByteArray())) return false;
        }
        return true;
    }
}
