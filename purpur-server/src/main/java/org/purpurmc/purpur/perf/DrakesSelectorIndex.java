package org.purpurmc.purpur.perf;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.scores.Scoreboard;
import org.jspecify.annotations.Nullable;

/**
 * Per-level index of the accessible entities, so that {@code @e} selectors which require a tag, a score or a type
 * look at the matching entities instead of scanning every loaded entity.
 *
 * <p>An entity is indexed exactly while it is accessible (between {@code onTrackingStart} and {@code onTrackingEnd}),
 * which is the same set a vanilla selector iterates. The index only narrows the candidates: every predicate of the
 * selector is still evaluated on each of them. Disable with {@code -Ddrakes.selectorIndex=false}; compare against the
 * full scan with {@code -Ddrakes.selectorIndex.verify=true}.</p>
 */
public final class DrakesSelectorIndex {

    public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("drakes.selectorIndex", "true"));
    public static final boolean VERIFY = Boolean.getBoolean("drakes.selectorIndex.verify");
    /** Above this size a spatial selector is cheaper through the vanilla section lookup. */
    private static final int SPATIAL_LIMIT = 64;
    private static final Entity[] NONE = new Entity[0];

    private final ReferenceLinkedOpenHashSet<Entity> all = new ReferenceLinkedOpenHashSet<>();
    private final Map<String, ReferenceLinkedOpenHashSet<Entity>> byTag = new Object2ObjectOpenHashMap<>();
    private final Map<EntityType<?>, ReferenceLinkedOpenHashSet<Entity>> byType = new Reference2ObjectOpenHashMap<>();
    private final Map<String, Entity> byScoreboardName = new Object2ObjectOpenHashMap<>();

    public synchronized void add(final Entity entity) {
        if (!this.all.add(entity)) {
            return;
        }
        this.byType.computeIfAbsent(entity.getType(), k -> new ReferenceLinkedOpenHashSet<>()).add(entity);
        this.byScoreboardName.put(entity.getScoreboardName(), entity);
        entity.drakesSelectorIndex = this;
        for (final String tag : entity.entityTags()) {
            this.tagAdded(entity, tag);
        }
    }

    public synchronized void remove(final Entity entity) {
        if (!this.all.remove(entity)) {
            return;
        }
        final ReferenceLinkedOpenHashSet<Entity> typed = this.byType.get(entity.getType());
        if (typed != null) {
            typed.remove(entity);
        }
        this.byScoreboardName.remove(entity.getScoreboardName(), entity);
        for (final String tag : entity.entityTags()) {
            this.tagRemoved(entity, tag);
        }
        entity.drakesSelectorIndex = null;
    }

    synchronized void tagAdded(final Entity entity, final String tag) {
        this.byTag.computeIfAbsent(tag, k -> new ReferenceLinkedOpenHashSet<>()).add(entity);
    }

    synchronized void tagRemoved(final Entity entity, final String tag) {
        final ReferenceLinkedOpenHashSet<Entity> tagged = this.byTag.get(tag);
        if (tagged != null && tagged.remove(entity) && tagged.isEmpty()) {
            this.byTag.remove(tag);
        }
    }

    /**
     * Returns the smallest candidate list that is guaranteed to contain every match, or {@code null} when the selector
     * has nothing the index can narrow (the caller then performs the vanilla lookup).
     */
    public synchronized Entity @Nullable [] candidates(
        final List<String> tags,
        final List<String> objectives,
        final @Nullable EntityType<?> type,
        final @Nullable TagKey<EntityType<?>> typeTag,
        final Scoreboard scoreboard,
        final boolean spatial
    ) {
        int best = Integer.MAX_VALUE;
        Collection<Entity> tagged = null;
        for (int i = 0, len = tags.size(); i < len; i++) {
            final ReferenceLinkedOpenHashSet<Entity> set = this.byTag.get(tags.get(i));
            if (set == null) {
                return NONE;
            }
            if (set.size() < best) {
                best = set.size();
                tagged = set;
            }
        }

        Collection<String> holders = null;
        for (int i = 0, len = objectives.size(); i < len; i++) {
            final Collection<String> names = scoreboard.drakesScoreHolders(objectives.get(i));
            if (names.isEmpty()) {
                return NONE;
            }
            if (names.size() < best) {
                best = names.size();
                holders = names;
                tagged = null;
            }
        }

        ReferenceLinkedOpenHashSet<Entity> typed = null;
        if (type != null) {
            typed = this.byType.get(type);
            if (typed == null) {
                return NONE;
            }
        }
        List<ReferenceLinkedOpenHashSet<Entity>> typeSets = null;
        if (typed != null && typed.size() < best) {
            best = typed.size();
            typeSets = List.of(typed);
        } else if (typeTag != null) {
            final List<ReferenceLinkedOpenHashSet<Entity>> sets = new ArrayList<>();
            int size = 0;
            for (final Holder<EntityType<?>> holder : BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(typeTag)) {
                final ReferenceLinkedOpenHashSet<Entity> set = this.byType.get(holder.value());
                if (set != null) {
                    sets.add(set);
                    size += set.size();
                }
            }
            if (size < best) {
                best = size;
                typeSets = sets;
            }
        }

        if (best == Integer.MAX_VALUE || best >= this.all.size() || (spatial && best > SPATIAL_LIMIT)) {
            return null;
        }
        // Snapshot: a predicate may load a chunk and change the index while the caller iterates.
        if (typeSets != null) {
            final List<Entity> result = new ArrayList<>(best);
            for (final ReferenceLinkedOpenHashSet<Entity> set : typeSets) {
                result.addAll(set);
            }
            return result.toArray(NONE);
        }
        if (holders != null) {
            final List<Entity> result = new ArrayList<>(best);
            for (final String name : holders) {
                final Entity entity = this.byScoreboardName.get(name);
                if (entity != null) {
                    result.add(entity);
                }
            }
            return result.toArray(NONE);
        }
        return tagged.toArray(NONE);
    }
}
