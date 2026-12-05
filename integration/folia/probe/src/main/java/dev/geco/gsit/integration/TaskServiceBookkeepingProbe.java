package dev.geco.gsit.integration;

import dev.geco.gsit.GSitMain;
import dev.geco.gsit.service.TaskService;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic state-transition checks against the production TaskService registry. */
final class TaskServiceBookkeepingProbe {

    private static final Class<?> SCHEDULER_TYPE = nestedType("RepeatingScheduler");
    private static final Class<?> HANDLE_TYPE = nestedType("RepeatingHandle");
    private static final Method REGISTER = registerMethod();
    private static final Field PLUGIN = pluginField();
    private static final Field TASKS = tasksField();

    private TaskServiceBookkeepingProbe() { }

    static Map<String, Boolean> run(TaskService service) {
        TaskService isolatedService = isolatedService(service);
        return Map.of(
                "retirementBeforeInstall", retirementBeforeInstall(isolatedService),
                "callbackFailureBeforeInstall", callbackFailureBeforeInstall(isolatedService),
                "cancelBeforeInstall", cancelBeforeInstall(isolatedService),
                "concurrentDoubleCancel", concurrentDoubleCancel(isolatedService),
                "cancelRetirementRace", cancelRetirementRace(isolatedService),
                "retirementAfterRuns", retirementAfterRuns(isolatedService),
                "platformCancellation", platformCancellation(isolatedService),
                "rejectedSubmission", rejectedSubmission(isolatedService),
                "throwingSubmission", throwingSubmission(isolatedService));
    }

    private static TaskService isolatedService(TaskService service) {
        try {
            return new TaskService((GSitMain) PLUGIN.get(service));
        } catch (IllegalAccessException exception) {
            throw new IllegalStateException("could not read the production plugin reference", exception);
        }
    }

    private static boolean retirementBeforeInstall(TaskService service) {
        Set<UUID> before = registryIds(service);
        AtomicReference<UUID> registeredId = new AtomicReference<>();
        AtomicInteger retired = new AtomicInteger();
        FakeHandle handle = new FakeHandle();
        UUID result = register(service, () -> { }, retired::incrementAndGet, (task, onRetired) -> {
            registeredId.set(newEntry(before, service));
            onRetired.run();
            return handle.proxy;
        });
        return result == null && retired.get() == 1 && handle.cancelCount.get() == 1
                && absent(service, registeredId.get());
    }

    private static boolean callbackFailureBeforeInstall(TaskService service) {
        Set<UUID> before = registryIds(service);
        AtomicReference<UUID> registeredId = new AtomicReference<>();
        AtomicReference<IllegalStateException> observed = new AtomicReference<>();
        AtomicInteger retired = new AtomicInteger();
        FakeHandle handle = new FakeHandle();
        IllegalStateException failure = new IllegalStateException("controlled callback failure");
        UUID result = register(service, () -> { throw failure; }, retired::incrementAndGet, (task, onRetired) -> {
            registeredId.set(newEntry(before, service));
            try {
                task.run();
            } catch (IllegalStateException thrown) {
                observed.set(thrown);
            }
            return handle.proxy;
        });
        return result == null && observed.get() == failure && retired.get() == 0
                && handle.cancelCount.get() == 1 && absent(service, registeredId.get());
    }

    private static boolean concurrentDoubleCancel(TaskService service) {
        AtomicReference<Runnable> repeating = new AtomicReference<>();
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger retired = new AtomicInteger();
        FakeHandle handle = new FakeHandle();
        UUID id = register(service, runs::incrementAndGet, retired::incrementAndGet, (task, onRetired) -> {
            repeating.set(task);
            return handle.proxy;
        });
        if (id == null || !service.getTasks().contains(id)) return false;

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Runnable cancel = () -> {
            ready.countDown();
            try {
                if (!start.await(2, TimeUnit.SECONDS)) throw new IllegalStateException("cancel barrier timed out");
                service.cancel(id);
            } catch (Throwable thrown) {
                failure.compareAndSet(null, thrown);
            }
        };
        Thread first = new Thread(cancel, "TaskService cancel probe 1");
        Thread second = new Thread(cancel, "TaskService cancel probe 2");
        first.start();
        second.start();
        try {
            boolean readyInTime = ready.await(2, TimeUnit.SECONDS);
            start.countDown();
            first.join(2_000);
            second.join(2_000);
            if (!readyInTime || first.isAlive() || second.isAlive()) return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        service.cancel(id);
        service.cancel(id);
        service.cancel(null);
        repeating.get().run();
        return failure.get() == null && handle.cancelCount.get() == 1
                && runs.get() == 0 && retired.get() == 0 && absent(service, id);
    }

    private static boolean cancelBeforeInstall(TaskService service) {
        Set<UUID> before = registryIds(service);
        AtomicReference<UUID> registeredId = new AtomicReference<>();
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger retired = new AtomicInteger();
        FakeHandle handle = new FakeHandle();
        UUID result = register(service, runs::incrementAndGet, retired::incrementAndGet, (task, onRetired) -> {
            UUID id = newEntry(before, service);
            registeredId.set(id);
            service.cancel(id);
            return handle.proxy;
        });
        return result == null && runs.get() == 0 && retired.get() == 0
                && handle.cancelCount.get() == 1 && absent(service, registeredId.get());
    }

    private static boolean retirementAfterRuns(TaskService service) {
        AtomicReference<Runnable> repeating = new AtomicReference<>();
        AtomicReference<Runnable> onRetired = new AtomicReference<>();
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger retired = new AtomicInteger();
        FakeHandle handle = new FakeHandle();
        UUID id = register(service, runs::incrementAndGet, retired::incrementAndGet, (task, retirement) -> {
            repeating.set(task);
            onRetired.set(retirement);
            return handle.proxy;
        });
        if (id == null) return false;
        repeating.get().run();
        repeating.get().run();
        onRetired.get().run();
        onRetired.get().run();
        repeating.get().run();
        service.cancel(id);
        return runs.get() == 2 && retired.get() == 1 && handle.cancelCount.get() == 0
                && absent(service, id);
    }

    private static boolean cancelRetirementRace(TaskService service) {
        AtomicReference<Runnable> repeating = new AtomicReference<>();
        AtomicReference<Runnable> onRetired = new AtomicReference<>();
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger retired = new AtomicInteger();
        FakeHandle handle = new FakeHandle();
        UUID id = register(service, runs::incrementAndGet, retired::incrementAndGet, (task, retirement) -> {
            repeating.set(task);
            onRetired.set(retirement);
            return handle.proxy;
        });
        if (id == null) return false;
        repeating.get().run();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread cancel = new Thread(() -> raceAction(ready, start, failure, () -> service.cancel(id)),
                "TaskService retirement race cancel");
        Thread retirement = new Thread(() -> raceAction(ready, start, failure, () -> onRetired.get().run()),
                "TaskService retirement race callback");
        cancel.start();
        retirement.start();
        try {
            boolean readyInTime = ready.await(2, TimeUnit.SECONDS);
            start.countDown();
            cancel.join(2_000);
            retirement.join(2_000);
            if (!readyInTime || cancel.isAlive() || retirement.isAlive()) return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        repeating.get().run();
        service.cancel(id);
        return failure.get() == null && runs.get() == 1 && retired.get() <= 1
                && retired.get() + handle.cancelCount.get() == 1 && absent(service, id);
    }

    private static void raceAction(CountDownLatch ready, CountDownLatch start,
                                   AtomicReference<Throwable> failure, Runnable action) {
        ready.countDown();
        try {
            if (!start.await(2, TimeUnit.SECONDS)) throw new IllegalStateException("race barrier timed out");
            action.run();
        } catch (Throwable thrown) {
            failure.compareAndSet(null, thrown);
        }
    }

    private static boolean platformCancellation(TaskService service) {
        AtomicInteger retired = new AtomicInteger();
        FakeHandle handle = new FakeHandle();
        UUID id = register(service, () -> { }, retired::incrementAndGet, (task, onRetired) -> handle.proxy);
        if (id == null || !service.getTasks().contains(id)) return false;
        handle.terminal.set(true);
        service.getTasks();
        service.cancel(id);
        return retired.get() == 0 && handle.cancelCount.get() == 0 && absent(service, id);
    }

    private static boolean rejectedSubmission(TaskService service) {
        Set<UUID> before = registryIds(service);
        AtomicReference<UUID> registeredId = new AtomicReference<>();
        AtomicInteger callbacks = new AtomicInteger();
        UUID result = register(service, callbacks::incrementAndGet, callbacks::incrementAndGet, (task, onRetired) -> {
            registeredId.set(newEntry(before, service));
            return null;
        });
        return result == null && callbacks.get() == 0 && absent(service, registeredId.get());
    }

    private static boolean throwingSubmission(TaskService service) {
        Set<UUID> before = registryIds(service);
        AtomicReference<UUID> registeredId = new AtomicReference<>();
        IllegalStateException failure = new IllegalStateException("controlled submission failure");
        try {
            register(service, () -> { }, null, (task, onRetired) -> {
                registeredId.set(newEntry(before, service));
                throw failure;
            });
            return false;
        } catch (IllegalStateException thrown) {
            return thrown == failure && absent(service, registeredId.get());
        }
    }

    private static UUID register(TaskService service, Runnable runnable, Runnable retired, ScheduleAction action) {
        Object scheduler = Proxy.newProxyInstance(TaskService.class.getClassLoader(), new Class<?>[]{SCHEDULER_TYPE},
                (proxy, method, args) -> {
                    if (method.getName().equals("schedule")) return action.schedule((Runnable) args[0], (Runnable) args[1]);
                    return objectMethod(proxy, method, args);
                });
        try {
            return (UUID) REGISTER.invoke(service, runnable, retired, scheduler);
        } catch (InvocationTargetException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) throw runtimeException;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException(cause);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("could not invoke production task registration", exception);
        }
    }

    private static UUID newEntry(Set<UUID> before, TaskService service) {
        Set<UUID> added = registryIds(service);
        added.removeAll(before);
        if (added.size() != 1) throw new IllegalStateException("expected one pending registration, found " + added.size());
        return added.iterator().next();
    }

    private static boolean absent(TaskService service, UUID id) {
        return id != null && !registryIds(service).contains(id);
    }

    @SuppressWarnings("unchecked")
    private static Set<UUID> registryIds(TaskService service) {
        try {
            return new HashSet<>(((Map<UUID, ?>) TASKS.get(service)).keySet());
        } catch (IllegalAccessException exception) {
            throw new IllegalStateException("could not inspect production task registry", exception);
        }
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        return switch (method.getName()) {
            case "toString" -> "TaskService bookkeeping probe proxy";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> throw new UnsupportedOperationException(method.getName());
        };
    }

    private static Class<?> nestedType(String name) {
        try {
            return Class.forName(TaskService.class.getName() + "$" + name);
        } catch (ClassNotFoundException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Method registerMethod() {
        try {
            Method method = TaskService.class.getDeclaredMethod("registerRepeating", Runnable.class,
                    Runnable.class, SCHEDULER_TYPE);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Field tasksField() {
        try {
            Field field = TaskService.class.getDeclaredField("tasks");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static Field pluginField() {
        try {
            Field field = TaskService.class.getDeclaredField("gSitMain");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    @FunctionalInterface
    private interface ScheduleAction {
        Object schedule(Runnable task, Runnable retired);
    }

    private static final class FakeHandle {
        private final AtomicBoolean terminal = new AtomicBoolean();
        private final AtomicInteger cancelCount = new AtomicInteger();
        private final Object proxy = Proxy.newProxyInstance(TaskService.class.getClassLoader(), new Class<?>[]{HANDLE_TYPE},
                (instance, method, args) -> switch (method.getName()) {
                    case "cancel" -> {
                        cancelCount.incrementAndGet();
                        terminal.set(true);
                        yield null;
                    }
                    case "isTerminal" -> terminal.get();
                    default -> objectMethod(instance, method, args);
                });
    }
}
