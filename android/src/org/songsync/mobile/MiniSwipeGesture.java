package org.songsync.mobile;

final class MiniSwipeGesture {
    private final float slop;
    private float startX;
    private float startY;
    private boolean eligible;
    private boolean dragging;

    MiniSwipeGesture(float slop) {
        this.slop = slop;
    }

    void begin(float x, float y) {
        startX = x;
        startY = y;
        eligible = true;
        dragging = false;
    }

    boolean move(float x, float y) {
        if (!eligible || dragging) return dragging;
        float horizontal = Math.abs(x - startX);
        float vertical = Math.abs(y - startY);
        if (horizontal <= slop && vertical <= slop) return false;
        dragging = horizontal > slop && horizontal >= vertical * 1.2f;
        eligible = dragging;
        return dragging;
    }

    boolean isDragging() {
        return dragging;
    }

    float offset(float x) {
        return x - startX;
    }

    boolean shouldDismiss(float x, long elapsedMs, float distance, float flickDistance) {
        if (!dragging) return false;
        float travel = Math.abs(offset(x));
        return travel >= distance || (travel >= flickDistance && elapsedMs <= 220);
    }

    void end() {
        eligible = false;
        dragging = false;
    }
}
