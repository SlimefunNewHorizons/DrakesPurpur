package org.purpurmc.purpur.launcher;

/**
 * Versiones de Minecraft seleccionables en el lanzador (en el orden solicitado + 26.2 nativo).
 */
public enum GameVersion {
    V1_21_1(1, "1.21.1", 21, false),
    V1_20_1(2, "1.20.1", 17, false),
    V1_12_2(3, "1.12.2", 8, false),
    V26_1_2(4, "26.1.2", 25, false),
    V1_18_2(5, "1.18.2", 17, false),
    V1_19_2(6, "1.19.2", 17, false),
    V26_4(7, "26.4", 25, false),
    V26_2_NATIVE(8, "26.2", 25, true);

    private final int menuNumber;
    private final String mcVersion;
    private final int requiredJavaMajor;
    private final boolean nativeDrakesPurpur;

    GameVersion(int menuNumber, String mcVersion, int requiredJavaMajor, boolean nativeDrakesPurpur) {
        this.menuNumber = menuNumber;
        this.mcVersion = mcVersion;
        this.requiredJavaMajor = requiredJavaMajor;
        this.nativeDrakesPurpur = nativeDrakesPurpur;
    }

    public int menuNumber() {
        return menuNumber;
    }

    public String mcVersion() {
        return mcVersion;
    }

    public int requiredJavaMajor() {
        return requiredJavaMajor;
    }

    public boolean isNativeDrakesPurpur() {
        return nativeDrakesPurpur;
    }

    public static GameVersion fromMenuNumber(int n) {
        for (GameVersion v : values()) {
            if (v.menuNumber == n) {
                return v;
            }
        }
        return null;
    }

    public static GameVersion fromVersionString(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.trim();
        for (GameVersion v : values()) {
            if (v.mcVersion.equalsIgnoreCase(norm) || v.name().equalsIgnoreCase(norm)) {
                return v;
            }
        }
        try {
            return fromMenuNumber(Integer.parseInt(norm));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
