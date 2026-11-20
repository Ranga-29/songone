package org.songsync.mobile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class SongSearchRequestsTest {
    public static void main(String[] args) throws Exception {
        BlockingQueue<Runnable> ui = new LinkedBlockingQueue<>();
        BlockingQueue<String> calls = new LinkedBlockingQueue<>();
        CountDownLatch releaseSlow = new CountDownLatch(1);
        List<String> events = new ArrayList<>();
        SongSearchRequests search = new SongSearchRequests(ui::add, query -> {
            calls.add(query);
            if (query.equals("slow")) {
                // A slow connection can finish even after its worker was interrupted.
                boolean wait = true;
                while (wait) {
                    try { wait = !releaseSlow.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException ignored) { }
                }
            }
            if (query.equals("offline")) throw new IOException();
            return Collections.singletonList(new OnlineService.SearchResult(
                new OnlineService.Track(query, "Artist", "", null), "", 0));
        }, new SongSearchRequests.Listener() {
            public void loading() { events.add("loading"); }
            public void failed() { events.add("failed"); }
            public void found(List<OnlineService.SearchResult> songs) { events.add(songs.get(0).track.title); }
        });
        try {
            search.search("s", false);
            search.search("sl", false);
            search.search("slow", true);
            expect("slow", calls.poll(3, TimeUnit.SECONDS));
            search.search("new", false);
            search.search("new", true);
            search.search(" new ", true);
            expect("new", calls.poll(3, TimeUnit.SECONDS));
            drain(ui, 3);
            releaseSlow.countDown();
            drain(ui, 1);
            expect("[loading, new]", events.toString());
            if (!calls.isEmpty()) throw new AssertionError("Duplicate network call");

            search.search("offline", true);
            drain(ui, 2);
            expect("failed", events.get(events.size() - 1));
            search.search("offline", true);
            drain(ui, 2);
            expect("offline", calls.poll());
            expect("offline", calls.poll());

            int beforeClose = events.size();
            search.search("a", true);
            expect("a", calls.poll(3, TimeUnit.SECONDS));
            search.reset();
            drain(ui, 2);
            if (events.size() != beforeClose) throw new AssertionError("Dismissed search received an update");

            search.search("de", false);
            search.search("debounced", false);
            expect("debounced", calls.poll(3, TimeUnit.SECONDS));
            drain(ui, 2);
            expect("debounced", events.get(events.size() - 1));
            System.out.println("Song search debounce, keyboard submit, retry and cancellation verified.");
        } finally {
            releaseSlow.countDown();
            search.destroy();
        }
    }

    private static void drain(BlockingQueue<Runnable> ui, int count) throws InterruptedException {
        for (int i = 0; i < count; i++) {
            Runnable callback = ui.poll(3, TimeUnit.SECONDS);
            if (callback == null) throw new AssertionError("Missing callback");
            callback.run();
        }
    }

    private static void expect(String expected, String actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
