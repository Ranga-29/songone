package org.songsync.mobile;

final class PlayerDragGesture {
    private final float slop;
    private float startX;
    private float startY;
    private boolean eligible;
    private boolean dragging;

    PlayerDragGesture(float slop) {
        this.slop = slop;
    }

    void begin(float x, float y, boolean eligible) {
        startX = x;
        startY = y;
        this.eligible = eligible;
        dragging = false;
    }

    boolean move(float x, float y) {
        if (!eligible || dragging) return dragging;
        float horizontal = Math.abs(x - startX);
        float vertical = y - startY;
        if (horizontal <= slop && Math.abs(vertical) <= slop) return false;
        dragging = vertical > slop && vertical >= horizontal * 1.2f;
        eligible = dragging;
        return dragging;
    }

    boolean isDragging() {
        return dragging;
    }

    float offset(float y) {
        return Math.max(0f, y - startY);
    }

    boolean shouldDismiss(float y, float distance) {
        return dragging && offset(y) >= distance;
    }

    boolean shouldDismiss(float y, long elapsedMs, float distance, float flickDistance) {
        if (!dragging) return false;
        float travel = offset(y);
        return travel >= distance || (travel >= flickDistance && elapsedMs <= 210);
    }

    void end() {
        eligible = false;
        dragging = false;
    }
}
