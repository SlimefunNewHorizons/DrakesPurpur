package org.purpurmc.purpur.mods;

import java.util.function.BiFunction;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.block.CraftBlockEntityState;
import org.bukkit.craftbukkit.block.CraftBlockStates;

/**
 * Estado de Bukkit de los bloques de mods Rust. Sin una fábrica para su {@code BlockEntityType}, Paper cae en la de
 * por defecto, que exige que no haya block entity: {@code CraftBlock.getState()} lanza y, por ejemplo, el server
 * descarta la rotura del bloque por un jugador (el cliente lo ve roto y vuelve a aparecer).
 */
final class RustBlockState extends CraftBlockEntityState<RustBlockEntity> {
    RustBlockState(World world, RustBlockEntity blockEntity) {
        super(world, blockEntity);
    }

    private RustBlockState(RustBlockState state, Location location) {
        super(state, location);
    }

    @Override
    public RustBlockState copy() {
        return new RustBlockState(this, null);
    }

    @Override
    public RustBlockState copy(Location location) {
        return new RustBlockState(this, location);
    }

    /** Registra la fábrica en {@code CraftBlockStates} (sus métodos de registro son privados). */
    static void register() throws ReflectiveOperationException {
        Class<?> factoryClass = Class.forName(CraftBlockStates.class.getName() + "$BlockEntityStateFactory");
        var ctor = factoryClass.getDeclaredConstructor(Class.class, BiFunction.class, BlockEntityType.class);
        ctor.setAccessible(true);
        BiFunction<World, RustBlockEntity, RustBlockState> make = RustBlockState::new;
        Object factory = ctor.newInstance(RustBlockState.class, make, Registration.blockEntityType());
        Class<?> baseFactory = Class.forName(CraftBlockStates.class.getName() + "$BlockStateFactory");
        var register = CraftBlockStates.class.getDeclaredMethod("register", BlockEntityType.class, baseFactory);
        register.setAccessible(true);
        register.invoke(null, Registration.blockEntityType(), factory);
    }
}
