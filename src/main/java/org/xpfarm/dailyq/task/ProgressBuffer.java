/*
 * DailyQ - daily quests, login-streak rewards, and a claim mailbox for xpfarm.org.
 * Copyright (C) 2026 Carmelo Santana
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 * See the LICENSE file at the project root for the full license text.
 */
package org.xpfarm.dailyq.task;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.xpfarm.dailyq.storage.ProgressKey;

/**
 * Coalesces task-progress increments in memory between flushes, so a player breaking a hundred
 * blocks a second costs one database write per task per flush rather than one per block.
 *
 * <p>Size is bounded by the distinct (day, task, player) keys touched since the last flush --
 * at most online players times the day's task count -- never by event volume. Thread-safe:
 * events and the flush timer run on the main thread, while menu renders read {@link #pending}
 * from the database thread.
 */
public final class ProgressBuffer {

    private final Map<ProgressKey, Integer> deltas = new LinkedHashMap<>();

    /** Adds {@code delta} to {@code key}'s pending total. Non-positive deltas are ignored. */
    public synchronized void add(ProgressKey key, int delta) {
        Objects.requireNonNull(key, "key");
        if (delta <= 0) {
            return;
        }
        deltas.merge(key, delta, ProgressBuffer::saturatingAdd);
    }

    /** The not-yet-flushed delta for {@code key}, {@code 0} if none. */
    public synchronized int pending(ProgressKey key) {
        return deltas.getOrDefault(key, 0);
    }

    /** Whether nothing is waiting to be flushed. Cheap; the flush timer checks this first. */
    public synchronized boolean isEmpty() {
        return deltas.isEmpty();
    }

    /** Removes and returns everything pending. */
    public synchronized Map<ProgressKey, Integer> drainAll() {
        if (deltas.isEmpty()) {
            return Map.of();
        }
        Map<ProgressKey, Integer> drained = new LinkedHashMap<>(deltas);
        deltas.clear();
        return drained;
    }

    /** Removes and returns everything pending for {@code player}. */
    public synchronized Map<ProgressKey, Integer> drain(UUID player) {
        Objects.requireNonNull(player, "player");
        Map<ProgressKey, Integer> drained = new HashMap<>();
        deltas.entrySet().removeIf(entry -> {
            if (entry.getKey().player().equals(player)) {
                drained.put(entry.getKey(), entry.getValue());
                return true;
            }
            return false;
        });
        return drained;
    }

    /**
     * Puts a drained batch back (merging with anything added since), used when a flush could not
     * be applied -- the database queue was full or the write failed and rolled back -- so the
     * progress is retried on the next flush instead of lost.
     */
    public synchronized void restore(Map<ProgressKey, Integer> batch) {
        batch.forEach((key, delta) -> {
            if (delta > 0) {
                deltas.merge(key, delta, ProgressBuffer::saturatingAdd);
            }
        });
    }

    private static int saturatingAdd(int a, int b) {
        long sum = (long) a + b;
        return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }
}
