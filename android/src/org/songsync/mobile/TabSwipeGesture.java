package org.songsync.mobile;

final class TabSwipeGesture {
    private final float touchSlop;
    private float startX;
    private float startY;
    private boolean deciding;
    private int direction;

    TabSwipeGesture(float touchSlop) {
        this.touchSlop = touchSlop;
    }

    void begin(float x, float y) {
        startX = x;
        startY = y;
        deciding = true;
        direction = 0;
    }

    boolean move(float x, float y) {
        if (deciding) {
            float dx = x - startX;
            float dy = y - startY;
            if (Math.abs(dx) <= touchSlop && Math.abs(dy) <= touchSlop) return false;
            deciding = false;
            if (Math.abs(dx) > touchSlop && Math.abs(dx) >= Math.abs(dy) * 1.25f) {
                direction = dx > 0 ? 1 : -1;
            }
        }
        return direction != 0;
    }

    int finish(float x, float y, long elapsedMs, float distance, float flickDistance) {
        float travel = direction * (x - startX);
        boolean committed = travel >= Math.abs(y - startY) * 1.25f
            && (travel >= distance || (travel >= flickDistance && elapsedMs <= 180));
        int result = committed ? direction : 0;
        cancel();
        return result;
    }

    void cancel() {
        deciding = false;
        direction = 0;
    }

    static int destination(int index, int tabCount, int swipeDirection, boolean rightToLeft) {
        int next = index + (rightToLeft ? swipeDirection : -swipeDirection);
        return Math.max(0, Math.min(tabCount - 1, next));
    }
}
