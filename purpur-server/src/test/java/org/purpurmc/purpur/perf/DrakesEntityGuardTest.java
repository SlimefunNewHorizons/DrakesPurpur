package org.purpurmc.purpur.perf;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Item;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Trident;
import org.bukkit.entity.Zombie;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class DrakesEntityGuardTest {

    @Test
    void javaReferenceMatchesInvariantsForProtectedAndItemFrames() {
        int[] cx = {3, 3, 3, 3, 3, 3};
        int[] cz = {-2, -2, -2, -2, -2, -2};
        byte[] kd = {
            DrakesEntityGuard.KIND_MOB,
            DrakesEntityGuard.KIND_MOB,
            DrakesEntityGuard.KIND_MOB,
            DrakesEntityGuard.KIND_DISPOSABLE,
            DrakesEntityGuard.KIND_DISPOSABLE,
            DrakesEntityGuard.KIND_ITEM_FRAME
        };
        byte[] pr = {0, 0, 1, 1, 0, 0};
        byte[] act = new byte[6];
        int[] hs = new int[12];

        int count = DrakesEntityGuard.analyzeJava(cx, cz, kd, pr, 1, 0, 0, act, hs);
        assertEquals(1, count);
        assertEquals(DrakesEntityGuard.ACTION_KEEP, act[0]);
        assertEquals(DrakesEntityGuard.ACTION_THROTTLE_AI, act[1]);
        assertEquals(DrakesEntityGuard.ACTION_KEEP, act[2]); // protected mob
        assertEquals(DrakesEntityGuard.ACTION_KEEP, act[3]); // protected disposable (Slimefun item)
        assertEquals(DrakesEntityGuard.ACTION_KEEP, act[5]); // ItemFrame NEVER deleted
        assertEquals(3, hs[0]);
        assertEquals(-2, hs[1]);
        assertEquals(6, hs[2]);
        assertEquals(1, hs[5]); // frames count reported
    }

    private static final int SATURATED = 60; // sobre los limites por chunk (35 desechables, 40 mobs)
    private static long now = 10_000_000L;   // el guard guarda tiempos estaticos: siempre hacia delante

    @Test
    void droppedItemsSurviveByDefault() {
        List<Entity> items = many(() -> item(false));
        saturate(yml("entity-guard: {enabled: true}"), items);
        items.forEach(e -> verify(e, never()).remove());
    }

    @Test
    void cleanItemsOnlyRemovesItemsWithoutMeta() {
        List<Entity> plain = many(() -> item(false)), enchanted = many(() -> item(true));
        saturate(yml("entity-guard: {enabled: true, clean-items: true}"), plain, enchanted);
        plain.forEach(e -> verify(e).remove());
        enchanted.forEach(e -> verify(e, never()).remove());
    }

    @Test
    void onlyOldStuckArrowsAreRemoved() {
        List<Entity> arrows = many(() -> stuck(Arrow.class)), tridents = many(() -> stuck(Trident.class));
        List<Entity> fresh = many(() -> stuck(Arrow.class));
        fresh.forEach(e -> lenient().when(e.getTicksLived()).thenReturn(100));
        List<Entity> farmXp = many(() -> orb(ExperienceOrb.SpawnReason.ENTITY_DEATH));
        List<Entity> deathXp = many(() -> orb(ExperienceOrb.SpawnReason.PLAYER_DEATH));
        saturate(yml("entity-guard: {enabled: true}"), arrows, fresh, tridents, farmXp, deathXp);
        arrows.forEach(e -> verify(e).remove());
        fresh.forEach(e -> verify(e, never()).remove());
        farmXp.forEach(e -> verify(e, never()).remove());
        tridents.forEach(e -> verify(e, never()).remove());
        deathXp.forEach(e -> verify(e, never()).remove());
    }

    @Test
    void mobsUnloadedDuringRecoveryGetTheirAiBackWhenTheyReturn() {
        YamlConfiguration cfg = yml("entity-guard: {enabled: true}");
        List<Entity> mobs = many(() -> mob(true));
        saturate(cfg, mobs);
        assertEquals(SATURATED - 40, unaware(mobs));

        inWorld(List.of(), () -> DrakesEntityGuard.tick(now += 10_000, 20, cfg)); // recupera con el chunk descargado
        assertEquals(SATURATED - 40, unaware(mobs));
        inWorld(mobs, () -> DrakesEntityGuard.tick(now += 10_000, 20, cfg));      // el chunk vuelve
        assertEquals(0, unaware(mobs));
    }

    @Test
    void turningTheGuardOffRestoresItsMobsButNotThoseOfOtherPlugins() {
        List<Entity> mobs = many(() -> mob(true));
        saturate(yml("entity-guard: {enabled: true}"), mobs);
        Entity foreign = mob(false); // otro plugin le quito la IA
        List<Entity> all = new ArrayList<>(mobs);
        all.add(foreign);
        inWorld(all, () -> DrakesEntityGuard.tick(now += 10_000, 60, yml("entity-guard: {enabled: false}")));
        assertEquals(0, unaware(mobs));
        assertFalse(((Mob) foreign).isAware());
    }

    @Test
    void offByDefaultAndDocumentedInTheTemplate() {
        List<Entity> mobs = many(() -> mob(true)), arrows = many(() -> stuck(Arrow.class));
        saturate(new YamlConfiguration(), mobs, arrows);
        assertEquals(0, unaware(mobs));
        arrows.forEach(e -> verify(e, never()).remove());

        YamlConfiguration template = yml(DrakesPerf.DEFAULT_YML);
        assertEquals(Boolean.FALSE, template.get("entity-guard.enabled"));
        assertEquals(Boolean.FALSE, template.get("entity-guard.clean-items"));
        for (String key : List.of("mspt-trigger", "mspt-recover", "sustain-seconds", "cooldown-seconds", "chunk-mob-limit",
            "chunk-disposable-limit", "chunk-itemframe-warn", "notify-players")) {
            assertTrue(template.contains("entity-guard." + key), key);
        }
    }

    /** MSPT alto sostenido con esas entidades en un mismo chunk: el guard actua una vez. */
    @SafeVarargs
    private static void saturate(YamlConfiguration cfg, List<Entity>... groups) {
        List<Entity> all = Stream.of(groups).flatMap(List::stream).toList();
        inWorld(all, () -> {
            now += 1_000_000;
            DrakesEntityGuard.tick(now, 40, cfg); // ni alto ni recuperado: reinicia el contador
            DrakesEntityGuard.tick(now += 10_000, 60, cfg);
            DrakesEntityGuard.tick(now += 20_000, 60, cfg);
        });
    }

    private static void inWorld(List<Entity> loaded, Runnable action) {
        World world = mock(World.class);
        lenient().when(world.getName()).thenReturn("world");
        lenient().when(world.getEntities()).thenReturn(loaded);
        lenient().when(world.getEntitiesByClass(Mob.class)).thenReturn(
            loaded.stream().filter(Mob.class::isInstance).map(Mob.class::cast).toList());
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getWorlds).thenReturn(List.of(world));
            bukkit.when(() -> Bukkit.getEntity(any())).thenAnswer(a ->
                loaded.stream().filter(e -> a.getArgument(0).equals(e.getUniqueId())).findFirst().orElse(null));
            action.run();
        }
    }

    private static List<Entity> many(Supplier<Entity> one) {
        return Stream.generate(one).limit(SATURATED).toList();
    }

    private static <T extends Entity> T entity(Class<T> type, Consumer<T> setup) {
        T e = mock(type);
        UUID id = UUID.randomUUID();
        Map<NamespacedKey, Object> data = new HashMap<>();
        PersistentDataContainer pdc = mock(PersistentDataContainer.class);
        lenient().when(pdc.getKeys()).thenAnswer(a -> data.keySet());
        lenient().when(pdc.has(any())).thenAnswer(a -> data.containsKey(a.<NamespacedKey>getArgument(0)));
        lenient().doAnswer(a -> data.put(a.getArgument(0), a.getArgument(2))).when(pdc).set(any(), any(), any());
        lenient().doAnswer(a -> data.remove(a.<NamespacedKey>getArgument(0))).when(pdc).remove(any());
        lenient().when(e.getPersistentDataContainer()).thenReturn(pdc);
        lenient().when(e.getUniqueId()).thenReturn(id);
        lenient().when(e.getLocation()).thenReturn(new Location(null, 8, 64, 8));
        lenient().when(e.getTicksLived()).thenReturn(5000);
        lenient().when(e.isValid()).thenReturn(true);
        setup.accept(e);
        return e;
    }

    private static Entity item(boolean meta) {
        ItemStack stack = mock(ItemStack.class);
        lenient().when(stack.hasItemMeta()).thenReturn(meta);
        lenient().when(stack.getItemMeta()).thenReturn(meta ? mock(org.bukkit.inventory.meta.ItemMeta.class,
            a -> a.getMethod().getReturnType() == PersistentDataContainer.class ? mock(PersistentDataContainer.class) : org.mockito.Answers.RETURNS_DEFAULTS.answer(a)) : null);
        return entity(Item.class, i -> lenient().when(i.getItemStack()).thenReturn(stack));
    }

    private static Entity stuck(Class<? extends org.bukkit.entity.AbstractArrow> type) {
        return entity(type, a -> lenient().when(a.isInBlock()).thenReturn(true));
    }

    private static Entity orb(ExperienceOrb.SpawnReason reason) {
        return entity(ExperienceOrb.class, o -> lenient().when(o.getSpawnReason()).thenReturn(reason));
    }

    private static Entity mob(boolean aware) {
        boolean[] state = {aware};
        return entity(Zombie.class, z -> {
            lenient().when(z.isAware()).thenAnswer(a -> state[0]);
            lenient().doAnswer(a -> {
                state[0] = a.getArgument(0);
                return null;
            }).when(z).setAware(anyBoolean());
        });
    }

    private static long unaware(List<Entity> mobs) {
        return mobs.stream().filter(m -> !((Mob) m).isAware()).count();
    }

    private static YamlConfiguration yml(String text) {
        YamlConfiguration cfg = new YamlConfiguration();
        try {
            cfg.loadFromString(text);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return cfg;
    }
}
