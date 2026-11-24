package org.songsync.mobile;

final class PlayerDragGestureTest {
    public static void main(String[] args) {
        PlayerDragGesture drag = new PlayerDragGesture(8f);

        drag.begin(100f, 180f, true);
        check(!drag.move(102f, 185f), "A tap still belongs to its original control.");
        check(drag.move(103f, 206f), "A downward swipe on artwork begins a drag.");
        check(drag.offset(219f) == 39f, "Artwork follows the finger.");
        check(!drag.shouldDismiss(219f, 56f), "Short pulls return to the open position.");
        check(drag.shouldDismiss(260f, 56f), "A committed pull closes the player.");
        check(drag.offset(173f) == 0f, "Pulling back never translates the player above its resting position.");
        drag.end();
        check(!drag.move(100f, 270f), "A canceled gesture cannot start again on the same touch.");

        drag.begin(100f, 180f, true);
        check(!drag.move(101f, 161f), "An upward swipe remains a scroll.");
        check(!drag.move(100f, 260f), "Reversing a scroll cannot turn it into a dismiss.");

        drag.begin(100f, 180f, true);
        check(!drag.move(127f, 202f), "A predominantly sideways gesture is left to the child view.");
        check(!drag.move(129f, 255f), "A rejected direction remains rejected.");

        drag.begin(100f, 180f, false);
        check(!drag.move(100f, 320f), "Buttons and already-scrolled content do not initiate a dismiss.");
        check(!drag.shouldDismiss(320f, 56f), "A release alone cannot dismiss the player.");

        drag.begin(100f, 180f, true);
        check(drag.move(102f, 200f), "Fast downward flick begins a drag.");
        check(!drag.shouldDismiss(212f, 350, 56f, 28f), "Short slow drag snaps back.");
        check(drag.shouldDismiss(212f, 140, 56f, 28f), "Fast downward flick dismisses.");
        drag.end();
        System.out.println("Player drag distance, direction, cancellation, and touch eligibility passed.");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
