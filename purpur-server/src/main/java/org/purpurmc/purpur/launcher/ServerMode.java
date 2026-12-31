package org.purpurmc.purpur.launcher;

import java.util.Locale;

/**
 * Las 7 opciones principales de ejecucion presentadas al iniciar el lanzador DrakesPurpur.
 */
public enum ServerMode {
    RUST_MODS(1, "Mods en Rust", "Carga solo mods nativos en Rust (.dll/.so/.dylib) sin plugins"),
    FORGE(2, "Mods en Forge", "Servidor Minecraft Forge"),
    NEOFORGE(3, "Mods en NeoForge", "Servidor NeoForge"),
    FABRIC(4, "Mods en Fabric", "Servidor Fabric"),
    PLUGINS_ONLY(5, "Solo plugins", "Solo plugins Bukkit/Paper/Purpur sin mods"),
    MODS_AND_PLUGINS(6, "Mods + plugins", "1 cargador de mods + carga nativa de plugins"),
    DUAL_MOD_LOADERS(7, "Mods de un tipo con otro tipo (ej. Forge + Fabric)", "Combina 2 cargadores via Sinytra Connector y analiza incompatibilidades");

    private final int menuNumber;
    private final String title;
    private final String description;

    ServerMode(int menuNumber, String title, String description) {
        this.menuNumber = menuNumber;
        this.title = title;
        this.description = description;
    }

    public int menuNumber() {
        return menuNumber;
    }

    public String title() {
        return title;
    }

    public String description() {
        return description;
    }

    public static ServerMode fromMenuNumber(int n) {
        for (ServerMode m : values()) {
            if (m.menuNumber == n) {
                return m;
            }
        }
        return null;
    }

    public static ServerMode fromName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        for (ServerMode m : values()) {
            if (m.name().equals(norm)) {
                return m;
            }
        }
        try {
            return fromMenuNumber(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
