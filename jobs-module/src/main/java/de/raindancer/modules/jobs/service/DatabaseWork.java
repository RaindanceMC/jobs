package de.raindancer.modules.jobs.service;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Hands database work off the thread that noticed it was due. Inline until {@link #on} says where to, which is what
 * tests of everything else want.
 */
final class DatabaseWork {

    private final Set<Object> running = ConcurrentHashMap.newKeySet();
    private volatile Executor executor = Runnable::run;

    void on(Executor elsewhere) {
        this.executor = elsewhere == null ? Runnable::run : elsewhere;
    }

    /** Runs {@code work}, or drops it when the server is shutting down. */
    void run(Runnable work) {
        try {
            executor.execute(work);
        } catch (RuntimeException refused) {
            // Shutting down: whoever asks again on the next start finds things as they were.
        }
    }

    /** As {@link #run}, unless work under this key is waiting or running already. */
    void once(Object key, Runnable work) {
        if (!running.add(key)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    work.run();
                } finally {
                    running.remove(key);
                }
            });
        } catch (RuntimeException refused) {
            running.remove(key);
        }
    }
}
