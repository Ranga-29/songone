package org.songsync.mobile;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SSLException;

/**
 * Pure retry & exponential backoff policy (up to 5 attempts: 2s, 4s, 8s, 16s, 30s) for downloads.
 */
final class DownloadRetry {
    static final int MAX_ATTEMPTS = 5;
    private static final long[] DELAYS_MS = {2_000L, 4_000L, 8_000L, 16_000L, 30_000L};

    interface Task {
        void run(int attempt) throws IOException;
    }

    interface Listener {
        void onRetryWait(int failedAttempt, int maxAttempts, long delayMs, Throwable error);
    }

    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    static long backoffMs(int failedAttemptOneBased) {
        if (failedAttemptOneBased <= 1) return DELAYS_MS[0];
        int idx = Math.min(DELAYS_MS.length - 1, failedAttemptOneBased - 1);
        return DELAYS_MS[idx];
    }

    static boolean isRetryable(Throwable error) {
        if (error == null) return false;
        if (error instanceof IllegalArgumentException) return false;
        Throwable current = error;
        while (current != null) {
            if (current instanceof UnknownHostException
                || current instanceof SocketTimeoutException
                || current instanceof SocketException
                || current instanceof ConnectException
                || current instanceof SSLException) {
                return true;
            }
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("at least 6 seconds")
                    || lower.contains("longer than 12 minutes")
                    || lower.contains("direct audio file link")
                    || lower.contains("direct https link")
                    || lower.contains("webpage or unsupported file")
                    || lower.contains("no matching video supplied playable audio")
                    || lower.contains("exceeds 48 mb")) {
                    return false;
                }
                if (lower.contains("unable to resolve host")
                    || lower.contains("timed out")
                    || lower.contains("timeout")
                    || lower.contains("connection reset")
                    || lower.contains("connection abort")
                    || lower.contains("network is unreachable")
                    || lower.contains("http 429")
                    || lower.contains("http 500")
                    || lower.contains("http 502")
                    || lower.contains("http 503")
                    || lower.contains("http 504")
                    || lower.contains("built-in downloader failed")
                    || lower.contains("stopped before returning audio")
                    || lower.contains("unexpected response")
                    || lower.contains("eof")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return error instanceof IOException;
    }

    static void runWithRetry(
        int maxAttempts,
        BooleanSupplier active,
        Task task,
        Listener listener
    ) throws IOException {
        runWithRetry(maxAttempts, active, Thread::sleep, task, listener);
    }

    static void runWithRetry(
        int maxAttempts,
        BooleanSupplier active,
        Sleeper sleeper,
        Task task,
        Listener listener
    ) throws IOException {
        int attempts = Math.max(1, maxAttempts);
        IOException lastError = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            if (active != null && !active.getAsBoolean()) return;
            try {
                task.run(attempt);
                return;
            } catch (IOException | RuntimeException error) {
                if (active != null && !active.getAsBoolean()) return;
                IOException wrapped = error instanceof IOException
                    ? (IOException) error : new IOException(error.getMessage(), error);
                lastError = wrapped;
                if (attempt >= attempts || !isRetryable(error)) {
                    throw wrapped;
                }
                long delayMs = backoffMs(attempt);
                if (listener != null) listener.onRetryWait(attempt, attempts, delayMs, error);
                long deadline = System.currentTimeMillis() + delayMs;
                while (System.currentTimeMillis() < deadline) {
                    if (active != null && !active.getAsBoolean()) return;
                    long slice = Math.min(250L, Math.max(1L, deadline - System.currentTimeMillis()));
                    try {
                        sleeper.sleep(slice);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw wrapped;
                    }
                }
            }
        }
        if (lastError != null) throw lastError;
    }

    private DownloadRetry() { }
}
