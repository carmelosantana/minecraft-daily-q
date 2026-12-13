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
import java.util.UUID;

/**
 * Identifies one {@code task_progress} row: a player's progress on one task on one server day.
 *
 * @param day    the server day
 * @param taskId the task id
 * @param player the player
 */
public record ProgressKey(long day, String taskId, UUID player) {

    public ProgressKey {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(player, "player");
    }
}
