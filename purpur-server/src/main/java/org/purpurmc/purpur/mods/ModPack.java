package org.purpurmc.purpur.mods;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Arma el resource pack de los mods (sin Bukkit, para poder probarlo suelto). */
public final class ModPack {
    private ModPack() {}

    /** Zip con {@code pack.mcmeta} y los archivos. Orden y fechas fijos: el mismo contenido da el mismo SHA-1. */
    public static byte[] build(Map<String, byte[]> files, int packFormat) {
        String meta = "{\"pack\":{\"description\":\"Mods Rust de DrakesPurpur\",\"pack_format\":" + packFormat
            + ",\"min_format\":" + packFormat + ",\"max_format\":" + packFormat + "}}";
        Map<String, byte[]> all = new TreeMap<>(files);
        all.put("pack.mcmeta", meta.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> e : all.entrySet()) {
                ZipEntry entry = new ZipEntry(e.getKey());
                entry.setTime(0);
                zip.putNextEntry(entry);
                zip.write(e.getValue());
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    public static byte[] sha1(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha1Hex(byte[] data) {
        return HexFormat.of().formatHex(sha1(data));
    }

    /**
     * Definiciones {@code assets/<ns>/items/<ruta>.json} para cada modelo que usan los bloques e ítems.
     * El componente {@code item_model} de un ítem apunta a la clave {@code <ns>:<ruta>} igual al modelo.
     */
    public static Map<String, byte[]> itemDefinitions(ModRegistry r) {
        Map<String, byte[]> out = new TreeMap<>();
        java.util.function.Consumer<String> add = model -> {
            if (model == null || !model.contains(":")) {
                return;
            }
            String ns = model.substring(0, model.indexOf(':'));
            String path = model.substring(model.indexOf(':') + 1);
            String json = "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"" + model + "\"}}";
            out.put("assets/" + ns + "/items/" + path + ".json", json.getBytes(StandardCharsets.UTF_8));
        };
        r.blocks().forEach(b -> {
            add.accept(b.model());
            add.accept(b.rotorModel());
        });
        r.items().forEach(i -> add.accept(i.model()));
        return out;
    }
}
