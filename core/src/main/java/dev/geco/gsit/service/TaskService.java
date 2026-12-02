package dev.geco.gsit.service;

import dev.geco.gsit.GSitMain;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Schedules deferred work on an entity, location, global, or asynchronous context.
 * The older boolean/nullable overloads remain as compatibility adapters; new callsites should
 * choose an explicit scheduling method. Every scheduling method in this class defers its action.
 * On runtimes with task schedulers, a non-null entity or location selects that owner regardless
 * of the legacy sync flag. Legacy Bukkit uses the sync flag to choose its main or async scheduler.
 * On Folia, global ownership does not imply ownership of an entity or location.
 */
public class TaskService {

    public enum ScheduleResult {
        ACCEPTED,
        REJECTED,
        DISABLED
    }

    private final GSitMain gSitMain;
    private final ConcurrentMap<UUID, TrackedTask> tasks = new ConcurrentHashMap<>();
    private final ThreadLocal<Integer> asyncCallbackDepth = new ThreadLocal<>();

    public TaskService(GSitMain gSitMain) {
        this.gSitMain = gSitMain;
    }

    /** Returns a detached, weakly consistent snapshot of the registered repeating tasks. */
    public List<UUID> getTasks() {
        List<UUID> snapshot = new ArrayList<>();
        tasks.forEach((taskId, task) -> {
            if(task.isActive()) snapshot.add(taskId);
        });
        return snapshot;
    }

    /** Checks ownership without reading the entity's location or state. */
    public boolean owns(@NotNull Entity entity) {
        if(gSitMain.supportsTaskFeature()) return ModernScheduler.owns(entity);
        return Bukkit.isPrimaryThread();
    }

    /** Checks ownership of this location; a world-less location has no owner. */
    public boolean owns(@NotNull Location location) {
        if(location.getWorld() == null) return false;
        if(gSitMain.supportsTaskFeature()) return ModernScheduler.owns(location);
        return Bukkit.isPrimaryThread();
    }

    /** Returns whether the current thread is the global tick thread (or legacy main thread). */
    public boolean ownsGlobal() {
        if(gSitMain.supportsTaskFeature()) return ModernScheduler.ownsGlobal(gSitMain.isFoliaServer());
        return Bukkit.isPrimaryThread();
    }

    /**
     * Identifies a callback submitted through this service's async route.
     * This is not permission to access Bukkit world, entity, or chunk state.
     */
    public boolean isAsyncContext() {
        return asyncCallbackDepth.get() != null;
    }

    /**
     * Removes immediately when already on the Folia entity owner; otherwise schedules on that
     * owner. The inline branch preserves this helper's established behavior.
     */
    public void removeEntity(@NotNull Entity entity) {
        if(gSitMain.isFoliaServer() && !owns(entity)) runForEntity(entity, entity::remove, null);
        else entity.remove();
    }

    /**
     * Always defers the action. On APIs with an entity scheduler, ACCEPTED means the scheduler
     * accepted the run or retirement outcome; REJECTED means it was already retired and neither
     * callback will run. If it retires after acceptance, the run and retirement callback are
     * mutually exclusive. On legacy Bukkit, the service queues a main-thread validity check, so
     * retirement is only observed when that callback runs. The retirement callback on the native
     * path runs in restricted region code and must not touch Bukkit world, chunk, or entity state.
     */
    public ScheduleResult runForEntity(@NotNull Entity entity, @NotNull Runnable runnable, @Nullable Runnable retired) {
        return scheduleForEntity(entity, runnable, retired, 0, false);
    }

    /** Always defers the action to the location owner; the location is snapshotted before scheduling. */
    public ScheduleResult runAtLocation(@NotNull Location location, @NotNull Runnable runnable) {
        if(!gSitMain.isEnabled()) return ScheduleResult.DISABLED;
        Location snapshot = location.clone();
        if(snapshot.getWorld() == null) return ScheduleResult.REJECTED;
        return submit(() -> ModernScheduler.runAtLocation(gSitMain, snapshot, runnable, false, 0),
                () -> scheduleLegacy(runnable, true, 0, false));
    }

    /** Always defers the action to the global owner. */
    public ScheduleResult runGlobal(@NotNull Runnable runnable) {
        return submit(() -> ModernScheduler.runGlobal(gSitMain, runnable, false, 0),
                () -> scheduleLegacy(runnable, true, 0, false));
    }

    /** Always defers the action to an async scheduler; its callback must not access world or entity state. */
    public ScheduleResult runAsync(@NotNull Runnable runnable) {
        Runnable asyncRunnable = inAsyncContext(runnable);
        return submit(() -> ModernScheduler.runAsync(gSitMain, asyncRunnable),
                () -> scheduleLegacy(asyncRunnable, false, 0, false));
    }

    /** Uses entity ownership for a delayed action; retirement callback restrictions match {@link #runForEntity(Entity, Runnable, Runnable)}. */
    public ScheduleResult runForEntityDelayed(@NotNull Entity entity, @NotNull Runnable runnable, @Nullable Runnable retired, long ticks) {
        return scheduleForEntity(entity, runnable, retired, ticks, true);
    }

    /** Entity-owned delayed scheduling without a retirement callback. */
    public ScheduleResult runForEntityDelayed(@NotNull Runnable runnable, @NotNull Entity entity, long ticks) {
        return runForEntityDelayed(entity, runnable, null, ticks);
    }

    private ScheduleResult runAtLocationDelayed(@NotNull Location location, @NotNull Runnable runnable, long ticks) {
        if(!gSitMain.isEnabled()) return ScheduleResult.DISABLED;
        Location snapshot = location.clone();
        if(snapshot.getWorld() == null) return ScheduleResult.REJECTED;
        return submit(() -> ModernScheduler.runAtLocation(gSitMain, snapshot, runnable, true, ticks),
                () -> scheduleLegacy(runnable, true, ticks, true));
    }

    public ScheduleResult runGlobalDelayed(@NotNull Runnable runnable, long ticks) {
        return submit(() -> ModernScheduler.runGlobal(gSitMain, runnable, true, ticks),
                () -> scheduleLegacy(runnable, true, ticks, true));
    }

    private ScheduleResult runAsyncDelayed(@NotNull Runnable runnable, long ticks) {
        Runnable asyncRunnable = inAsyncContext(runnable);
        return submit(() -> ModernScheduler.runAsyncDelayed(gSitMain, asyncRunnable, ticks * 50, TimeUnit.MILLISECONDS),
                () -> scheduleLegacy(asyncRunnable, false, ticks, true));
    }

    /**
     * Repeats on the entity owner and removes the registry entry on retirement. The retirement
     * callback runs in restricted region code and must not touch Bukkit world, chunk, or entity state.
     */
    public @Nullable UUID runAtFixedRateForEntity(@NotNull Entity entity, @NotNull Runnable runnable, @Nullable Runnable retired, long delayTicks, long ticks) {
        if(!gSitMain.supportsTaskFeature()) return scheduleLegacyEntityRepeating(entity, runnable, retired, delayTicks, ticks);

        return registerRepeating(runnable, retired, (task, onRetired) ->
                ModernScheduler.runAtFixedRateForEntity(gSitMain, entity, task, onRetired,
                        positiveTicks(delayTicks), positiveTicks(ticks)));
    }

    private @Nullable UUID runAtFixedRateAtLocation(@NotNull Location location, @NotNull Runnable runnable, long delayTicks, long ticks) {
        Location snapshot = location.clone();
        if(snapshot.getWorld() == null) return null;
        if(!gSitMain.supportsTaskFeature()) return scheduleLegacyRepeating(runnable, true, delayTicks, ticks);

        return registerRepeating(runnable, null, (task, retired) ->
                ModernScheduler.runAtLocationFixedRate(gSitMain, snapshot, task,
                        positiveTicks(delayTicks), positiveTicks(ticks)));
    }

    public @Nullable UUID runAtFixedRateGlobal(@NotNull Runnable runnable, long delayTicks, long ticks) {
        if(!gSitMain.supportsTaskFeature()) return scheduleLegacyRepeating(runnable, true, delayTicks, ticks);

        return registerRepeating(runnable, null, (task, retired) ->
                ModernScheduler.runGlobalFixedRate(gSitMain, task, positiveTicks(delayTicks), positiveTicks(ticks)));
    }

    private @Nullable UUID runAtFixedRateAsync(@NotNull Runnable runnable, long delayTicks, long ticks) {
        if(!gSitMain.supportsTaskFeature()) return scheduleLegacyRepeating(runnable, false, delayTicks, ticks);

        long delayMillis = delayTicks <= 0 ? 1 : delayTicks * 50;
        long periodMillis = (ticks <= 0 ? 1 : ticks) * 50;
        return registerRepeating(inAsyncContext(runnable), null, (task, retired) ->
                ModernScheduler.runAsyncFixedRate(gSitMain, task, delayMillis, periodMillis, TimeUnit.MILLISECONDS));
    }

    public void run(@NotNull Runnable runnable) { run(runnable, true, null, null); }

    public void run(@NotNull Runnable runnable, boolean sync) { run(runnable, sync, null, null); }

    public void run(@NotNull Runnable runnable, @Nullable Entity entity) { run(runnable, true, entity, null); }

    public void run(@NotNull Runnable runnable, boolean sync, @Nullable Entity entity) { run(runnable, sync, entity, null); }

    public void run(@NotNull Runnable runnable, @Nullable Location location) { run(runnable, true, null, location); }

    public void run(@NotNull Runnable runnable, boolean sync, @Nullable Location location) { run(runnable, sync, null, location); }

    private void run(@NotNull Runnable runnable, boolean sync, @Nullable Entity entity, @Nullable Location location) {
        if(gSitMain.supportsTaskFeature()) {
            if(entity != null) runForEntity(entity, runnable, null);
            else if(location != null) runAtLocation(location, runnable);
            else if(sync) runGlobal(runnable);
            else runAsync(runnable);
        } else submitLegacy(sync ? runnable : inAsyncContext(runnable), sync, 0, false);
    }

    public void runDelayed(@NotNull Runnable runnable, long ticks) { runDelayed(runnable, true, null, null, ticks); }

    public void runDelayed(@NotNull Runnable runnable, boolean sync, long ticks) { runDelayed(runnable, sync, null, null, ticks); }

    public void runDelayed(@NotNull Runnable runnable, @Nullable Entity entity, long ticks) { runDelayed(runnable, true, entity, null, ticks); }

    public void runDelayed(@NotNull Runnable runnable, boolean sync, @Nullable Entity entity, long ticks) { runDelayed(runnable, sync, entity, null, ticks); }

    public void runDelayed(@NotNull Runnable runnable, @Nullable Location location, long ticks) { runDelayed(runnable, true, null, location, ticks); }

    public void runDelayed(@NotNull Runnable runnable, boolean sync, @Nullable Location location, long ticks) { runDelayed(runnable, sync, null, location, ticks); }

    private void runDelayed(@NotNull Runnable runnable, boolean sync, @Nullable Entity entity, @Nullable Location location, long ticks) {
        if(gSitMain.supportsTaskFeature()) {
            if(entity != null) runForEntityDelayed(entity, runnable, null, ticks);
            else if(location != null) runAtLocationDelayed(location, runnable, ticks);
            else if(sync) runGlobalDelayed(runnable, ticks);
            else runAsyncDelayed(runnable, ticks);
        } else submitLegacy(sync ? runnable : inAsyncContext(runnable), sync, ticks, true);
    }

    public @Nullable UUID runAtFixedRate(@NotNull Runnable runnable, long delayTicks, long ticks) { return runAtFixedRate(runnable, true, null, null, delayTicks, ticks); }

    public @Nullable UUID runAtFixedRate(@NotNull Runnable runnable, boolean sync, long delayTicks, long ticks) { return runAtFixedRate(runnable, sync, null, null, delayTicks, ticks); }

    public @Nullable UUID runAtFixedRate(@NotNull Runnable runnable, @Nullable Entity entity, long delayTicks, long ticks) { return runAtFixedRate(runnable, true, entity, null, delayTicks, ticks); }

    public @Nullable UUID runAtFixedRate(@NotNull Runnable runnable, boolean sync, @Nullable Entity entity, long delayTicks, long ticks) { return runAtFixedRate(runnable, sync, entity, null, delayTicks, ticks); }

    public @Nullable UUID runAtFixedRate(@NotNull Runnable runnable, @Nullable Location location, long delayTicks, long ticks) { return runAtFixedRate(runnable, true, null, location, delayTicks, ticks); }

    public @Nullable UUID runAtFixedRate(@NotNull Runnable runnable, boolean sync, @Nullable Location location, long delayTicks, long ticks) { return runAtFixedRate(runnable, sync, null, location, delayTicks, ticks); }

    private @Nullable UUID runAtFixedRate(@NotNull Runnable runnable, boolean sync, @Nullable Entity entity, @Nullable Location location, long delayTicks, long ticks) {
        if(!gSitMain.isEnabled()) return null;
        if(gSitMain.supportsTaskFeature()) {
            if(entity != null) return runAtFixedRateForEntity(entity, runnable, null, delayTicks, ticks);
            if(location != null) return runAtFixedRateAtLocation(location, runnable, delayTicks, ticks);
            if(sync) return runAtFixedRateGlobal(runnable, delayTicks, ticks);
            return runAtFixedRateAsync(runnable, delayTicks, ticks);
        }
        return scheduleLegacyRepeating(runnable, sync, delayTicks, ticks);
    }

    /** Cancels a registered repeating task; null, retired, and already-cancelled IDs are no-ops. */
    public void cancel(@Nullable UUID taskId) {
        if(taskId == null) return;
        TrackedTask task = tasks.remove(taskId);
        if(task != null) task.cancel();
    }

    private ScheduleResult scheduleForEntity(Entity entity, Runnable runnable, @Nullable Runnable retired, long ticks, boolean delayed) {
        if(!gSitMain.isEnabled()) return ScheduleResult.DISABLED;
        if(!gSitMain.supportsTaskFeature()) {
            AtomicBoolean completed = new AtomicBoolean();
            Runnable callback = () -> {
                if(entity.isValid()) {
                    if(completed.compareAndSet(false, true)) runnable.run();
                } else if(retired != null && completed.compareAndSet(false, true)) retired.run();
            };
            return submitLegacy(callback, true, ticks, delayed);
        }

        AtomicBoolean completed = new AtomicBoolean();
        try {
            boolean accepted = ModernScheduler.runForEntity(gSitMain, entity, () -> {
                if(completed.compareAndSet(false, true)) runnable.run();
            }, retired == null ? null : () -> {
                if(completed.compareAndSet(false, true)) retired.run();
            }, delayed, ticks);
            return accepted ? ScheduleResult.ACCEPTED : disabledOrRejected();
        } catch (IllegalPluginAccessException exception) {
            return disabledOrThrow(exception);
        }
    }

    private ScheduleResult submit(Runnable modern, Runnable legacy) {
        if(!gSitMain.isEnabled()) return ScheduleResult.DISABLED;
        try {
            if(gSitMain.supportsTaskFeature()) modern.run();
            else legacy.run();
            return ScheduleResult.ACCEPTED;
        } catch (IllegalPluginAccessException exception) {
            return disabledOrThrow(exception);
        }
    }

    private ScheduleResult submitLegacy(Runnable runnable, boolean sync, long ticks, boolean delayed) {
        if(!gSitMain.isEnabled()) return ScheduleResult.DISABLED;
        try {
            scheduleLegacy(runnable, sync, ticks, delayed);
            return ScheduleResult.ACCEPTED;
        } catch (IllegalPluginAccessException exception) {
            return disabledOrThrow(exception);
        }
    }

    private void scheduleLegacy(Runnable runnable, boolean sync, long ticks, boolean delayed) {
        BukkitRunnable task = new BukkitRunnable() { @Override public void run() { runnable.run(); } };
        if(sync) {
            if(delayed) task.runTaskLater(gSitMain, ticks);
            else task.runTask(gSitMain);
        } else if(delayed) task.runTaskLaterAsynchronously(gSitMain, ticks);
        else task.runTaskAsynchronously(gSitMain);
    }

    private @Nullable UUID scheduleLegacyRepeating(Runnable runnable, boolean sync, long delayTicks, long ticks) {
        return registerRepeating(sync ? runnable : inAsyncContext(runnable), null, (task, retired) -> {
            BukkitRunnable repeating = new BukkitRunnable() {
                @Override public void run() { task.run(); }
            };
            return (sync ? repeating.runTaskTimer(gSitMain, delayTicks, ticks)
                    : repeating.runTaskTimerAsynchronously(gSitMain, delayTicks, ticks))::cancel;
        });
    }

    private @Nullable UUID scheduleLegacyEntityRepeating(Entity entity, Runnable runnable, @Nullable Runnable retired, long delayTicks, long ticks) {
        return registerRepeating(runnable, retired, (task, onRetired) -> {
            BukkitRunnable repeating = new BukkitRunnable() {
                @Override public void run() {
                    if(entity.isValid()) task.run();
                    else {
                        cancel();
                        onRetired.run();
                    }
                }
            };
            return repeating.runTaskTimer(gSitMain, delayTicks, ticks)::cancel;
        });
    }

    private @Nullable UUID registerRepeating(Runnable runnable, @Nullable Runnable retired, RepeatingScheduler scheduler) {
        if(!gSitMain.isEnabled()) return null;

        TrackedTask tracked = new TrackedTask();
        UUID taskId;
        do {
            taskId = UUID.randomUUID();
        } while(tasks.putIfAbsent(taskId, tracked) != null);
        UUID registeredTaskId = taskId;
        Runnable onRetired = () -> {
            tasks.remove(registeredTaskId, tracked);
            if(tracked.retire() && retired != null) retired.run();
        };
        Runnable repeating = () -> {
            if(!tracked.canRun()) return;
            try {
                runnable.run();
            } catch (RuntimeException | Error exception) {
                tasks.remove(registeredTaskId, tracked);
                tracked.cancel();
                throw exception;
            }
        };

        try {
            Runnable cancellation = scheduler.schedule(repeating, onRetired);
            if(cancellation == null) {
                tasks.remove(registeredTaskId, tracked);
                tracked.cancel();
                return null;
            }
            return tracked.install(cancellation) ? taskId : null;
        } catch (IllegalPluginAccessException exception) {
            tasks.remove(registeredTaskId, tracked);
            tracked.cancel();
            if(!gSitMain.isEnabled()) return null;
            throw exception;
        } catch (RuntimeException | Error exception) {
            tasks.remove(registeredTaskId, tracked);
            tracked.cancel();
            throw exception;
        }
    }

    private Runnable inAsyncContext(Runnable runnable) {
        return () -> {
            Integer previousDepth = asyncCallbackDepth.get();
            asyncCallbackDepth.set(previousDepth == null ? 1 : previousDepth + 1);
            try {
                runnable.run();
            } finally {
                if(previousDepth == null) asyncCallbackDepth.remove();
                else asyncCallbackDepth.set(previousDepth);
            }
        };
    }

    private ScheduleResult disabledOrRejected() {
        return gSitMain.isEnabled() ? ScheduleResult.REJECTED : ScheduleResult.DISABLED;
    }

    private ScheduleResult disabledOrThrow(IllegalPluginAccessException exception) {
        if(!gSitMain.isEnabled()) return ScheduleResult.DISABLED;
        throw exception;
    }

    private static long positiveTicks(long ticks) {
        return ticks <= 0 ? 1 : ticks;
    }

    @FunctionalInterface
    private interface RepeatingScheduler {
        @Nullable Runnable schedule(Runnable task, Runnable retired);
    }

    /** Kept separate so old Bukkit runtimes never resolve threaded-region scheduler types. */
    private static final class ModernScheduler {

        private static final Method PAPER_GLOBAL_THREAD_CHECK = findBukkitGlobalThreadCheck();
        private static volatile Method foliaGlobalThreadCheck;

        private static boolean owns(Entity entity) { return Bukkit.isOwnedByCurrentRegion(entity); }

        private static boolean owns(Location location) { return Bukkit.isOwnedByCurrentRegion(location); }

        private static boolean ownsGlobal(boolean foliaServer) {
            if(PAPER_GLOBAL_THREAD_CHECK != null) return invokeGlobalThreadCheck(PAPER_GLOBAL_THREAD_CHECK, null);
            if(!foliaServer) return Bukkit.isPrimaryThread();

            Method foliaCheck = foliaGlobalThreadCheck;
            if(foliaCheck == null) {
                try {
                    foliaCheck = Bukkit.getServer().getClass().getMethod("isOnGlobalTickThread");
                } catch (NoSuchMethodException exception) {
                    return false;
                }
                foliaGlobalThreadCheck = foliaCheck;
            }
            return invokeGlobalThreadCheck(foliaCheck, Bukkit.getServer());
        }

        private static @Nullable Method findBukkitGlobalThreadCheck() {
            try {
                return Bukkit.class.getMethod("isGlobalTickThread");
            } catch (NoSuchMethodException ignored) {
                return null;
            }
        }

        private static boolean invokeGlobalThreadCheck(Method check, @Nullable Object receiver) {
            try {
                return (boolean) check.invoke(receiver);
            } catch (IllegalAccessException exception) {
                throw new IllegalStateException("Global tick ownership check is inaccessible", exception);
            } catch (InvocationTargetException exception) {
                Throwable cause = exception.getCause();
                if(cause instanceof RuntimeException runtimeException) throw runtimeException;
                if(cause instanceof Error error) throw error;
                throw new IllegalStateException("Global tick ownership check failed", cause);
            }
        }

        private static boolean runForEntity(Plugin plugin, Entity entity, Runnable task, @Nullable Runnable retired, boolean delayed, long ticks) {
            Consumer<io.papermc.paper.threadedregions.scheduler.ScheduledTask> callback = ignored -> task.run();
            io.papermc.paper.threadedregions.scheduler.ScheduledTask scheduled = delayed
                    ? entity.getScheduler().runDelayed(plugin, callback, retired, ticks)
                    : entity.getScheduler().run(plugin, callback, retired);
            return scheduled != null;
        }

        private static void runAtLocation(Plugin plugin, Location location, Runnable task, boolean delayed, long ticks) {
            if(delayed) Bukkit.getRegionScheduler().runDelayed(plugin, location, ignored -> task.run(), ticks);
            else Bukkit.getRegionScheduler().run(plugin, location, ignored -> task.run());
        }

        private static void runGlobal(Plugin plugin, Runnable task, boolean delayed, long ticks) {
            if(delayed) Bukkit.getGlobalRegionScheduler().runDelayed(plugin, ignored -> task.run(), ticks);
            else Bukkit.getGlobalRegionScheduler().run(plugin, ignored -> task.run());
        }

        private static void runAsync(Plugin plugin, Runnable task) {
            Bukkit.getAsyncScheduler().runNow(plugin, ignored -> task.run());
        }

        private static void runAsyncDelayed(Plugin plugin, Runnable task, long delay, TimeUnit unit) {
            Bukkit.getAsyncScheduler().runDelayed(plugin, ignored -> task.run(), delay, unit);
        }

        private static @Nullable Runnable runAtFixedRateForEntity(Plugin plugin, Entity entity, Runnable task, @Nullable Runnable retired, long delayTicks, long ticks) {
            io.papermc.paper.threadedregions.scheduler.ScheduledTask scheduled = entity.getScheduler().runAtFixedRate(plugin, ignored -> task.run(), retired, delayTicks, ticks);
            return scheduled == null ? null : scheduled::cancel;
        }

        private static Runnable runAtLocationFixedRate(Plugin plugin, Location location, Runnable task, long delayTicks, long ticks) {
            io.papermc.paper.threadedregions.scheduler.ScheduledTask scheduled = Bukkit.getRegionScheduler().runAtFixedRate(plugin, location, ignored -> task.run(), delayTicks, ticks);
            return scheduled::cancel;
        }

        private static Runnable runGlobalFixedRate(Plugin plugin, Runnable task, long delayTicks, long ticks) {
            io.papermc.paper.threadedregions.scheduler.ScheduledTask scheduled = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, ignored -> task.run(), delayTicks, ticks);
            return scheduled::cancel;
        }

        private static Runnable runAsyncFixedRate(Plugin plugin, Runnable task, long delay, long period, TimeUnit unit) {
            io.papermc.paper.threadedregions.scheduler.ScheduledTask scheduled = Bukkit.getAsyncScheduler().runAtFixedRate(plugin, ignored -> task.run(), delay, period, unit);
            return scheduled::cancel;
        }
    }

    private static final class TrackedTask {

        private enum State { PENDING, ACTIVE, CANCELLED, FINISHED }

        private State state = State.PENDING;
        private Runnable cancellation;

        private synchronized boolean isActive() {
            return state == State.ACTIVE;
        }

        private boolean canRun() {
            synchronized (this) {
                return state == State.PENDING || state == State.ACTIVE;
            }
        }

        private boolean install(Runnable cancellation) {
            synchronized (this) {
                if(state == State.PENDING) {
                    this.cancellation = cancellation;
                    state = State.ACTIVE;
                    return true;
                }
            }
            cancellation.run();
            return false;
        }

        private void cancel() {
            Runnable toCancel;
            synchronized (this) {
                if(state == State.CANCELLED || state == State.FINISHED) return;
                state = State.CANCELLED;
                toCancel = cancellation;
                cancellation = null;
            }
            if(toCancel != null) toCancel.run();
        }

        private synchronized boolean retire() {
            if(state == State.CANCELLED || state == State.FINISHED) return false;
            state = State.FINISHED;
            cancellation = null;
            return true;
        }
    }
}
