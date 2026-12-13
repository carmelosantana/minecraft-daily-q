/*
 * DailyQ - daily quests, login-streak rewards, and a claim mailbox for xpfarm.org.
 * Copyright (C) 2026 Carmelo Santana
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 * See the LICENSE file at the project root for the full license text.
 */
package org.xpfarm.dailyq.listener;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.block.data.Ageable;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantInventory;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.xpfarm.dailyq.event.DailyTaskCompletedEvent;
import org.xpfarm.dailyq.reward.ItemReward;
import org.xpfarm.dailyq.reward.ItemSpec;
import org.xpfarm.dailyq.reward.RewardCodec;
import org.xpfarm.dailyq.storage.CompletionRule;
import org.xpfarm.dailyq.storage.DatabaseExecutor;
import org.xpfarm.dailyq.storage.ProgressIncrement;
import org.xpfarm.dailyq.storage.ProgressKey;
import org.xpfarm.dailyq.storage.TaskProgressDao;
import org.xpfarm.dailyq.task.DailyRotation;
import org.xpfarm.dailyq.task.ProgressBuffer;
import org.xpfarm.dailyq.task.ProgressEvaluator;
import org.xpfarm.dailyq.task.ProgressSignal;
import org.xpfarm.dailyq.task.TaskArchetype;
import org.xpfarm.dailyq.task.TaskDefinition;
import org.xpfarm.dailyq.time.DayClock;

/**
 * Turns gameplay events into daily-task progress.
 *
 * <p>This listener owns only the thin event → {@link ProgressSignal} mapping; the archetype/target
 * matching itself lives in the pure, unit-tested {@link ProgressEvaluator}. For each of today's
 * {@link DailyRotation#forDay} tasks it computes how much the event contributes and adds it to a
 * {@link ProgressBuffer}. A periodic flush (every {@code storage.progress-flush-ticks}, plus on quit,
 * reload, and disable) writes the coalesced increments in one transaction that also grants each
 * task's own {@link TaskDefinition#reward()} the first time it crosses its count and — once every
 * one of the day's tasks is complete for that player — the completion bonus, exactly once; then
 * {@link DailyTaskCompletedEvent} fires for each crossing.
 *
 * <p><b>KILL category resolution.</b> A killed entity is turned into two candidate targets: its
 * specific {@code EntityType} name (e.g. {@code ZOMBIE}) and its mob category ({@code HOSTILE} if it
 * is a {@link Monster}/{@link Enemy}, else {@code PASSIVE}). Both are evaluated against each task and
 * the larger contribution is taken, so a def targeting {@code ZOMBIE} and a def targeting
 * {@code HOSTILE} both match the same kill without ever double-counting (a single def's target is one
 * string, so at most one candidate matches it).
 *
 * <p><b>Completion-bonus double-grant guard.</b> Completion is recorded in a synthetic
 * {@code task_progress} row keyed by {@link TaskProgressDao#COMPLETION_MARKER}; the bonus is granted
 * only in the transaction that bumps that marker from 0 to 1 (see {@link TaskProgressDao#applyBatch}).
 *
 * <p>Every DAO future completes on the DB thread, so each Bukkit touch (firing the event) is
 * marshalled back to the main thread via the scheduler.
 */
public final class TaskProgressListener implements Listener {

    /** Result slot index of a villager/merchant trade inventory. */
    private static final int MERCHANT_RESULT_SLOT = 2;

    private final Plugin plugin;
    private final DailyRotation rotation;
    private final TaskProgressDao progressDao;
    private final DatabaseExecutor executor;
    private final ProgressBuffer buffer;
    private final DayClock dayClock;
    private final List<ItemSpec> completionBonus;
    private final long flushTicks;
    private BukkitTask flushTask;

    public TaskProgressListener(
            Plugin plugin, DailyRotation rotation, TaskProgressDao progressDao, DatabaseExecutor executor,
            ProgressBuffer buffer, DayClock dayClock, List<ItemSpec> completionBonus, int flushTicks) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.rotation = Objects.requireNonNull(rotation, "rotation");
        this.progressDao = Objects.requireNonNull(progressDao, "progressDao");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.buffer = Objects.requireNonNull(buffer, "buffer");
        this.dayClock = Objects.requireNonNull(dayClock, "dayClock");
        this.completionBonus = List.copyOf(Objects.requireNonNull(completionBonus, "completionBonus"));
        this.flushTicks = Math.max(1, flushTicks);
    }

    // --- Event → signal mapping ------------------------------------------------------------

    @EventHandler(ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        String material = block.getType().name();
        List<ProgressSignal> signals = new ArrayList<>(2);
        // Every break is a candidate MINE; a mature crop break is additionally a HARVEST. A task's
        // archetype decides which of these (if any) it can match.
        signals.add(new ProgressSignal(TaskArchetype.MINE, material, 1));
        if (isMatureCrop(block)) {
            signals.add(new ProgressSignal(TaskArchetype.HARVEST, material, 1));
        }
        apply(event.getPlayer(), signals);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        String material = event.getBlockPlaced().getType().name();
        apply(event.getPlayer(), List.of(new ProgressSignal(TaskArchetype.PLACE, material, 1)));
    }

    @EventHandler(ignoreCancelled = true)
    public void onCraft(CraftItemEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        ItemStack result = event.getRecipe().getResult();
        if (result == null || result.getType().isAir()) {
            return;
        }
        // Counts one recipe batch per craft click. A shift-click that crafts many batches at once
        // fires this event once and is under-counted; verified/tuned at the runtime gate.
        int amount = Math.max(1, result.getAmount());
        apply(player, List.of(new ProgressSignal(TaskArchetype.CRAFT, result.getType().name(), amount)));
    }

    @EventHandler
    public void onEntityDeath(EntityDeathEvent event) {
        LivingEntity entity = event.getEntity();
        Player killer = entity.getKiller();
        if (killer == null) {
            return;
        }
        String specific = entity.getType().name();
        String category = isHostile(entity) ? "HOSTILE" : "PASSIVE";
        // Evaluate against both the specific type and its category; ProgressEvaluator returns a
        // non-zero contribution for at most one, so max is the contribution for whichever the task
        // targets. Carried as two signals of the same KILL archetype.
        List<ProgressSignal> signals = List.of(
                new ProgressSignal(TaskArchetype.KILL, specific, 1),
                new ProgressSignal(TaskArchetype.KILL, category, 1));
        apply(killer, signals);
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        // Only merchant (villager/wandering-trader) trades are TRADE progress. Restricting to
        // MerchantInventory here also keeps this handler clear of DailyUi's own chest menus, which
        // are plain chest inventories.
        if (!(event.getInventory() instanceof MerchantInventory merchant)) {
            return;
        }
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (event.getRawSlot() != MERCHANT_RESULT_SLOT) {
            return;
        }
        ItemStack result = merchant.getItem(MERCHANT_RESULT_SLOT);
        if (result == null || result.getType().isAir()) {
            return;
        }
        // Counts one traded result stack. Detecting the exact count a shift-click sweeps out of a
        // merchant is imprecise from a click event; verified at the runtime gate.
        int amount = Math.max(1, result.getAmount());
        apply(player, List.of(new ProgressSignal(TaskArchetype.TRADE, result.getType().name(), amount)));
    }

    // --- Progress application --------------------------------------------------------------

    /**
     * Buffers {@code signals}' contribution to each of today's tasks. Nothing touches the database
     * here: the {@link ProgressBuffer} coalesces increments until the next {@link #flushTick}, the
     * player's quit, or {@link #shutdown}.
     */
    private void apply(Player player, List<ProgressSignal> signals) {
        UUID id = player.getUniqueId();
        long day = dayClock.today();
        for (TaskDefinition def : rotation.forDay(day)) {
            int delta = 0;
            for (ProgressSignal signal : signals) {
                delta += ProgressEvaluator.increment(def, signal);
            }
            if (delta > 0) {
                buffer.add(new ProgressKey(day, def.id(), id), delta);
            }
        }
    }

    /** Starts the periodic flush. Called once after registration. */
    public void start() {
        if (flushTask == null) {
            flushTask = Bukkit.getScheduler().runTaskTimer(plugin, this::flushTick, flushTicks, flushTicks);
        }
    }

    /**
     * Stops the periodic flush and queues everything still buffered. Called on reload (before the
     * replacement listener starts) and on disable (before the database executor drains), so no
     * buffered progress is lost.
     */
    public void shutdown() {
        if (flushTask != null) {
            flushTask.cancel();
            flushTask = null;
        }
        flush(buffer.drainAll());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        flush(buffer.drain(event.getPlayer().getUniqueId()));
    }

    /**
     * Periodic flush. Does nothing when nothing is buffered, and defers (keeping the buffer, which
     * keeps coalescing) while the database queue is more than half full.
     */
    void flushTick() {
        if (buffer.isEmpty()) {
            return;
        }
        if (executor.queuedTasks() > DatabaseExecutor.DEFAULT_QUEUE_CAPACITY / 2) {
            return;
        }
        flush(buffer.drainAll());
    }

    /**
     * Applies a drained batch in one transaction ({@link TaskProgressDao#applyBatch}), which also
     * grants per-task rewards and the completion bonus atomically with the crossing that earns
     * them. If the batch cannot be applied (queue full, write rolled back) it goes back into the
     * buffer for the next flush.
     */
    private void flush(Map<ProgressKey, Integer> batch) {
        if (batch.isEmpty()) {
            return;
        }
        Map<Long, List<TaskDefinition>> setsByDay = new HashMap<>();
        List<ProgressIncrement> increments = new ArrayList<>(batch.size());
        for (Map.Entry<ProgressKey, Integer> entry : batch.entrySet()) {
            ProgressKey key = entry.getKey();
            List<TaskDefinition> set = setsByDay.computeIfAbsent(key.day(), rotation::forDay);
            TaskDefinition def = null;
            for (TaskDefinition candidate : set) {
                if (candidate.id().equals(key.taskId())) {
                    def = candidate;
                    break;
                }
            }
            int target = def == null ? Integer.MAX_VALUE : def.count();
            String reward = def == null ? null : RewardCodec.encode(def.reward());
            increments.add(new ProgressIncrement(key, entry.getValue(), target, reward));
        }
        Map<Long, CompletionRule> rules = new HashMap<>();
        if (!completionBonus.isEmpty()) {
            String bonus = RewardCodec.encode(ItemReward.of(completionBonus));
            setsByDay.forEach((day, set) -> {
                if (!set.isEmpty()) {
                    Map<String, Integer> targets = new HashMap<>();
                    for (TaskDefinition def : set) {
                        targets.put(def.id(), def.count());
                    }
                    rules.put(day, new CompletionRule(targets, bonus));
                }
            });
        }

        progressDao.applyBatch(increments, rules).whenComplete((crossed, ex) -> {
            if (ex != null) {
                buffer.restore(batch);
                plugin.getLogger().warning("DailyQ: could not save task progress (" + batch.size()
                        + " entries kept for the next flush): " + ex);
                return;
            }
            for (ProgressKey key : crossed) {
                runMain(() -> Bukkit.getPluginManager()
                        .callEvent(new DailyTaskCompletedEvent(key.player(), key.taskId())));
            }
        });
    }

    // --- Classification helpers ------------------------------------------------------------

    private static boolean isMatureCrop(Block block) {
        return block.getBlockData() instanceof Ageable ageable && ageable.getAge() >= ageable.getMaximumAge();
    }

    /**
     * Whether {@code entity} counts as a {@code HOSTILE} kill target. {@link Enemy} is the broad
     * marker for aggressive mobs — it covers slimes, ghasts, phantoms, and bosses, and Paper's
     * {@link Monster} interface already extends it, so checking {@code Enemy} alone is sufficient.
     */
    private static boolean isHostile(LivingEntity entity) {
        return entity instanceof Enemy;
    }

    private void runMain(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }
}
