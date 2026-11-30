package org.songsync.mobile;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class DownloadRetryTest {
    public static void main(String[] args) throws Exception {
        check(DownloadRetry.backoffMs(1) == 2_000L, "attempt 1 backoff = 2s");
        check(DownloadRetry.backoffMs(2) == 4_000L, "attempt 2 backoff = 4s");
        check(DownloadRetry.backoffMs(3) == 8_000L, "attempt 3 backoff = 8s");
        check(DownloadRetry.backoffMs(4) == 16_000L, "attempt 4 backoff = 16s");
        check(DownloadRetry.backoffMs(5) == 30_000L, "attempt 5 backoff capped at 30s");

        check(DownloadRetry.isRetryable(new SocketTimeoutException("timed out")), "SocketTimeout is retryable");
        check(!DownloadRetry.isRetryable(new IllegalArgumentException("bad url")), "IllegalArgumentException non-retryable");
        check(!DownloadRetry.isRetryable(new IOException("The audio file exceeds 48 MB.")), "Size limit non-retryable");
        check(!DownloadRetry.isRetryable(
            new IOException("No matching video supplied playable audio (timed out at verify:AVPEP_KSldA).")),
            "Exhausted multi-source downloader error must not loop outer retries");

        // Succeeds on 3rd attempt cleanly.
        final int[] calls = {0};
        final List<Long> waits = new ArrayList<>();
        DownloadRetry.runWithRetry(
            5,
            () -> true,
            ms -> { /* no-op fast sleep */ },
            attempt -> {
                calls[0]++;
                if (attempt < 3) throw new SocketTimeoutException("transient timeout");
            },
            (failedAttempt, maxAttempts, delayMs, err) -> waits.add(delayMs)
        );
        check(calls[0] == 3, "Expected 3 attempts before success, got " + calls[0]);
        check(waits.size() == 2 && waits.get(0) == 2_000L && waits.get(1) == 4_000L,
            "Expected 2s then 4s backoff waits");

        calls[0] = 0;
        waits.clear();
        DownloadRetry.runWithRetry(5, () -> true, ms -> {
            throw new AssertionError("A recoverable fetch should retry immediately");
        }, attempt -> {
            calls[0]++;
            if (attempt == 1) throw new DownloadRetry.RecoverableFetchError("source timed out");
        }, (attempt, max, delay, error) -> waits.add(delay));
        check(calls[0] == 2 && waits.size() == 1 && waits.get(0) == 0L,
            "A fresh connection recovered the first fetch failure");
        calls[0] = 0;
        try {
            DownloadRetry.runWithRetry(5, () -> true, attempt -> {
                calls[0]++;
                throw new DownloadRetry.RecoverableFetchError("source timed out");
            }, null);
            throw new AssertionError("Expected failure after the recovery attempt");
        } catch (DownloadRetry.RecoverableFetchError expected) {
            check(calls[0] == 2, "A failed recovery must not restart the downloader again");
        }

        // Cancels cleanly without throwing when active becomes false.
        final AtomicBoolean active = new AtomicBoolean(true);
        calls[0] = 0;
        DownloadRetry.runWithRetry(
            5,
            active::get,
            ms -> active.set(false),
            attempt -> {
                calls[0]++;
                throw new SocketTimeoutException("transient");
            },
            null
        );
        check(calls[0] == 1, "Cancellation mid-backoff stops further attempts");

        // Stops immediately on non-retryable error.
        calls[0] = 0;
        boolean threwNonRetryable = false;
        try {
            DownloadRetry.runWithRetry(
                5,
                () -> true,
                ms -> { },
                attempt -> {
                    calls[0]++;
                    throw new IOException("The audio file exceeds 48 MB.");
                },
                null
            );
        } catch (IOException expected) {
            threwNonRetryable = true;
        }
        check(threwNonRetryable && calls[0] == 1, "Non-retryable failure aborts immediately");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
