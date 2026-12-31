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
    /** workers.max-threads: 0 = max(4, nucleos - 2) a prioridad normal; -1 = automatico conservador; >0 = tope fijo. */
    private static volatile int maxThreads;
    private static volatile ForkJoinPool pool;

    private RyzenWorkerPool() {}

    /** Solo tiene efecto antes del primer uso del pool. */
    public static void configureMaxThreads(int configured) {
        maxThreads = configured;
    }

    /** Tope fijo si {@code configuredMax > 0}; si no, reparto conservador que deja nucleos al hilo principal y a Netty. */
    public static int computeParallelism(int cpus, int configuredMax) {
        if (configuredMax > 0) return Math.min(configuredMax, cpus);
        if (cpus <= 4) return Math.min(2, cpus);
        return cpus <= 8 ? cpus / 2 : Math.min(8, cpus - 2);
    }

    public static ForkJoinPool getPool() {
        ForkJoinPool p = pool;
        if (p != null) return p;
        synchronized (RyzenWorkerPool.class) {
            if (pool == null) {
                int priority = maxThreads == 0 ? Thread.NORM_PRIORITY : Thread.NORM_PRIORITY - 1;
                pool = new ForkJoinPool(
                    getParallelism(),
                    fj -> {
                        ForkJoinWorkerThread worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(fj);
                        worker.setName("Drakes-RyzenWorker-" + THREAD_COUNTER.getAndIncrement());
                        worker.setPriority(priority);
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
        ForkJoinPool p = pool;
        if (p != null) return p.getParallelism();
        int cpus = Runtime.getRuntime().availableProcessors();
        return maxThreads == 0 ? Math.max(4, cpus - 2) : computeParallelism(cpus, maxThreads);
    }

    public static java.util.concurrent.CompletableFuture<Void> runAsync(Runnable task) {
        return java.util.concurrent.CompletableFuture.runAsync(task, getPool());
    }

    public static <T> java.util.concurrent.CompletableFuture<T> supplyAsync(java.util.function.Supplier<T> supplier) {
        return java.util.concurrent.CompletableFuture.supplyAsync(supplier, getPool());
    }
}
