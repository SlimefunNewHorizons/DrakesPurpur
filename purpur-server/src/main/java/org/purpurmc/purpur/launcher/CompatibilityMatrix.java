package org.purpurmc.purpur.launcher;

/**
 * Matriz real de compatibilidad entre las 7 opciones de cargador y las versiones de Minecraft.
 * Nunca inventa ni simula compatibilidades inexistentes: indica exactamente cuando algo corre
 * nativo en DrakesPurpur 26.2, cuando requiere descarga oficial de otro motor, cuando exige JAR
 * manual y cuando es tecnicamente incompatible.
 */
public final class CompatibilityMatrix {

    public enum SupportLevel {
        NATIVE_PURPUR,
        MANAGED_DOWNLOAD,
        MANUAL_JAR_ONLY,
        UNSUPPORTED
    }

    public enum EngineKind {
        DRAKES_PURPUR_NATIVE("drakespurpur-native"),
        PURPUR_OR_PAPER_EXTERNAL("purpur-paper"),
        FORGE("forge"),
        NEOFORGE("neoforge"),
        FABRIC("fabric"),
        ARCLIGHT("arclight"),
        CONNECTOR_FORGE_FABRIC("connector-forge-fabric"),
        CONNECTOR_NEOFORGE_FABRIC("connector-neoforge-fabric"),
        CUSTOM_JAR("custom");

        private final String key;

        EngineKind(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    public record SupportPlan(
        SupportLevel level,
        EngineKind engine,
        int requiredJavaMajor,
        boolean usesModsDir,
        boolean usesPluginsDir,
        boolean usesConnector,
        String summary,
        String warningOrReason
    ) {
        public boolean isSupported() {
            return level != SupportLevel.UNSUPPORTED;
        }
    }

    private CompatibilityMatrix() {}

    public static SupportPlan evaluate(ServerMode mode, ModLoader primary, ModLoader secondary, GameVersion version) {
        if (mode == null || version == null) {
            return unsupported("Modo o version no especificada.");
        }
        ModLoader p = primary == null ? ModLoader.NONE : primary;
        ModLoader s = secondary == null ? ModLoader.NONE : secondary;

        return switch (mode) {
            case RUST_MODS -> evalRustOnly(version);
            case PLUGINS_ONLY -> evalPluginsOnly(version);
            case FORGE -> evalForge(version);
            case NEOFORGE -> evalNeoForge(version);
            case FABRIC -> evalFabric(version);
            case MODS_AND_PLUGINS -> evalModsAndPlugins(p, version);
            case DUAL_MOD_LOADERS -> evalDualLoaders(p, s, version);
        };
    }

    private static SupportPlan evalRustOnly(GameVersion v) {
        if (v == GameVersion.V26_2_NATIVE) {
            return new SupportPlan(SupportLevel.NATIVE_PURPUR, EngineKind.DRAKES_PURPUR_NATIVE, 25,
                true, false, false,
                "DrakesPurpur 26.2 nativo con cargador FFM de mods en Rust (sin plugins)", "");
        }
        return unsupported("El cargador nativo de mods en Rust solo esta integrado en DrakesPurpur 26.2 (no existe en " + v.mcVersion() + ").");
    }

    private static SupportPlan evalPluginsOnly(GameVersion v) {
        if (v == GameVersion.V26_2_NATIVE) {
            return new SupportPlan(SupportLevel.NATIVE_PURPUR, EngineKind.DRAKES_PURPUR_NATIVE, 25,
                false, true, false,
                "DrakesPurpur 26.2 nativo (solo plugins Bukkit/Paper/Purpur)", "");
        }
        String warn = switch (v) {
            case V1_12_2 -> "Paper 1.12.2 requiere Java 8 (Purpur no tuvo builds oficiales para 1.12.2).";
            case V26_1_2, V26_4 -> "Si Purpur/Paper aun no publican build oficial para " + v.mcVersion() + ", indica custom-server-jar en drakes-data/launcher.yml.";
            default -> "";
        };
        return new SupportPlan(SupportLevel.MANAGED_DOWNLOAD, EngineKind.PURPUR_OR_PAPER_EXTERNAL, v.requiredJavaMajor(),
            false, true, false,
            "Servidor Purpur/Paper externo para Minecraft " + v.mcVersion() + " (solo plugins)", warn);
    }

    private static SupportPlan evalForge(GameVersion v) {
        String warn = v.mcVersion().startsWith("26.")
            ? "Version " + v.mcVersion() + ": si Forge aun no publica installer en promotions_slim.json, usa custom-server-jar."
            : "";
        return new SupportPlan(SupportLevel.MANAGED_DOWNLOAD, EngineKind.FORGE, v.requiredJavaMajor(),
            true, false, false,
            "Servidor oficial Minecraft Forge " + v.mcVersion(), warn);
    }

    private static SupportPlan evalNeoForge(GameVersion v) {
        return switch (v) {
            case V1_12_2, V1_18_2, V1_19_2 ->
                unsupported("NeoForge nacio en Minecraft 1.20.1 y no existe para " + v.mcVersion() + ". Usa Forge para " + v.mcVersion() + ".");
            case V1_20_1, V1_21_1, V26_1_2, V26_2_NATIVE, V26_4 -> {
                String warn = v.mcVersion().startsWith("26.")
                    ? "Version " + v.mcVersion() + ": si NeoForge aun no tiene build en maven-metadata.xml, usa custom-server-jar."
                    : "";
                yield new SupportPlan(SupportLevel.MANAGED_DOWNLOAD, EngineKind.NEOFORGE, v.requiredJavaMajor(),
                    true, false, false,
                    "Servidor oficial NeoForge " + v.mcVersion(), warn);
            }
        };
    }

    private static SupportPlan evalFabric(GameVersion v) {
        if (v == GameVersion.V1_12_2) {
            return new SupportPlan(SupportLevel.MANUAL_JAR_ONLY, EngineKind.CUSTOM_JAR, v.requiredJavaMajor(),
                true, false, false,
                "Fabric 1.12.2 requiere Legacy Fabric manual (custom-server-jar)",
                "Fabric oficial soporta desde 1.14+; para 1.12.2 coloca el JAR de Legacy Fabric en custom-server-jar.");
        }
        return new SupportPlan(SupportLevel.MANAGED_DOWNLOAD, EngineKind.FABRIC, v.requiredJavaMajor(),
            true, false, false,
            "Servidor oficial Fabric " + v.mcVersion(), "");
    }

    private static SupportPlan evalModsAndPlugins(ModLoader p, GameVersion v) {
        return switch (p) {
            case RUST -> {
                if (v == GameVersion.V26_2_NATIVE) {
                    yield new SupportPlan(SupportLevel.NATIVE_PURPUR, EngineKind.DRAKES_PURPUR_NATIVE, 25,
                        true, true, false,
                        "DrakesPurpur 26.2 nativo (mods en Rust + plugins Bukkit/Paper/Purpur)", "");
                }
                yield unsupported("Mods en Rust + plugins solo corre de forma nativa en DrakesPurpur 26.2 (no en " + v.mcVersion() + ").");
            }
            case FORGE -> switch (v) {
                case V1_18_2, V1_19_2, V1_20_1, V1_21_1 ->
                    new SupportPlan(SupportLevel.MANAGED_DOWNLOAD, EngineKind.ARCLIGHT, v.requiredJavaMajor(),
                        true, true, false,
                        "Arclight (Forge + Bukkit/Spigot/Paper plugins) para " + v.mcVersion(), "");
                case V1_12_2 ->
                    new SupportPlan(SupportLevel.MANUAL_JAR_ONLY, EngineKind.CUSTOM_JAR, 8,
                        true, true, false,
                        "Forge + Plugins en 1.12.2 via Mohist/CatServer manual (custom-server-jar)",
                        "Arclight no soporta 1.12.2; coloca el JAR de Mohist/CatServer 1.12.2 en custom-server-jar.");
                case V26_1_2, V26_2_NATIVE, V26_4 ->
                    new SupportPlan(SupportLevel.MANUAL_JAR_ONLY, EngineKind.CUSTOM_JAR, 25,
                        true, true, false,
                        "Forge + Plugins en " + v.mcVersion() + " requiere JAR hibrido manual (custom-server-jar)",
                        "No existe build oficial de Arclight para " + v.mcVersion() + ". Usa Rust+Plugins en 26.2 o indica un JAR hibrido en custom-server-jar.");
            };
            case NEOFORGE -> switch (v) {
                case V1_21_1 ->
                    new SupportPlan(SupportLevel.MANAGED_DOWNLOAD, EngineKind.ARCLIGHT, 21,
                        true, true, false,
                        "Arclight (NeoForge + Bukkit/Spigot/Paper plugins) para 1.21.1", "");
                case V1_20_1, V26_1_2, V26_2_NATIVE, V26_4 ->
                    new SupportPlan(SupportLevel.MANUAL_JAR_ONLY, EngineKind.CUSTOM_JAR, v.requiredJavaMajor(),
                        true, true, false,
                        "NeoForge + Plugins en " + v.mcVersion() + " requiere JAR hibrido manual (custom-server-jar)",
                        "Arclight NeoForge oficial apunta a 1.21.1; coloca un JAR compatible en custom-server-jar si dispones de el.");
                case V1_12_2, V1_18_2, V1_19_2 ->
                    unsupported("NeoForge no existe para Minecraft " + v.mcVersion() + ".");
            };
            case FABRIC -> switch (v) {
                case V1_20_1, V1_21_1 ->
                    new SupportPlan(SupportLevel.MANAGED_DOWNLOAD, EngineKind.ARCLIGHT, v.requiredJavaMajor(),
                        true, true, false,
                        "Arclight (Fabric + Bukkit/Spigot/Paper plugins) para " + v.mcVersion(), "");
                case V1_18_2, V1_19_2, V26_1_2, V26_2_NATIVE, V26_4 ->
                    new SupportPlan(SupportLevel.MANUAL_JAR_ONLY, EngineKind.CUSTOM_JAR, v.requiredJavaMajor(),
                        true, true, false,
                        "Fabric + Plugins en " + v.mcVersion() + " requiere Cardboard/Banner/Arclight manual (custom-server-jar)",
                        "Para " + v.mcVersion() + " coloca el JAR de Banner/Cardboard/Arclight compatible en custom-server-jar.");
                case V1_12_2 ->
                    unsupported("No existe soporte oficial de Fabric + plugins Bukkit para 1.12.2.");
            };
            case NONE -> unsupported("Debes elegir exactamente 1 cargador de mods para la opcion 6 (Mods + plugins).");
        };
    }

    private static SupportPlan evalDualLoaders(ModLoader p, ModLoader s, GameVersion v) {
        if (p == ModLoader.NONE || s == ModLoader.NONE || p == s) {
            return unsupported("La opcion 7 requiere 2 cargadores distintos (por ejemplo Forge + Fabric o NeoForge + Fabric).");
        }
        boolean forgeFabric = (p == ModLoader.FORGE && s == ModLoader.FABRIC) || (p == ModLoader.FABRIC && s == ModLoader.FORGE);
        boolean neoFabric = (p == ModLoader.NEOFORGE && s == ModLoader.FABRIC) || (p == ModLoader.FABRIC && s == ModLoader.NEOFORGE);

        if (forgeFabric && v == GameVersion.V1_20_1) {
            return new SupportPlan(SupportLevel.MANAGED_DOWNLOAD, EngineKind.CONNECTOR_FORGE_FABRIC, 17,
                true, false, true,
                "Forge 1.20.1 + Fabric via Sinytra Connector + Forgified Fabric API",
                "Mods incompatibles a nivel de Mixin/ASM o bytecode irreconciliable seran mitigados o reportados antes de iniciar.");
        }
        if (neoFabric && v == GameVersion.V26_1_2) {
            return unsupported("Sinytra Connector no soporta 26.1.2 todavia; solo existe puente real en Forge 1.20.1 + Fabric y NeoForge 1.21.1 + Fabric.");
        }
        if (neoFabric && v == GameVersion.V1_21_1) {
            return new SupportPlan(SupportLevel.MANAGED_DOWNLOAD, EngineKind.CONNECTOR_NEOFORGE_FABRIC, 21,
                true, false, true,
                "NeoForge 1.21.1 + Fabric via Sinytra Connector + Forgified Fabric API",
                "Mods incompatibles a nivel de Mixin/ASM o bytecode irreconciliable seran mitigados o reportados antes de iniciar.");
        }
        if (p == ModLoader.RUST || s == ModLoader.RUST) {
            return unsupported("Los mods en Rust (FFM nativo de DrakesPurpur 26.2) no pueden mezclarse en el mismo proceso con Forge/NeoForge/Fabric porque usan runtimes y ABI distintos.");
        }
        if ((p == ModLoader.FORGE && s == ModLoader.NEOFORGE) || (p == ModLoader.NEOFORGE && s == ModLoader.FORGE)) {
            return unsupported("Forge y NeoForge no pueden ejecutarse juntos en la misma JVM (modifican las mismas clases base de Vanilla y FML con paquetes incompatibles).");
        }
        return unsupported("No existe puente real para combinar " + p.displayName() + " + " + s.displayName() + " en Minecraft " + v.mcVersion()
            + ". Combinaciones reales soportadas: Forge + Fabric en 1.20.1 y NeoForge + Fabric en 1.21.1 (via Sinytra Connector).");
    }

    private static SupportPlan unsupported(String reason) {
        return new SupportPlan(SupportLevel.UNSUPPORTED, EngineKind.CUSTOM_JAR, 25,
            false, false, false, "Combinacion no soportada", reason);
    }
}
