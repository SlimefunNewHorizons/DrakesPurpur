package org.purpurmc.purpur.perf;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Set;
import net.minecraft.world.entity.Entity;

/** The scoreboard tags of an entity; every change, from commands or plugins, is mirrored into the selector index. */
public final class DrakesTagSet extends AbstractSet<String> {

    private final Entity owner;
    private final Set<String> delegate;

    public DrakesTagSet(final Entity owner, final Set<String> delegate) {
        this.owner = owner;
        this.delegate = delegate;
    }

    @Override
    public boolean add(final String tag) {
        final boolean added = this.delegate.add(tag);
        final DrakesSelectorIndex index = this.owner.drakesSelectorIndex;
        if (added && index != null) {
            index.tagAdded(this.owner, tag);
        }
        return added;
    }

    @Override
    public boolean remove(final Object tag) {
        final boolean removed = this.delegate.remove(tag);
        final DrakesSelectorIndex index = this.owner.drakesSelectorIndex;
        if (removed && index != null) {
            index.tagRemoved(this.owner, (String) tag);
        }
        return removed;
    }

    @Override
    public boolean contains(final Object tag) {
        return this.delegate.contains(tag);
    }

    @Override
    public int size() {
        return this.delegate.size();
    }

    @Override
    public Iterator<String> iterator() {
        final Iterator<String> iterator = this.delegate.iterator();
        return new Iterator<>() {
            private String last;

            @Override
            public boolean hasNext() {
                return iterator.hasNext();
            }

            @Override
            public String next() {
                this.last = iterator.next();
                return this.last;
            }

            @Override
            public void remove() {
                iterator.remove();
                final DrakesSelectorIndex index = DrakesTagSet.this.owner.drakesSelectorIndex;
                if (index != null) {
                    index.tagRemoved(DrakesTagSet.this.owner, this.last);
                }
            }
        };
    }
}
