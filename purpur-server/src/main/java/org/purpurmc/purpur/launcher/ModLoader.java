package org.purpurmc.purpur.launcher;

import java.util.Locale;

/**
 * Cargadores de mods soportados o evaluados por el lanzador multi-motor de DrakesPurpur.
 */
public enum ModLoader {
    NONE("none", "Ninguno"),
    RUST("rust", "Rust (FFM nativo)"),
    FORGE("forge", "Forge"),
    NEOFORGE("neoforge", "NeoForge"),
    FABRIC("fabric", "Fabric");

    private final String id;
    private final String displayName;

    ModLoader(String id, String displayName) {
        this.id = id;
        this.displayName = displayName;
    }

    public String id() {
        return id;
    }

    public String displayName() {
        return displayName;
    }

    public boolean isJavaModLoader() {
        return this == FORGE || this == NEOFORGE || this == FABRIC;
    }

    public static ModLoader fromString(String value) {
        if (value == null || value.isBlank()) {
            return NONE;
        }
        String norm = value.trim().toLowerCase(Locale.ROOT);
        for (ModLoader l : values()) {
            if (l.id.equals(norm) || l.name().toLowerCase(Locale.ROOT).equals(norm)) {
                return l;
            }
        }
        return switch (norm) {
            case "1", "rust-mods" -> RUST;
            case "2" -> FORGE;
            case "3" -> NEOFORGE;
            case "4" -> FABRIC;
            default -> NONE;
        };
    }
}
