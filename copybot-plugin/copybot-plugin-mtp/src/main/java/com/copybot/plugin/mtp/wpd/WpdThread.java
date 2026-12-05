package com.copybot.plugin.mtp.wpd;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/**
 * The platform thread every WPD call of a device runs on (spec mtp-input §6.2): the engine's virtual threads cannot
 * hold a COM apartment, and MTP serves one transaction at a time anyway. The thread joins the multithreaded
 * apartment once; callers hand it a task and wait for its result.
 */
final class WpdThread implements AutoCloseable {

    /** A call made on the thread. */
    @FunctionalInterface
    interface Task<T> {
        T run() throws IOException;
    }

    private final ExecutorService executor;

    WpdThread(String name) {
        executor = Executors.newSingleThreadExecutor(work -> Thread.ofPlatform().daemon().name(name).unstarted(() -> {
            try {
                Com.initializeThread();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            work.run();
        }));
    }

    /**
     * Runs the task on the thread and gives its result.
     *
     * @throws InterruptedIOException the caller was interrupted while waiting (the task still ends on the thread)
     * @throws IOException            the task's, or the thread is closed
     */
    <T> T call(Task<T> task) throws IOException {
        Future<T> future;
        try {
            future = executor.submit(task::run);
        } catch (RejectedExecutionException e) {
            throw new IOException("device closed", e);
        }
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while waiting for the device");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IOException(cause);
        }
    }

    /** Ends the thread once the tasks handed to it are done. */
    @Override
    public void close() {
        executor.shutdown();
    }
}
