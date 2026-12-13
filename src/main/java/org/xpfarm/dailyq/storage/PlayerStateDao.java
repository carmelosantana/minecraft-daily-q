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

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Reads and writes the {@code player_state} table: one row per player holding their current
 * login streak, last login/claim days, and whether they have already spent their streak
 * make-up.
 *
 * <p>Every public method here runs on {@link DatabaseExecutor}'s single writer thread and
 * returns a {@link CompletableFuture}, so callers on Paper's main thread never block on SQLite
 * I/O. Every statement is a {@link PreparedStatement}; no method ever concatenates a
 * caller-supplied value into SQL text.
 */
public final class PlayerStateDao {

    private final Database database;
    private final DatabaseExecutor executor;

    public PlayerStateDao(Database database, DatabaseExecutor executor) {
        this.database = Objects.requireNonNull(database, "database");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /**
     * The persisted state for {@code player}.
     *
     * @param player the player to read
     * @return a future completing with the stored {@link PlayerState}, or
     *         {@link PlayerState#zeroed(UUID)} if {@code player} has no row on file
     */
    public CompletableFuture<PlayerState> get(UUID player) {
        Objects.requireNonNull(player, "player");
        return executor.submit(() -> {
            String sql = """
                    SELECT streak, last_login_day, make_up_used, last_claim_day
                    FROM player_state WHERE player_uuid = ?
                    """;
            try (PreparedStatement ps = database.connection().prepareStatement(sql)) {
                ps.setString(1, player.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return PlayerState.zeroed(player);
                    }
                    return new PlayerState(
                            player,
                            rs.getInt("streak"),
                            rs.getLong("last_login_day"),
                            rs.getInt("make_up_used") != 0,
                            rs.getLong("last_claim_day"));
                }
            }
        });
    }

    /**
     * Writes {@code state} whole, inserting a fresh row or overwriting the one already keyed
     * on {@link PlayerState#player()}.
     *
     * @param state the complete state to persist
     * @return a future completing once the write has been applied
     */
    public CompletableFuture<Void> put(PlayerState state) {
        Objects.requireNonNull(state, "state");
        return executor.submit(() -> {
            String sql = """
                    INSERT INTO player_state (player_uuid, streak, last_login_day, make_up_used, last_claim_day)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(player_uuid) DO UPDATE SET
                        streak = excluded.streak,
                        last_login_day = excluded.last_login_day,
                        make_up_used = excluded.make_up_used,
                        last_claim_day = excluded.last_claim_day
                    """;
            try (PreparedStatement ps = database.connection().prepareStatement(sql)) {
                ps.setString(1, state.player().toString());
                ps.setInt(2, state.streak());
                ps.setLong(3, state.lastLoginDay());
                ps.setInt(4, state.makeUpUsed() ? 1 : 0);
                ps.setLong(5, state.lastClaimDay());
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * Advances a player's streak and grants its rewards as one transaction, but only if the
     * stored state still equals {@code expected} -- the snapshot the streak decision was made
     * from. Two joins racing on the same snapshot (a disconnect and reconnect while the first
     * read was still queued) therefore grant once: the second finds the state already moved and
     * changes nothing.
     *
     * <p>When {@code expected} came from a missing row, the insert itself is the guard: a
     * concurrent insert makes this one hit the conflict branch, whose snapshot check then fails.
     *
     * @param expected the state the caller read and decided from
     * @param updated  the state to store
     * @param rewards  codec-encoded rewards to put in the mailbox, inserted only if the state moved
     * @param day      the server day the rewards are created on
     * @return a future completing with {@code true} if the state moved and the rewards were
     *         granted, {@code false} if the state had already changed and nothing was written
     */
    public CompletableFuture<Boolean> awardIfUnchanged(
            PlayerState expected, PlayerState updated, List<String> rewards, long day) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(updated, "updated");
        if (!expected.player().equals(updated.player())) {
            throw new IllegalArgumentException("expected and updated must be the same player");
        }
        List<String> grants = List.copyOf(rewards);
        return executor.submit(() -> database.inTransaction(connection -> {
            String sql = """
                    INSERT INTO player_state (player_uuid, streak, last_login_day, make_up_used, last_claim_day)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(player_uuid) DO UPDATE SET
                        streak = excluded.streak,
                        last_login_day = excluded.last_login_day,
                        make_up_used = excluded.make_up_used,
                        last_claim_day = excluded.last_claim_day
                    WHERE COALESCE(player_state.streak, 0) = ?
                      AND COALESCE(player_state.last_login_day, 0) = ?
                      AND COALESCE(player_state.make_up_used, 0) = ?
                      AND COALESCE(player_state.last_claim_day, 0) = ?
                    """;
            int changed;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, updated.player().toString());
                ps.setInt(2, updated.streak());
                ps.setLong(3, updated.lastLoginDay());
                ps.setInt(4, updated.makeUpUsed() ? 1 : 0);
                ps.setLong(5, updated.lastClaimDay());
                ps.setInt(6, expected.streak());
                ps.setLong(7, expected.lastLoginDay());
                ps.setInt(8, expected.makeUpUsed() ? 1 : 0);
                ps.setLong(9, expected.lastClaimDay());
                changed = ps.executeUpdate();
            }
            if (changed != 1) {
                return false;
            }
            for (String reward : grants) {
                MailboxDao.insertRow(connection, updated.player(), reward, day);
            }
            return true;
        }));
    }
}
