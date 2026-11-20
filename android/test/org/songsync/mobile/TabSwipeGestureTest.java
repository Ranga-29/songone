package org.songsync.mobile;

final class TabSwipeGestureTest {
    public static void main(String[] args) {
        TabSwipeGesture swipe = new TabSwipeGesture(8f);

        swipe.begin(150, 100);
        check(!swipe.move(145, 102), "Small tap movement stays with the control.");
        check(swipe.finish(145, 102, 55, 54, 28) == 0, "A tap cannot change tabs.");

        swipe.begin(150, 100);
        check(!swipe.move(145, 122), "Vertical scrolling stays with the current page.");
        check(!swipe.move(60, 125), "A vertical scroll cannot turn into a tab swipe.");

        swipe.begin(150, 100);
        check(swipe.move(126, 103), "A left swipe starts over page content.");
        check(swipe.finish(86, 104, 350, 54, 28) == -1, "A slow left swipe moves forward.");

        swipe.begin(100, 100);
        check(swipe.move(118, 102), "A right swipe starts over page content.");
        check(swipe.finish(133, 104, 120, 54, 28) == 1, "A short right flick moves back.");

        swipe.begin(100, 100);
        swipe.move(139, 102);
        check(swipe.finish(117, 104, 130, 54, 28) == 0, "Reversing the drag can cancel a swipe.");
        swipe.begin(100, 100);
        swipe.move(165, 105);
        swipe.cancel();
        check(swipe.finish(180, 105, 150, 54, 28) == 0, "A canceled gesture cannot change tabs.");

        check(TabSwipeGesture.destination(0, 3, -1, false) == 1, "Home swipes left to Library.");
        check(TabSwipeGesture.destination(1, 3, 1, false) == 0, "Library swipes right to Home.");
        check(TabSwipeGesture.destination(1, 3, -1, false) == 2, "Library swipes left to Settings.");
        check(TabSwipeGesture.destination(2, 3, 1, false) == 1, "Settings swipes right to Library.");
        check(TabSwipeGesture.destination(0, 3, 1, false) == 0, "Home is the first tab.");
        check(TabSwipeGesture.destination(2, 3, -1, false) == 2, "Settings is the last tab.");
        check(TabSwipeGesture.destination(0, 3, 1, true) == 1, "RTL mirrors the swipe direction.");
        System.out.println("Tab swipe directions, boundaries, taps, scrolling, and cancellation passed.");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
