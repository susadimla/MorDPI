package tr.mordpi;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;

/** Ortadaki büyük düğme ve arkasındaki mor ışıma. Yalnızca açılıp kapanırken canlanır. */
public final class PowerButton extends View {
    private static final int BASE = 0xFF110B1A, RING = 0xFF3A2660, FOCUS = 0xFFC4A1FF, VIOLET = 0xFF8B3DFF, WHITE = 0xFFFFFFFF;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG),
            lit = new Paint(Paint.ANTI_ALIAS_FLAG), glow = new Paint(Paint.ANTI_ALIAS_FLAG), mark = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ArgbEvaluator mix = new ArgbEvaluator();
    private final RectF arc = new RectF();
    private final float dp;
    private float on, radius;
    private ValueAnimator fade;

    public PowerButton(Context c, AttributeSet a) {
        super(c, a);
        dp = getResources().getDisplayMetrics().density;
        setClickable(true);
        setFocusable(true);
        setDefaultFocusHighlightEnabled(false);
        fill.setColor(BASE);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(2 * dp);
        mark.setStyle(Paint.Style.STROKE);
        mark.setStrokeCap(Paint.Cap.ROUND);
    }

    void setOn(boolean value, boolean animate) {
        float to = value ? 1 : 0;
        if (fade != null) fade.cancel();
        if (!animate) { on = to; invalidate(); return; }
        fade = ValueAnimator.ofFloat(on, to).setDuration(260);
        fade.addUpdateListener(x -> { on = (float) x.getAnimatedValue(); invalidate(); });
        fade.start();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        float cx = w / 2f, cy = h / 2f;
        radius = Math.min(96 * dp, Math.min(w, h) * 0.32f);
        float far = Math.min(w, h) / 2f;
        glow.setShader(new RadialGradient(cx, cy, far, new int[]{0xB08B3DFF, 0x908B3DFF, 0x308B3DFF, 0x008B3DFF},
                new float[]{0, radius / far * 0.9f, radius / far * 1.3f, 1}, Shader.TileMode.CLAMP));
        lit.setShader(new LinearGradient(cx - radius * 0.6f, cy - radius, cx + radius * 0.6f, cy + radius, 0xFFA855F7, 0xFF6D1FE0, Shader.TileMode.CLAMP));
    }

    @Override protected void onDraw(Canvas c) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        if (on > 0) { glow.setAlpha((int) (255 * on)); c.drawCircle(cx, cy, Math.min(getWidth(), getHeight()) / 2f, glow); }
        c.save();
        if (isPressed()) c.scale(0.97f, 0.97f, cx, cy);
        c.drawCircle(cx, cy, radius, fill);
        ring.setColor(isPressed() || isFocused() ? FOCUS : RING);
        if (on < 1 || isFocused()) c.drawCircle(cx, cy, radius - dp, ring);
        if (on > 0) { lit.setAlpha((int) (255 * on)); c.drawCircle(cx, cy, isFocused() ? radius - 5 * dp : radius, lit); }
        mark.setColor((int) mix.evaluate(on, VIOLET, WHITE));
        mark.setStrokeWidth(radius * 0.064f);
        float r = radius * 0.28f;
        arc.set(cx - r, cy - r + r * 0.12f, cx + r, cy + r + r * 0.12f);
        c.drawArc(arc, -53, 286, false, mark);
        c.drawLine(cx, cy - r * 1.15f, cx, cy + r * 0.02f, mark);
        c.restore();
    }

    /** Işıma alanına dokunmak düğmeye basmak sayılmaz. */
    @Override public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN
                && Math.hypot(e.getX() - getWidth() / 2f, e.getY() - getHeight() / 2f) > radius + 8 * dp) return false;
        return super.onTouchEvent(e);
    }

    @Override protected void drawableStateChanged() { super.drawableStateChanged(); invalidate(); }
    @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
}
