// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Un mod Rust abierto por FFM (ABI v1 de {@code drakes-mod-api}). Si algo falla, el mod queda
 * desactivado con un motivo y el server sigue.
 */
public final class RustMod {
    /** Versión de la ABI que entiende este server. */
    public static final int API_VERSION = 1;
    private static final Logger LOG = Logger.getLogger("DrakesMods");
    private static final Linker LINKER = Linker.nativeLinker();
    private static final MemorySegment LOG_STUB = logStub();

    private final Path path;
    private String id;
    private String name = "?";
    private String version = "?";
    private boolean active;
    private String reason = "";
    private MethodHandle step;
    private MethodHandle free;
    private MethodHandle disable;
    private ModRegistry registry = ModRegistry.fromJson(new JsonObject());

    private RustMod(Path path) {
        this.path = path;
        this.id = path.getFileName().toString();
    }

    public static RustMod open(Path path) {
        RustMod m = new RustMod(path);
        try {
            m.bind();
        } catch (Throwable t) {
            m.fail("no se pudo cargar: " + t);
        }
        return m;
    }

    public String id() {
        return id;
    }

    public String name() {
        return name;
    }

    public String version() {
        return version;
    }

    public boolean active() {
        return active;
    }

    public String reason() {
        return reason;
    }

    public ModRegistry registry() {
        return registry;
    }

    public Path path() {
        return path;
    }

    private void bind() throws Throwable {
        SymbolLookup lk = SymbolLookup.libraryLookup(path.toAbsolutePath(), Arena.global());
        MemorySegment ver = lk.find("DRAKES_MOD_API_VERSION")
            .orElseThrow(() -> new IllegalStateException("no es un mod de DrakesPurpur (falta DRAKES_MOD_API_VERSION)"));
        int api = ver.reinterpret(4).get(ValueLayout.JAVA_INT, 0);
        if (api != API_VERSION) {
            reason = "API " + api + ", el server usa API " + API_VERSION;
            return;
        }
        MethodHandle meta = handle(lk, "drakes_mod_metadata", FunctionDescriptor.of(ValueLayout.ADDRESS));
        JsonObject md = JsonParser.parseString(cstr((MemorySegment) meta.invokeExact())).getAsJsonObject();
        id = md.get("id").getAsString();
        name = md.get("name").getAsString();
        version = md.get("version").getAsString();

        MethodHandle load = handle(lk, "drakes_mod_load", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        step = handle(lk, "drakes_mod_step", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        free = handle(lk, "drakes_mod_free", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        disable = handle(lk, "drakes_mod_disable", FunctionDescriptor.ofVoid());

        JsonObject reply = take((MemorySegment) load.invokeExact(LOG_STUB));
        if (reply.has("error")) {
            fail("error en on_load: " + reply.get("error").getAsString());
            return;
        }
        registry = ModRegistry.fromJson(reply.getAsJsonObject("ok"));
        active = true;
    }

    /** Un tick: entrega los eventos y devuelve los comandos. Ante cualquier error desactiva el mod y devuelve []. */
    public JsonArray step(long tick, JsonArray events) {
        if (!active) {
            return new JsonArray();
        }
        JsonObject in = new JsonObject();
        in.addProperty("tick", tick);
        in.add("events", events);
        byte[] bytes = in.toString().getBytes(StandardCharsets.UTF_8);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(Math.max(1, bytes.length));
            MemorySegment.copy(bytes, 0, buf, ValueLayout.JAVA_BYTE, 0, bytes.length);
            JsonObject reply = take((MemorySegment) step.invokeExact(buf, (long) bytes.length));
            if (reply.has("error")) {
                fail(reply.get("error").getAsString());
                return new JsonArray();
            }
            return reply.getAsJsonArray("ok");
        } catch (Throwable t) {
            fail("excepcion al llamar al mod: " + t);
            return new JsonArray();
        }
    }

    private void fail(String why) {
        boolean wasActive = active;
        active = false;
        reason = why;
        LOG.severe("[Mods] " + id + " desactivado: " + why);
        if (wasActive && disable != null) {
            try {
                disable.invokeExact();
            } catch (Throwable t) {
                LOG.log(Level.WARNING, "[Mods] " + id + ": fallo en drakes_mod_disable", t);
            }
        }
    }

    private JsonObject take(MemorySegment ptr) throws Throwable {
        if (ptr.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("el mod devolvio un puntero nulo");
        }
        String json = cstr(ptr);
        free.invokeExact(ptr);
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static String cstr(MemorySegment ptr) {
        return ptr.reinterpret(Long.MAX_VALUE).getString(0);
    }

    private static MethodHandle handle(SymbolLookup lk, String sym, FunctionDescriptor fd) {
        return LINKER.downcallHandle(lk.find(sym).orElseThrow(() -> new IllegalStateException("falta " + sym)), fd);
    }

    @SuppressWarnings("unused") // la llama el mod por el upcall
    private static void nativeLog(MemorySegment msg) {
        LOG.info("[Mods] " + cstr(msg));
    }

    private static MemorySegment logStub() {
        try {
            MethodHandle mh = MethodHandles.lookup()
                .findStatic(RustMod.class, "nativeLog", MethodType.methodType(void.class, MemorySegment.class));
            return LINKER.upcallStub(mh, FunctionDescriptor.ofVoid(ValueLayout.ADDRESS), Arena.global());
        } catch (Throwable t) {
            LOG.log(Level.WARNING, "[Mods] sin log nativo", t);
            return MemorySegment.NULL;
        }
    }
}
