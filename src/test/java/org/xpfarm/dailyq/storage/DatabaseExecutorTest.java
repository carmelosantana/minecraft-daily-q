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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The bounded-queue behaviour of {@link DatabaseExecutor}; no database involved. */
final class DatabaseExecutorTest {

    /**
     * The queue is bounded: once it is full, a further submit is refused through its future
     * (never run, never thrown into the caller) while the tasks already queued still run.
     */
    @Test
    void aFullQueueRefusesFurtherWorkThroughTheFutureWithoutRunningIt() throws Exception {
        DatabaseExecutor executor = new DatabaseExecutor(10_000, 2_000, 2);
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch running = new CountDownLatch(1);
        AtomicInteger ran = new AtomicInteger();
        try {
            executor.submit(() -> {
                running.countDown();
                gate.await();
                return null;
            });
            assertTrue(running.await(10, TimeUnit.SECONDS), "the writer thread never started");
            CompletableFuture<Integer> queued1 = executor.submit(ran::incrementAndGet);
            CompletableFuture<Integer> queued2 = executor.submit(ran::incrementAndGet);
            assertEquals(2, executor.queuedTasks());

            CompletableFuture<Integer> refused = executor.submit(ran::incrementAndGet);

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> refused.get(5, TimeUnit.SECONDS));
            assertInstanceOf(java.util.concurrent.RejectedExecutionException.class, failure.getCause());
            gate.countDown();
            queued1.get(5, TimeUnit.SECONDS);
            queued2.get(5, TimeUnit.SECONDS);
            assertEquals(2, ran.get(), "the refused task must never run");
        } finally {
            gate.countDown();
            executor.close();
        }
    }

    @Test
    void submitAfterCloseFailsTheFutureInsteadOfThrowing() {
        DatabaseExecutor executor = new DatabaseExecutor();
        executor.close();

        CompletableFuture<Object> late = executor.submit(() -> "never");

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> late.get(5, TimeUnit.SECONDS));
        assertInstanceOf(java.util.concurrent.RejectedExecutionException.class, failure.getCause());
    }
}
