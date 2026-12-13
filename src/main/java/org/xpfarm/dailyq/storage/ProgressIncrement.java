/*
 * DailyQ - daily quests, login-streak rewards, and a claim mailbox for xpfarm.org.
 * Copyright (C) 2026 Carmelo Santana
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 * See the LICENSE file at the project root for the full license text.
 */
package org.xpfarm.dailyq.storage;

import java.util.Objects;

/**
 * One coalesced progress increment for {@link TaskProgressDao#applyBatch}.
 *
 * @param key           the row to add to
 * @param delta         the amount to add, {@code >= 1}
 * @param target        the task's completion count; crossing it grants {@code encodedReward}
 * @param encodedReward the codec-encoded per-task reward, or {@code null} for none
 */
public record ProgressIncrement(ProgressKey key, int delta, int target, String encodedReward) {

    public ProgressIncrement {
        Objects.requireNonNull(key, "key");
        if (delta < 1) {
            throw new IllegalArgumentException("delta must be >= 1, was " + delta);
        }
    }
}
