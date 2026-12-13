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

import java.util.Map;
import java.util.Objects;

/**
 * The day's completion bonus for {@link TaskProgressDao#applyBatch}: granted once, the first time
 * a player's count on every task in {@code targets} reaches its target.
 *
 * @param targets      task id to completion count, for every task in the day's set
 * @param encodedBonus the codec-encoded bonus reward
 */
public record CompletionRule(Map<String, Integer> targets, String encodedBonus) {

    public CompletionRule {
        targets = Map.copyOf(Objects.requireNonNull(targets, "targets"));
        Objects.requireNonNull(encodedBonus, "encodedBonus");
    }
}
