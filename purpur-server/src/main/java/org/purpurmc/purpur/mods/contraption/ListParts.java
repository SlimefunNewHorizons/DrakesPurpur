// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Parte una lista de bytes en trozos para el canal {@code drakes:contraption_list} y la rearma. Solo tipos de Java. */
public final class ListParts {
    private ListParts() {}

    /** Trozos de a lo sumo {@code maxPart} bytes; una lista vacía da un único trozo vacío. */
    public static List<byte[]> split(byte[] list, int maxPart) {
        List<byte[]> out = new ArrayList<>();
        if (list.length == 0) {
            out.add(new byte[0]);
            return out;
        }
        for (int off = 0; off < list.length; off += maxPart) {
            out.add(Arrays.copyOfRange(list, off, Math.min(list.length, off + maxPart)));
        }
        return out;
    }

    /** Arma las partes por controlador. Una versión nueva descarta las partes de la vieja; lo inválido se ignora. */
    public static final class Assembler {
        private static final class State {
            final int version;
            final int total;
            final byte[][] parts;
            int have;

            State(int version, int total) {
                this.version = version;
                this.total = total;
                this.parts = new byte[total][];
            }
        }

        private final Map<Long, State> states = new HashMap<>();
        /** Última versión completa por controlador: una parte de una versión igual o vieja ya no arma nada. */
        private final Map<Long, Integer> done = new HashMap<>();

        /** Olvida todo de ese controlador (partes a medias y versión completa): se le puede volver a mandar la lista. */
        public void forget(long controller) {
            states.remove(controller);
            done.remove(controller);
        }

        /** La lista entera al llegar la última parte; {@code null} mientras falten o si la parte se ignora. */
        public byte[] accept(long controller, int version, int index, int total, byte[] part) {
            if (total <= 0 || index < 0 || index >= total) {
                return null;
            }
            if (version <= done.getOrDefault(controller, Integer.MIN_VALUE)) {
                return null;
            }
            State s = states.get(controller);
            if (s != null && version < s.version) {
                return null;
            }
            if (s == null || version > s.version) {
                s = new State(version, total);
                states.put(controller, s);
            }
            if (total != s.total || s.parts[index] != null) {
                return null;
            }
            s.parts[index] = part;
            if (++s.have < s.total) {
                return null;
            }
            states.remove(controller);
            done.put(controller, version);
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            for (byte[] p : s.parts) {
                all.writeBytes(p);
            }
            return all.toByteArray();
        }
    }
}
