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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.xpfarm.dailyq.storage.ProgressKey;

final class ProgressBufferTest {

    private static final UUID ALICE = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID BOB = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    @Test
    void manyEventsOnOneKeyCoalesceIntoOneEntry() {
        ProgressBuffer buffer = new ProgressBuffer();
        ProgressKey key = new ProgressKey(1L, "mine_iron", ALICE);
        for (int i = 0; i < 500; i++) {
            buffer.add(key, 1);
        }

        Map<ProgressKey, Integer> drained = buffer.drainAll();

        assertEquals(Map.of(key, 500), drained);
        assertTrue(buffer.isEmpty());
    }

    @Test
    void drainForOnePlayerLeavesOthersBuffered() {
        ProgressBuffer buffer = new ProgressBuffer();
        ProgressKey alice = new ProgressKey(1L, "t", ALICE);
        ProgressKey bob = new ProgressKey(1L, "t", BOB);
        buffer.add(alice, 2);
        buffer.add(bob, 3);

        assertEquals(Map.of(alice, 2), buffer.drain(ALICE));
        assertEquals(3, buffer.pending(bob));
        assertEquals(0, buffer.pending(alice));
    }

    @Test
    void restoreMergesAFailedBatchWithProgressAddedSince() {
        ProgressBuffer buffer = new ProgressBuffer();
        ProgressKey key = new ProgressKey(1L, "t", ALICE);
        buffer.add(key, 4);
        Map<ProgressKey, Integer> batch = buffer.drainAll();
        buffer.add(key, 1);

        buffer.restore(batch);

        assertEquals(5, buffer.pending(key));
    }

    @Test
    void nonPositiveDeltasAreIgnoredAndTotalsSaturate() {
        ProgressBuffer buffer = new ProgressBuffer();
        ProgressKey key = new ProgressKey(1L, "t", ALICE);
        buffer.add(key, 0);
        buffer.add(key, -3);
        assertTrue(buffer.isEmpty());

        buffer.add(key, Integer.MAX_VALUE);
        buffer.add(key, 10);
        assertEquals(Integer.MAX_VALUE, buffer.pending(key));
    }
}
