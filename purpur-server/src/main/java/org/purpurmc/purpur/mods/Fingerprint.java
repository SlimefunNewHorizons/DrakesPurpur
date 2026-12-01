// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Huella de los registros con mods Rust: si el cliente (Fabric + Drakes Rust Loader) y el server no numeran
 * igual los bloques, el mundo se vería corrupto. La huella usa los ids reales, así detecta también mods extra.
 * Esta clase se copia a DrakesPurpur con tools/sync_fork.py: los cambios van en el original.
 */
public final class Fingerprint {
    /** Un bloque de mod: id, id numérico en el registro de bloques e id numérico de su estado por defecto. */
    public record Entry(String id, int blockId, int stateId) {}

    private Fingerprint() {}

    public static String of(int blocks, int items, int blockEntityTypes, int blockStates, List<Entry> modBlocks) {
        StringBuilder s = new StringBuilder("v1;B").append(blocks).append(";I").append(items)
            .append(";E").append(blockEntityTypes).append(";S").append(blockStates).append(';');
        for (Entry e : modBlocks) {
            s.append(e.id()).append('=').append(e.blockId()).append('/').append(e.stateId()).append(';');
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
