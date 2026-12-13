/*
 * DailyQ - daily quests, login-streak rewards, and a claim mailbox for xpfarm.org.
 * Copyright (C) 2026 Carmelo Santana
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 * See the LICENSE file at the project root for the full license text.
 */
package org.xpfarm.dailyq.mailbox;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.inventory.ItemStack;
import org.xpfarm.dailyq.reward.ItemReward;
import org.xpfarm.dailyq.reward.RewardCodec;
import org.xpfarm.dailyq.storage.MailboxDao;
import org.xpfarm.dailyq.storage.MailboxRow;

/**
 * Grants, lists, and claims mailbox rewards, backed by {@link MailboxDao}.
 *
 * <p>Inventory-fit logic is a Bukkit concern the caller owns: {@link #claim} takes a {@code
 * deposit} function that is handed each pending reward's {@link ItemStack ItemStacks} and
 * either delivers all of them (returning no leftovers) or none. Rows are reserved for the length
 * of a claim and settled from the deposit's actual outcome; see {@link #claim}. This keeps the service testable with a fake {@code deposit} and the real DAO, with no
 * running Bukkit server required.
 *
 * <p>Every method composes the DAO's {@link CompletableFuture}s rather than blocking, so callers
 * on Paper's main thread never wait on SQLite I/O.
 */
public final class MailboxService {

    private static final Logger LOG = Logger.getLogger(MailboxService.class.getName());

    private final MailboxDao dao;

    /** Rows reserved by an in-flight claim whose deposit has not run yet. */
    private final Set<Long> awaitingDeposit = ConcurrentHashMap.newKeySet();

    public MailboxService(MailboxDao dao) {
        this.dao = Objects.requireNonNull(dao, "dao");
    }

    /**
     * Encodes {@code reward} and inserts a new, unclaimed mailbox entry for {@code player}.
     *
     * @param player the player the reward is owed to
     * @param reward the reward to grant
     * @param day    the server day the entry is created on
     * @return a future completing once the row has been inserted
     */
    public CompletableFuture<Void> grant(UUID player, ItemReward reward, long day) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(reward, "reward");
        String encoded = RewardCodec.encode(reward);
        return dao.insert(player, encoded, day).thenApply(id -> null);
    }

    /**
     * Every unclaimed reward waiting for {@code player}, decoded.
     *
     * @param player the player to read
     * @return a future completing with one {@link PendingReward} per unclaimed entry, in no
     *         particular order; empty if the player has none
     */
    public CompletableFuture<List<PendingReward>> pending(UUID player) {
        Objects.requireNonNull(player, "player");
        return dao.listUnclaimed(player)
                .thenApply(
                        rows ->
                                rows.stream()
                                        .map(
                                                row ->
                                                        new PendingReward(
                                                                row.id(), RewardCodec.decode(row.reward())))
                                        .toList());
    }

    /**
     * Delivers every unclaimed reward for {@code player} via {@code deposit}, run on
     * {@code mainThread}.
     *
     * <ol>
     *   <li>The player's unclaimed rows are <b>reserved</b> in one DB task ({@link
     *       MailboxDao#reserveUnclaimed}), so a second claim -- a double click, a reconnect --
     *       cannot pick up the same rows while this one is in flight.</li>
     *   <li>{@code deposit} runs on {@code mainThread}, synchronously, once per row; its outcome is
     *       therefore always known: empty leftovers means delivered, non-empty means nothing was
     *       given. A deposit that throws has an unknown outcome and its row stays reserved.</li>
     *   <li>Rows are settled from that actual outcome ({@link MailboxDao#settle}): delivered rows
     *       become claimed, undelivered rows go back to unclaimed.</li>
     * </ol>
     *
     * <p>If {@code mainThread} refuses the work (plugin stopping), every row is released, since
     * nothing ran. If it accepts the work but it never runs (the scheduler is cancelled at
     * disable), {@link #releaseUndelivered} releases those rows from {@code onDisable}.
     *
     * @param player     the player claiming their mailbox
     * @param deposit    the inventory-fit function: given the reward's item stacks, gives either
     *                   all of them and returns an empty list, or none of them and returns them
     * @param mainThread runs the deposit step; the server main thread in production
     * @return a future completing with how many rows were delivered and how many remain pending
     */
    public CompletableFuture<ClaimResult> claim(
            UUID player, Function<List<ItemStack>, List<ItemStack>> deposit, Executor mainThread) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(deposit, "deposit");
        Objects.requireNonNull(mainThread, "mainThread");
        return dao.reserveUnclaimed(player).thenCompose(rows -> {
            if (rows.isEmpty()) {
                return CompletableFuture.completedFuture(new ClaimResult(0, 0));
            }
            List<Long> ids = rows.stream().map(MailboxRow::id).toList();
            awaitingDeposit.addAll(ids);
            CompletableFuture<Outcome> delivered = new CompletableFuture<>();
            try {
                mainThread.execute(() -> {
                    try {
                        delivered.complete(depositAll(rows, deposit));
                    } catch (Throwable t) {
                        delivered.completeExceptionally(t);
                    }
                });
            } catch (RuntimeException refused) {
                awaitingDeposit.removeAll(ids);
                return dao.settle(List.of(), ids).thenCompose(v -> CompletableFuture.failedFuture(refused));
            }
            return delivered.thenCompose(outcome -> dao.settle(outcome.delivered(), outcome.released())
                    .thenApply(v -> new ClaimResult(
                            outcome.delivered().size(), rows.size() - outcome.delivered().size())));
        });
    }

    /**
     * Releases every row that is reserved for a claim whose deposit has not started yet. Call on
     * the main thread from {@code onDisable}, before the database executor closes: the scheduler
     * drops those deposit tasks, so their rows were definitely not delivered.
     *
     * @return a future completing once the release is written
     */
    public CompletableFuture<Void> releaseUndelivered() {
        List<Long> ids = new ArrayList<>(awaitingDeposit);
        awaitingDeposit.removeAll(ids);
        return dao.settle(List.of(), ids);
    }

    private Outcome depositAll(List<MailboxRow> rows, Function<List<ItemStack>, List<ItemStack>> deposit) {
        List<Long> delivered = new ArrayList<>();
        List<Long> released = new ArrayList<>();
        for (MailboxRow row : rows) {
            if (!awaitingDeposit.remove(row.id())) {
                // Already released by releaseUndelivered (shutdown): do not deliver it now.
                continue;
            }
            List<ItemStack> leftovers;
            try {
                leftovers = deposit.apply(RewardCodec.decode(row.reward()).toItemStacks());
            } catch (RuntimeException unknown) {
                // Outcome unknown: leave this row reserved rather than risk delivering it twice.
                LOG.warning("DailyQ: mailbox row " + row.id() + " left reserved; deposit failed with an "
                        + "unknown outcome: " + unknown);
                continue;
            }
            (leftovers.isEmpty() ? delivered : released).add(row.id());
        }
        return new Outcome(delivered, released);
    }

    private record Outcome(List<Long> delivered, List<Long> released) {
    }
}
