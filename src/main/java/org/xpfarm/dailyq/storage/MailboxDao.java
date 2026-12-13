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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Reads and writes the {@code mailbox} table: one row per unclaimed (or claimed) reward waiting
 * for a player, keyed by an auto-incrementing id.
 *
 * <p>The {@code reward} column stores the raw encoded string a {@code reward.RewardCodec}
 * produces; this class never parses or interprets it, matching the "raw strings from the
 * reward codec" contract at the service layer.
 *
 * <p>Every public method here runs on {@link DatabaseExecutor}'s single writer thread and
 * returns a {@link CompletableFuture}, so callers on Paper's main thread never block on SQLite
 * I/O. Every statement is a {@link PreparedStatement}; no method ever concatenates a
 * caller-supplied value into SQL text.
 */
public final class MailboxDao {

    /** {@code claimed} value: waiting for a claim. */
    static final int UNCLAIMED = 0;
    /** {@code claimed} value: delivered. */
    static final int CLAIMED = 1;
    /**
     * {@code claimed} value: reserved by an in-flight claim. A reserved row is invisible to
     * {@link #listUnclaimed} and to every other claim, so two claims can never deliver it twice;
     * it leaves this state only when the claim reports delivered ({@link #CLAIMED}) or definitely
     * not delivered ({@link #UNCLAIMED}). A row still reserved at startup has an unknown outcome
     * (the server stopped hard mid-claim) and is left for an admin; see {@link #countReserved}.
     */
    static final int RESERVED = 2;

    private final Database database;
    private final DatabaseExecutor executor;

    public MailboxDao(Database database, DatabaseExecutor executor) {
        this.database = Objects.requireNonNull(database, "database");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /**
     * Inserts a new, unclaimed mailbox entry for {@code player}.
     *
     * @param player     the player the reward is owed to
     * @param reward     the raw, codec-encoded reward string
     * @param createdDay the server day the entry was created on
     * @return a future completing with the new row's generated id
     */
    public CompletableFuture<Long> insert(UUID player, String reward, long createdDay) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(reward, "reward");
        return executor.submit(() -> insertRow(database.connection(), player, reward, createdDay));
    }

    /**
     * Inserts one unclaimed row on {@code connection}, for callers that are already on the
     * executor thread and need the insert inside their own transaction.
     */
    static long insertRow(Connection connection, UUID player, String reward, long createdDay)
            throws SQLException {
        String sql = """
                INSERT INTO mailbox (player_uuid, reward, created_day, claimed)
                VALUES (?, ?, ?, 0)
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, player.toString());
            ps.setString(2, reward);
            ps.setLong(3, createdDay);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    /**
     * Every unclaimed mailbox entry for {@code player}.
     *
     * @param player the player to read
     * @return a future completing with one {@link MailboxRow} per unclaimed entry, in no
     *         particular order; empty if the player has none
     */
    public CompletableFuture<List<MailboxRow>> listUnclaimed(UUID player) {
        Objects.requireNonNull(player, "player");
        return executor.submit(() -> {
            String sql = """
                    SELECT id, reward, created_day FROM mailbox
                    WHERE player_uuid = ? AND claimed = 0
                    """;
            try (PreparedStatement ps = database.connection().prepareStatement(sql)) {
                ps.setString(1, player.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    List<MailboxRow> rows = new ArrayList<>();
                    while (rs.next()) {
                        rows.add(new MailboxRow(rs.getLong("id"), rs.getString("reward"), rs.getLong("created_day")));
                    }
                    return rows;
                }
            }
        });
    }

    /**
     * Marks the mailbox entry {@code id} as claimed, removing it from future
     * {@link #listUnclaimed} results. A no-op if no such row exists.
     *
     * @param id the mailbox row to mark claimed
     * @return a future completing once the write has been applied
     */
    public CompletableFuture<Void> markClaimed(long id) {
        return executor.submit(() -> {
            String sql = "UPDATE mailbox SET claimed = 1 WHERE id = ?";
            try (PreparedStatement ps = database.connection().prepareStatement(sql)) {
                ps.setLong(1, id);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * Atomically reserves every unclaimed row for {@code player} for one claim attempt and
     * returns them. Runs as one task on the single DB thread, so a second claim queued behind it
     * sees none of these rows.
     *
     * @param player the player claiming
     * @return a future completing with the rows now reserved for this caller
     */
    public CompletableFuture<List<MailboxRow>> reserveUnclaimed(UUID player) {
        Objects.requireNonNull(player, "player");
        return executor.submit(() -> database.inTransaction(connection -> {
            List<MailboxRow> rows = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement("""
                    SELECT id, reward, created_day FROM mailbox
                    WHERE player_uuid = ? AND claimed = 0
                    """)) {
                ps.setString(1, player.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new MailboxRow(rs.getLong("id"), rs.getString("reward"), rs.getLong("created_day")));
                    }
                }
            }
            List<MailboxRow> reserved = new ArrayList<>(rows.size());
            try (PreparedStatement ps = connection.prepareStatement(
                    "UPDATE mailbox SET claimed = " + RESERVED + " WHERE id = ? AND claimed = " + UNCLAIMED)) {
                for (MailboxRow row : rows) {
                    ps.setLong(1, row.id());
                    if (ps.executeUpdate() == 1) {
                        reserved.add(row);
                    }
                }
            }
            return reserved;
        }));
    }

    /**
     * Settles reserved rows: {@code delivered} become claimed, {@code released} go back to
     * unclaimed. Rows not in either list stay reserved. Only rows currently reserved change.
     *
     * @param delivered rows whose reward reached the player
     * @param released  rows whose reward definitely did not
     * @return a future completing once both updates commit
     */
    public CompletableFuture<Void> settle(List<Long> delivered, List<Long> released) {
        List<Long> done = List.copyOf(delivered);
        List<Long> back = List.copyOf(released);
        if (done.isEmpty() && back.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return executor.submit(() -> database.inTransaction(connection -> {
            setFromReserved(connection, done, CLAIMED);
            setFromReserved(connection, back, UNCLAIMED);
            return null;
        }));
    }

    private static void setFromReserved(Connection connection, List<Long> ids, int state) throws SQLException {
        if (ids.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE mailbox SET claimed = ? WHERE id = ? AND claimed = " + RESERVED)) {
            for (long id : ids) {
                ps.setInt(1, state);
                ps.setLong(2, id);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /**
     * How many rows are still reserved. Called once at startup: any reserved row then was left by
     * a hard stop mid-claim, so whether it was delivered is unknown and it is not re-offered.
     *
     * @return a future completing with the count
     */
    public CompletableFuture<Integer> countReserved() {
        return executor.submit(() -> {
            try (PreparedStatement ps = database.connection().prepareStatement(
                    "SELECT COUNT(*) FROM mailbox WHERE claimed = " + RESERVED);
                    ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        });
    }
}
