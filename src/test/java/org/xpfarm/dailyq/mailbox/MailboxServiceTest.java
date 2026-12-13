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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.xpfarm.dailyq.reward.ItemReward;
import org.xpfarm.dailyq.reward.ItemSpec;
import org.xpfarm.dailyq.storage.Database;
import org.xpfarm.dailyq.storage.DatabaseExecutor;
import org.xpfarm.dailyq.storage.MailboxDao;

/**
 * Exercises {@link MailboxService} against the real {@link MailboxDao} over a SQLite file in a
 * JUnit {@link TempDir}, following the same setup pattern as {@code storage.PersistenceTest}.
 *
 * <p>{@code ItemStack} cannot be constructed off a live Paper server (its constructor reaches
 * into {@code Registry}, which throws {@code IllegalStateException: No RegistryAccess
 * implementation found} headlessly). So every reward used here has an empty item list: {@link
 * org.xpfarm.dailyq.reward.ItemReward#toItemStacks()} short-circuits to an empty list without
 * constructing anything, keeping {@link MailboxService#claim} exercisable headlessly. The fake
 * {@code deposit} functions never inspect the (always-empty) stacks they're handed; they signal
 * "rejected, nothing fit" by returning a {@code List<ItemStack>} holding a {@code null} element
 * -- non-empty by count, without ever calling an {@code ItemStack} constructor -- and signal
 * "fully delivered" by returning {@link List#of()}.
 */
final class MailboxServiceTest {

    private static final long AWAIT_SECONDS = 5;

    private DatabaseExecutor executor;
    private Database database;
    private MailboxService service;
    private MailboxDao dao;

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("dailyq.db");
        Path tmpdir = tempDir.resolve("sqlite-tmp");
        database = Database.open(dbFile, tmpdir.toString(), 5_000);
        executor = new DatabaseExecutor();
        dao = new MailboxDao(database, executor);
        service = new MailboxService(dao);
    }

    @AfterEach
    void tearDown() throws Exception {
        executor.close();
        database.close();
    }

    private static List<ItemStack> rejected() {
        List<ItemStack> leftovers = new ArrayList<>();
        leftovers.add(null);
        return leftovers;
    }

    @Test
    void grantThenPendingReturnsTheDecodedReward() throws Exception {
        UUID player = UUID.randomUUID();
        ItemReward reward = ItemReward.of(List.of(new ItemSpec(Material.DIAMOND, 3)));

        service.grant(player, reward, 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);
        List<PendingReward> pending = service.pending(player).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        assertEquals(1, pending.size());
        assertEquals(reward, pending.get(0).reward());
    }

    @Test
    void claimWithAcceptingDepositMarksAllClaimedAndReportsNoneRemaining() throws Exception {
        UUID player = UUID.randomUUID();
        ItemReward reward = ItemReward.of(List.of());
        service.grant(player, reward, 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);
        service.grant(player, reward, 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        ClaimResult result =
                service.claim(player, stacks -> List.<ItemStack>of(), Runnable::run).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        assertEquals(2, result.claimedCount());
        assertEquals(0, result.remainingCount());
        assertTrue(service.pending(player).get(AWAIT_SECONDS, TimeUnit.SECONDS).isEmpty());
    }

    @Test
    void claimWithRejectingDepositLeavesRowsPendingAndReportsRemaining() throws Exception {
        UUID player = UUID.randomUUID();
        ItemReward reward = ItemReward.of(List.of());
        service.grant(player, reward, 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);
        service.grant(player, reward, 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        ClaimResult result =
                service.claim(player, stacks -> rejected(), Runnable::run).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        assertEquals(0, result.claimedCount());
        assertEquals(2, result.remainingCount());
        assertEquals(2, service.pending(player).get(AWAIT_SECONDS, TimeUnit.SECONDS).size());
    }

    @Test
    void claimWithOneRejectionAmongAcceptancesLeavesOnlyThatRowPending() throws Exception {
        UUID player = UUID.randomUUID();
        ItemReward reward = ItemReward.of(List.of());
        service.grant(player, reward, 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);
        service.grant(player, reward, 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        int[] callCount = {0};
        ClaimResult result =
                service.claim(
                                player,
                                stacks -> {
                                    callCount[0]++;
                                    // Reject only the first call this claim() makes; accept the rest.
                                    return callCount[0] == 1 ? rejected() : List.<ItemStack>of();
                                },
                                Runnable::run)
                        .get(AWAIT_SECONDS, TimeUnit.SECONDS);

        assertEquals(1, result.claimedCount());
        assertEquals(1, result.remainingCount());
        assertEquals(1, service.pending(player).get(AWAIT_SECONDS, TimeUnit.SECONDS).size());
    }

    /**
     * Two claims in flight at once (a double click, or a reconnect) must not both deliver the same
     * rows: the first reserves them, so the second finds nothing.
     */
    @Test
    void aSecondClaimWhileTheFirstIsInFlightDeliversNothingTwice() throws Exception {
        UUID player = UUID.randomUUID();
        ItemReward reward = ItemReward.of(List.of());
        service.grant(player, reward, 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);
        service.grant(player, reward, 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
        AtomicInteger deposits = new AtomicInteger();
        var first = service.claim(player, stacks -> {
            deposits.incrementAndGet();
            return List.<ItemStack>of();
        }, mainQueue::add);
        // Wait until the first claim has reserved and handed its deposit to the "main thread".
        Runnable firstDeposit = mainQueue.poll(AWAIT_SECONDS, TimeUnit.SECONDS);
        assertTrue(firstDeposit != null, "first claim never reached its deposit step");

        ClaimResult second = service.claim(player, stacks -> {
            deposits.incrementAndGet();
            return List.<ItemStack>of();
        }, Runnable::run).get(AWAIT_SECONDS, TimeUnit.SECONDS);
        assertEquals(0, second.claimedCount());
        assertTrue(service.pending(player).get(AWAIT_SECONDS, TimeUnit.SECONDS).isEmpty(),
                "reserved rows must not show as pending to anyone else");

        firstDeposit.run();
        ClaimResult firstResult = first.get(AWAIT_SECONDS, TimeUnit.SECONDS);
        assertEquals(2, firstResult.claimedCount());
        assertEquals(2, deposits.get(), "each row is deposited exactly once");
    }

    @Test
    void aRefusedMainThreadReleasesTheRowsBecauseNothingWasDelivered() throws Exception {
        UUID player = UUID.randomUUID();
        service.grant(player, ItemReward.of(List.of()), 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        var claim = service.claim(player, stacks -> List.<ItemStack>of(), task -> {
            throw new RejectedExecutionException("stopping");
        });

        assertThrows(ExecutionException.class, () -> claim.get(AWAIT_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, service.pending(player).get(AWAIT_SECONDS, TimeUnit.SECONDS).size());
    }

    /**
     * A deposit accepted by the scheduler but dropped at shutdown never ran, so
     * releaseUndelivered puts its rows back; and if the dropped task somehow runs afterwards it
     * must not deliver them.
     */
    @Test
    void releaseUndeliveredReturnsRowsWhoseDepositNeverRanAndBlocksALateDeposit() throws Exception {
        UUID player = UUID.randomUUID();
        service.grant(player, ItemReward.of(List.of()), 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);
        java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
        AtomicInteger deposits = new AtomicInteger();
        var claim = service.claim(player, stacks -> {
            deposits.incrementAndGet();
            return List.<ItemStack>of();
        }, mainQueue::add);
        Runnable dropped = mainQueue.poll(AWAIT_SECONDS, TimeUnit.SECONDS);
        assertTrue(dropped != null);

        service.releaseUndelivered().get(AWAIT_SECONDS, TimeUnit.SECONDS);
        assertEquals(1, service.pending(player).get(AWAIT_SECONDS, TimeUnit.SECONDS).size());

        dropped.run();
        assertEquals(0, claim.get(AWAIT_SECONDS, TimeUnit.SECONDS).claimedCount());
        assertEquals(0, deposits.get());
        assertEquals(1, service.pending(player).get(AWAIT_SECONDS, TimeUnit.SECONDS).size());
    }

    /** A deposit that throws has an unknown outcome: its row is neither claimed nor re-offered. */
    @Test
    void aDepositWithAnUnknownOutcomeLeavesTheRowReservedNotPending() throws Exception {
        UUID player = UUID.randomUUID();
        service.grant(player, ItemReward.of(List.of()), 100L).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        ClaimResult result = service.claim(player, stacks -> {
            throw new IllegalStateException("inventory blew up mid-add");
        }, Runnable::run).get(AWAIT_SECONDS, TimeUnit.SECONDS);

        assertEquals(0, result.claimedCount());
        assertTrue(service.pending(player).get(AWAIT_SECONDS, TimeUnit.SECONDS).isEmpty());
        assertEquals(1, dao.countReserved().get(AWAIT_SECONDS, TimeUnit.SECONDS));
    }
}
