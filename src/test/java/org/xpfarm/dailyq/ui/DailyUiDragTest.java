/*
 * DailyQ - daily quests, login-streak rewards, and a claim mailbox for xpfarm.org.
 * Copyright (C) 2026 Carmelo Santana
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 * See the LICENSE file at the project root for the full license text.
 */
package org.xpfarm.dailyq.ui;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** The pure slot test behind {@link DailyUi#onInventoryDrag}. */
final class DailyUiDragTest {

    @Test
    void aDragTouchingAnyTopSlotIsCaught() {
        assertTrue(DailyUi.touchesTop(Set.of(0), 9));
        assertTrue(DailyUi.touchesTop(Set.of(8, 20, 30), 9));
    }

    @Test
    void aDragOnlyInThePlayersOwnInventoryIsLeftAlone() {
        assertFalse(DailyUi.touchesTop(Set.of(9, 10, 44), 9));
        assertFalse(DailyUi.touchesTop(Set.of(), 9));
    }
}
