package org.purpurmc.purpur.mods;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class FingerprintTest {
    private static final List<Fingerprint.Entry> BLOCKS = List.of(
        new Fingerprint.Entry("create:shaft", 1200, 30000),
        new Fingerprint.Entry("create:cogwheel", 1201, 30006));

    @Test
    void sameInputsSameHash() {
        String a = Fingerprint.of(1210, 1500, 50, 30100, BLOCKS);
        assertEquals(a, Fingerprint.of(1210, 1500, 50, 30100, BLOCKS));
        assertTrue(a.matches("[0-9a-f]{64}"), a);
    }

    @Test
    void shiftedIdsChangeHash() {
        // Otro mod de Fabric que agregó un bloque antes corre todos los ids: el handshake tiene que notarlo.
        List<Fingerprint.Entry> shifted = List.of(
            new Fingerprint.Entry("create:shaft", 1201, 30001),
            new Fingerprint.Entry("create:cogwheel", 1202, 30007));
        assertNotEquals(Fingerprint.of(1210, 1500, 50, 30100, BLOCKS), Fingerprint.of(1211, 1500, 50, 30101, shifted));
    }

    @Test
    void registrySizesMatter() {
        assertNotEquals(Fingerprint.of(1210, 1500, 50, 30100, BLOCKS), Fingerprint.of(1210, 1501, 50, 30100, BLOCKS));
    }
}
