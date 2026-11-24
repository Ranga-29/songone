package org.songsync.mobile;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.Layout;
import android.text.TextPaint;
import android.view.Gravity;
import android.widget.TextView;
import java.util.ArrayList;

/** Draws through the shaped text layout, so a wipe never splits or reshapes a Tamil character. */
final class LyricSweepView extends TextView {
    private final Path sung = new Path();
    private final Path part = new Path();
    private static final class Portion {
        final Path mask = new Path();
        final RectF bounds = new RectF();
        int units;
        boolean rtl;
    }
    private final ArrayList<Portion> parts = new ArrayList<>();
    private LyricCue.Segment drawnWord;
    private Layout drawnLayout;
    private final Matrix shaderOffset = new Matrix();
    private final float feather;
    private final Shader forward, backward;
    private LyricCue cue;
    private int positionMs;
    private float speed;
    private long sampledAt;

    LyricSweepView(Context context) {
        super(context);
        setTextSize(30);
        setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        setLetterSpacing(-0.015f);
        setTextColor(Color.WHITE);
        setGravity(Gravity.TOP | Gravity.START);
        setLineSpacing(0, 1.15f);
        feather = 6 * getResources().getDisplayMetrics().density;
        forward = new LinearGradient(-feather, 0, feather, 0, Color.WHITE, 0x00ffffff, Shader.TileMode.CLAMP);
        backward = new LinearGradient(-feather, 0, feather, 0, 0x00ffffff, Color.WHITE, Shader.TileMode.CLAMP);
    }

    void follow(LyricCue next, int position, float playbackSpeed) {
        if (cue != next) {
            cue = next;
            setTextColor(next == null ? Color.WHITE : 0x62ffffff);
        }
        positionMs = position;
        speed = playbackSpeed;
        sampledAt = SystemClock.uptimeMillis();
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Layout layout = getLayout();
        if (cue == null || layout == null || !cue.text.contentEquals(getText())) return;
        boolean motion = ValueAnimator.areAnimatorsEnabled();
        long elapsed = Math.min(110, SystemClock.uptimeMillis() - sampledAt);
        double clock = positionMs + (motion ? elapsed * speed : 0);
        LyricCue.Segment word = cue.at(clock);
        if (word == null) return;
        if (drawnWord != word || drawnLayout != layout) prepareWord(layout, word);
        float fraction = motion ? word.fraction(clock) : clock >= word.startMs ? 1f : 0f;
        TextPaint paint = layout.getPaint();
        int oldColor = paint.getColor();
        Shader oldShader = paint.getShader();
        int outer = canvas.save();
        canvas.translate(getCompoundPaddingLeft(), getExtendedPaddingTop());
        paint.setColor(Color.WHITE);
        paint.setShadowLayer(feather * 1.3f, 0f, 0f, 0x55ffffff);
        if (word.first > 0) {
            int save = canvas.save();
            canvas.clipPath(sung);
            layout.draw(canvas);
            canvas.restoreToCount(save);
        }
        if (fraction > 0) drawWord(canvas, layout, word, fraction);
        canvas.restoreToCount(outer);
        paint.clearShadowLayer();
        paint.setShader(oldShader);
        paint.setColor(oldColor);
        if (motion && speed > 0 && fraction < 1 && clock >= word.startMs && elapsed < 110 && isShown()) postInvalidateOnAnimation();
    }

    private void prepareWord(Layout layout, LyricCue.Segment word) {
        drawnWord = word;
        drawnLayout = layout;
        sung.reset();
        if (word.first > 0) layout.getSelectionPath(0, word.first, sung);
        parts.clear();
        int firstLine = layout.getLineForOffset(word.first);
        int lastLine = layout.getLineForOffset(word.limit - 1);
        for (int line = firstLine; line <= lastLine; line++) {
            int from = Math.max(word.first, layout.getLineStart(line));
            int to = Math.min(word.limit, layout.getLineEnd(line));
            if (from >= to) continue;
            Portion piece = new Portion();
            piece.units = to - from;
            piece.rtl = layout.isRtlCharAt(from);
            part.reset();
            layout.getSelectionPath(from, to, part);
            piece.mask.addRect(layout.getLineLeft(line), layout.getLineTop(line),
                layout.getLineRight(line), layout.getLineBottom(line), Path.Direction.CW);
            piece.mask.op(part, Path.Op.INTERSECT);
            piece.mask.computeBounds(piece.bounds, true);
            parts.add(piece);
        }
    }

    private void drawWord(Canvas canvas, Layout layout, LyricCue.Segment word, float fraction) {
        float remaining = fraction * (word.limit - word.first);
        for (Portion piece : parts) {
            if (remaining <= 0) break;
            float fill = Math.min(1, remaining / piece.units);
            remaining -= piece.units;
            if (piece.bounds.isEmpty()) continue;
            int save = canvas.save();
            canvas.clipPath(piece.mask);
            if (fill < 1f) {
                float distance = (piece.bounds.width() + 2 * feather) * fill - feather;
                float edge = piece.rtl ? piece.bounds.right - distance : piece.bounds.left + distance;
                Shader shader = piece.rtl ? backward : forward;
                shaderOffset.setTranslate(edge, 0);
                shader.setLocalMatrix(shaderOffset);
                layout.getPaint().setShader(shader);
            }
            layout.draw(canvas);
            layout.getPaint().setShader(null);
            canvas.restoreToCount(save);
        }
    }
}
