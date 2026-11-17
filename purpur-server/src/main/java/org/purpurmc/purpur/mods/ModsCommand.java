package org.purpurmc.purpur.mods;

import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

/** {@code /mods}: lista los mods Rust y su estado. Solo informa; no carga nada. */
final class ModsCommand extends Command {
    ModsCommand() {
        super("mods", "Lista los mods Rust cargados", "/mods", List.of());
    }

    @Override
    public boolean execute(CommandSender sender, String label, String[] args) {
        List<RustMod> mods = DrakesMods.mods();
        sender.sendMessage(Component.text("Mods (" + mods.size() + ")", NamedTextColor.GOLD));
        for (RustMod m : mods) {
            if (m.active()) {
                var r = m.registry();
                sender.sendMessage(Component.text("  " + m.id() + "  " + m.version() + "  activo", NamedTextColor.GREEN)
                    .append(Component.text("  bloques: " + r.blocks().size() + "  items: " + r.items().size()
                        + "  recetas: " + r.recipes().size(), NamedTextColor.GRAY)));
            } else {
                sender.sendMessage(Component.text("  " + m.id() + "  " + m.version() + "  desactivado (" + m.reason() + ")",
                    NamedTextColor.RED));
            }
        }
        return true;
    }
}
