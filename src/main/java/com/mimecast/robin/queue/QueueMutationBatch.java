package com.mimecast.robin.queue;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Batch of queue mutations plus newly derived queue items.
 *
 * @param <T> payload type
 */
public final class QueueMutationBatch<T extends Serializable> {
    private final List<QueueMutation<T>> mutations;
    private final List<T> newItems;

    public QueueMutationBatch(List<QueueMutation<T>> mutations, List<T> newItems) {
        this.mutations = mutations == null ? List.of() : List.copyOf(mutations);
        this.newItems = newItems == null ? List.of() : List.copyOf(newItems);
    }

    public static <T extends Serializable> QueueMutationBatch<T> empty() {
        return new QueueMutationBatch<>(List.of(), List.of());
    }

    public List<QueueMutation<T>> mutations() {
        return mutations;
    }

    public List<T> newItems() {
        return newItems;
    }

    public boolean isEmpty() {
        return mutations.isEmpty() && newItems.isEmpty();
    }

    /**
     * Returns the items to enqueue: the batch's own new items plus the derived items of every
     * mutation that was applied.
     *
     * @param staleUids UIDs whose mutation was not applied because its claim is no longer held.
     * @return Items to enqueue.
     */
    public List<T> itemsToEnqueue(Set<String> staleUids) {
        List<T> items = new ArrayList<>(newItems);
        for (QueueMutation<T> mutation : mutations) {
            if (mutation != null && mutation.item() != null && !staleUids.contains(mutation.item().getUid())) {
                items.addAll(mutation.derivedItems());
            }
        }
        return items;
    }

    public static <T extends Serializable> Builder<T> builder() {
        return new Builder<>();
    }

    public static final class Builder<T extends Serializable> {
        private final List<QueueMutation<T>> mutations = new ArrayList<>();
        private final List<T> newItems = new ArrayList<>();

        public Builder<T> addMutation(QueueMutation<T> mutation) {
            if (mutation != null) {
                mutations.add(mutation);
            }
            return this;
        }

        public Builder<T> addMutations(List<QueueMutation<T>> additionalMutations) {
            if (additionalMutations != null) {
                additionalMutations.stream().filter(java.util.Objects::nonNull).forEach(mutations::add);
            }
            return this;
        }

        public Builder<T> addNewItem(T item) {
            if (item != null) {
                newItems.add(item);
            }
            return this;
        }

        public Builder<T> addNewItems(List<T> items) {
            if (items != null) {
                items.stream().filter(java.util.Objects::nonNull).forEach(newItems::add);
            }
            return this;
        }

        public List<QueueMutation<T>> previewMutations() {
            return Collections.unmodifiableList(mutations);
        }

        public int size() {
            return mutations.size();
        }

        public boolean isEmpty() {
            return mutations.isEmpty() && newItems.isEmpty();
        }

        /**
         * Builds a batch of the new items and, for each item, its first pending mutation.
         * <p>A later mutation of the same item waits for a following batch, so the stale UIDs a
         * backend returns for a batch name exactly one mutation each.
         */
        public QueueMutationBatch<T> build() {
            Set<String> uids = new HashSet<>();
            List<QueueMutation<T>> next = new ArrayList<>();
            for (QueueMutation<T> mutation : mutations) {
                if (mutation.item() == null || uids.add(mutation.item().getUid())) {
                    next.add(mutation);
                }
            }
            return new QueueMutationBatch<>(next, newItems);
        }

        /**
         * Removes the mutations and new items of a batch built by this builder.
         */
        public void remove(QueueMutationBatch<T> batch) {
            Set<QueueMutation<T>> applied = Collections.newSetFromMap(new IdentityHashMap<>());
            applied.addAll(batch.mutations());
            mutations.removeIf(applied::contains);
            newItems.subList(0, Math.min(batch.newItems().size(), newItems.size())).clear();
        }
    }
}
