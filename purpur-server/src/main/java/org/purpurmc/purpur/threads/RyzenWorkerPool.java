package org.purpurmc.purpur.threads;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * RyzenWorkerPool — Multi-core Parallel Task Dispatcher
 * Exploits multi-threaded CPU architectures (AMD Ryzen 9 / 16-32 threads)
 * to offload world compute, Slimefun energy calculations, and async entity lookups.
 * Author: Jack (JackStar6677-1) - Star Systems & DrakesCraft Labs
 */
public final class RyzenWorkerPool {
    private static final Logger LOGGER = Logger.getLogger("RyzenWorkerPool");
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(1);
    private static volatile int configuredMaxThreads;
    private static volatile int effectiveParallelism = computeParallelism(Runtime.getRuntime().availableProcessors(), 0);
    private static volatile ForkJoinPool pool;

    private RyzenWorkerPool() {}

    public static void configureMaxThreads(int maxThreads) {
        configuredMaxThreads = maxThreads;
        if (pool == null) {
            effectiveParallelism = computeParallelism(Runtime.getRuntime().availableProcessors(), maxThreads);
        }
    }

    public static int computeParallelism(int availableProcessors, int configuredMax) {
        int cpus = Math.max(1, availableProcessors);
        if (configuredMax > 0) {
            return Math.max(1, Math.min(configuredMax, cpus));
        }
        String prop = System.getProperty("drakes.worker.threads");
        if (prop != null && !prop.isBlank()) {
            try {
                int parsed = Integer.parseInt(prop.trim());
                if (parsed > 0) return Math.max(1, Math.min(parsed, cpus));
            } catch (NumberFormatException ignored) {
            }
        }
        if (cpus <= 4) return Math.min(2, cpus);
        if (cpus <= 8) return Math.max(2, cpus / 2);
        return Math.min(8, cpus - 2);
    }

    public static ForkJoinPool getPool() {
        ForkJoinPool p = pool;
        if (p != null) return p;
        synchronized (RyzenWorkerPool.class) {
            if (pool == null) {
                int par = computeParallelism(Runtime.getRuntime().availableProcessors(), configuredMaxThreads);
                effectiveParallelism = par;
                int prio = Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1);
                pool = new ForkJoinPool(
                    par,
                    fj -> {
                        ForkJoinWorkerThread worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(fj);
                        worker.setName("Drakes-RyzenWorker-" + THREAD_COUNTER.getAndIncrement());
                        worker.setPriority(prio);
                        worker.setDaemon(true);
                        return worker;
                    },
                    (thread, throwable) -> LOGGER.severe("[RyzenWorker] Error no capturado en " + thread.getName() + ": " + throwable.getMessage()),
                    true
                );
            }
            return pool;
        }
    }

    public static int getParallelism() {
        return effectiveParallelism;
    }

    public static java.util.concurrent.CompletableFuture<Void> runAsync(Runnable task) {
        return java.util.concurrent.CompletableFuture.runAsync(task, getPool());
    }

    public static <T> java.util.concurrent.CompletableFuture<T> supplyAsync(java.util.function.Supplier<T> supplier) {
        return java.util.concurrent.CompletableFuture.supplyAsync(supplier, getPool());
    }
}
