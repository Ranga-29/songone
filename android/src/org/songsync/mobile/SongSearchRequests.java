package org.songsync.mobile;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Public operations and listener calls belong to the UI thread. Only lookup runs on workers. */
final class SongSearchRequests {
    interface Lookup {
        List<OnlineService.SearchResult> find(String query) throws IOException;
    }

    interface Listener {
        void loading();
        void found(List<OnlineService.SearchResult> songs);
        void failed();
    }

    private final ScheduledThreadPoolExecutor workers = new ScheduledThreadPoolExecutor(2);
    private final Consumer<Runnable> post;
    private final Lookup lookup;
    private final Listener listener;
    private ScheduledFuture<?> pending;
    private String current = "";
    private long generation;

    SongSearchRequests(Consumer<Runnable> post, Lookup lookup, Listener listener) {
        this.post = post;
        this.lookup = lookup;
        this.listener = listener;
        workers.setRemoveOnCancelPolicy(true);
    }

    void search(String text, boolean submit) {
        String query = text.trim();
        if (query.equals(current)) {
            if (!submit || pending == null || pending.getDelay(TimeUnit.MILLISECONDS) <= 0) return;
        }
        reset();
        if (query.isEmpty() || (!submit && query.codePointCount(0, query.length()) < 2)) return;
        current = query;
        long request = generation;
        pending = workers.schedule(() -> {
            deliver(request, listener::loading);
            try {
                List<OnlineService.SearchResult> songs = lookup.find(query);
                deliver(request, () -> listener.found(songs));
            } catch (IOException | RuntimeException error) {
                deliver(request, () -> {
                    current = "";
                    listener.failed();
                });
            }
        }, submit ? 0 : 450, TimeUnit.MILLISECONDS);
    }

    private void deliver(long request, Runnable callback) {
        post.accept(() -> {
            if (request == generation) callback.run();
        });
    }

    void reset() {
        generation++;
        current = "";
        if (pending != null) pending.cancel(true);
        pending = null;
    }

    void destroy() {
        reset();
        workers.shutdownNow();
    }
}
