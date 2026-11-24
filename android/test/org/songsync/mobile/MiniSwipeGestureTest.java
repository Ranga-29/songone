package org.songsync.mobile;

public final class MiniSwipeGestureTest {
    public static void main(String[] args) {
        MiniSwipeGesture swipe = new MiniSwipeGesture(12f);

        // Tap within slop does not start dragging.
        swipe.begin(100f, 50f);
        assertTrue(!swipe.move(108f, 54f), "tap stays clickable");
        assertTrue(!swipe.isDragging(), "tap does not drag");
        assertTrue(!swipe.shouldDismiss(108f, 80, 96f, 44f), "tap does not dismiss");
        swipe.end();

        // Vertical downward drag yields rather than dismissing or expanding.
        swipe.begin(100f, 50f);
        assertTrue(!swipe.move(104f, 80f), "downward vertical movement is ignored");
        assertTrue(!swipe.move(160f, 80f), "cancelled gesture does not resume");
        swipe.end();

        // Upward swipe expands to Now Playing.
        swipe.begin(200f, 100f);
        assertTrue(swipe.move(202f, 75f), "upward swipe begins expansion");
        assertTrue(swipe.isExpanding(), "expanding flag active");
        assertTrue(!swipe.isDragging(), "expanding does not trigger horizontal dismiss");
        assertTrue(swipe.expandOffset(40f) == -60f, "upward offset is negative");
        assertTrue(swipe.shouldExpand(40f, 180, 48f, 24f), "upward swipe expands");
        assertTrue(!swipe.shouldExpand(90f, 350, 48f, 24f), "short slow upward pull snaps back");
        swipe.end();

        // Short horizontal drag snaps back.
        swipe.begin(200f, 50f);
        assertTrue(swipe.move(225f, 54f), "horizontal drag begins");
        assertTrue(swipe.offset(240f) == 40f, "rightward offset preserved");
        assertTrue(!swipe.shouldDismiss(240f, 350, 96f, 44f), "short slow drag snaps back");
        swipe.end();

        // Long left or right drag dismisses.
        swipe.begin(200f, 50f);
        assertTrue(swipe.move(175f, 52f), "leftward drag begins");
        assertTrue(swipe.offset(80f) == -120f, "leftward offset negative");
        assertTrue(swipe.shouldDismiss(80f, 350, 96f, 44f), "long leftward drag dismisses");
        swipe.end();

        // Fast horizontal flick dismisses.
        swipe.begin(200f, 50f);
        assertTrue(swipe.move(220f, 51f), "rightward flick begins");
        assertTrue(swipe.shouldDismiss(256f, 140, 96f, 44f), "fast flick dismisses");
        swipe.end();

        System.out.println("MiniSwipeGesture horizontal swipe, flick, and cancellation verified.");
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
