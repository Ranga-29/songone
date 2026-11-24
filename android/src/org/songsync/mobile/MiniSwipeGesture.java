package org.songsync.mobile;

final class MiniSwipeGesture {
    private final float slop;
    private float startX;
    private float startY;
    private boolean eligible;
    private boolean dragging;
    private boolean expanding;

    MiniSwipeGesture(float slop) {
        this.slop = slop;
    }

    void begin(float x, float y) {
        startX = x;
        startY = y;
        eligible = true;
        dragging = false;
        expanding = false;
    }

    boolean move(float x, float y) {
        if (!eligible) return dragging || expanding;
        if (dragging || expanding) return true;
        float horizontal = Math.abs(x - startX);
        float dy = y - startY;
        float vertical = Math.abs(dy);
        if (horizontal <= slop && vertical <= slop) return false;
        if (horizontal > slop && horizontal >= vertical * 1.2f) {
            dragging = true;
            return true;
        }
        if (dy < -slop && -dy >= horizontal * 1.2f) {
            expanding = true;
            return true;
        }
        eligible = false;
        return false;
    }

    boolean isDragging() {
        return dragging;
    }

    boolean isExpanding() {
        return expanding;
    }

    float offset(float x) {
        return x - startX;
    }

    float expandOffset(float y) {
        return Math.min(0f, y - startY);
    }

    boolean shouldDismiss(float x, long elapsedMs, float distance, float flickDistance) {
        if (!dragging) return false;
        float travel = Math.abs(offset(x));
        return travel >= distance || (travel >= flickDistance && elapsedMs <= 220);
    }

    boolean shouldExpand(float y, long elapsedMs, float distance, float flickDistance) {
        if (!expanding) return false;
        float travel = -expandOffset(y);
        return travel >= distance || (travel >= flickDistance && elapsedMs <= 220);
    }

    void end() {
        eligible = false;
        dragging = false;
        expanding = false;
    }
}
