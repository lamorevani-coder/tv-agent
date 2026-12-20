package org.tvagent.modules.home;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

import java.util.Random;

/** Transparent layer over the still artwork. Positions use elapsed time in a
 * 960x540 space, never a fixed number of pixels per callback. */
final class Snowfall extends View {
    static final int LIGHT = 0, HEAVY = 1, STILL = 2, DUSK = 3;
    private static final int FRAME_MS = 40;
    private static final float TAU = (float)(Math.PI * 2);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Flake[] flakes = new Flake[232];
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean running, resumed, shown, focused;
    private int mode = STILL;
    private boolean lake;
    private float gust, velocity;
    private long previousMs, elapsedMs;

    static final class Flake {
        final float x, y, speed, size, phase, sweep, frequency;
        final int alpha;
        Flake(Random r, int index) {
            // Distant powder is denser and slower than the nearby flakes.
            int layer = index % 10;
            float depth = layer < 6 ? .18f : layer < 9 ? .5f : 1f;
            x = r.nextFloat() * 1000;
            y = r.nextFloat() * 560;
            speed = (10 + 35 * depth) * (.8f + r.nextFloat() * .45f);
            size = (.39f + 1.52f * depth) * (.76f + r.nextFloat() * .45f);
            phase = r.nextFloat() * TAU;
            sweep = 3 + depth * 9;
            frequency = .52f + r.nextFloat() * .67f;
            alpha = 90 + r.nextInt(78) + (int)(depth * 40);
        }

        float left(float seconds, float wind) {
            double sway = sweep * Math.sin(phase + seconds * frequency);
            return (float)((x + 1000 + seconds * speed * .14f + sway + wind) % 1000) - 20;
        }

        float top(float seconds) { return (y + seconds * speed) % 560 - 10; }
    }

    Snowfall(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        halo.setShader(new android.graphics.RadialGradient(744,48,31,
                0xffffce7d,0x00ffb95a,android.graphics.Shader.TileMode.CLAMP));
        Random random = new Random(0xEC2027L);
        for (int i=0; i<flakes.length; i++) flakes[i] = new Flake(random,i);
    }

    void setMode(int value) {
        mode = value;
        update();
        invalidate();
    }

    void setLake(boolean value) {
        lake = value;
        invalidate();
    }

    // A horizontal key press sends a short wind impulse through the near layer.
    void gust(int direction) {
        if (running) velocity = Math.max(-118f, Math.min(118f, velocity + direction*72));
    }

    void setResumed(boolean value) {
        resumed = value;
        update();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        shown = visible;
        update();
    }

    @Override public void onWindowFocusChanged(boolean value) {
        super.onWindowFocusChanged(value);
        focused = value;
        update();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        focused = hasWindowFocus();
        update();
    }

    @Override protected void onDetachedFromWindow() {
        shown = false;
        update();
        super.onDetachedFromWindow();
    }

    static boolean allowMotion(int mode, boolean resumed, boolean shown, boolean focus, boolean motion) {
        return (mode == LIGHT || mode == HEAVY) && resumed && shown && focus && motion;
    }

    boolean animating() { return running; }

    private void update() {
        boolean next = allowMotion(mode,resumed,shown,focused,ValueAnimator.areAnimatorsEnabled());
        if (next == running) return;
        running = next;
        removeCallbacks(tick);
        if (running) {
            previousMs = SystemClock.uptimeMillis();
            postDelayed(tick, FRAME_MS);
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            if (!ValueAnimator.areAnimatorsEnabled()) { update(); return; }
            long now = SystemClock.uptimeMillis();
            long dt = Math.max(0, Math.min(100, now - previousMs));
            elapsedMs += dt;
            velocity *= (float)Math.exp(-dt/360f);
            gust = Math.max(-48f,Math.min(48f,(gust + velocity*dt/1000f)*(float)Math.exp(-dt/1140f)));
            previousMs = now;
            invalidate();
            postDelayed(this, FRAME_MS);
        }
    };

    @Override protected void onDraw(Canvas canvas) {
        if (mode != LIGHT && mode != HEAVY) return;
        canvas.save();
        canvas.scale(getWidth()/960f, getHeight()/540f);
        drawSnow(canvas,elapsedMs/1000f);
        canvas.restore();
    }

    private void drawSnow(Canvas canvas, float seconds) {
        // Anchor at the star on winter_lake. The backdrop uses the same coordinate system.
        float pulse = (float)(.5 + .5*Math.sin(seconds*1.83));
        halo.setAlpha((int)(52 + 80*pulse));
        if (lake) canvas.drawCircle(744,48,31,halo);
        float wind = (float)(10*Math.sin(.28f*seconds)+4*Math.sin(.69f*seconds));
        int count = mode == LIGHT ? 136 : flakes.length;
        paint.setColor(0xfff3fbff);
        for (int i=0; i<count; i++) {
            Flake f = flakes[i];
            float x = f.left(seconds,wind + gust*f.size*.65f);
            float y = f.top(seconds);
            if (x < -5 || x > 965 || y < -5 || y > 545) continue;
            if (f.size > 1.2f) {
                paint.setAlpha(f.alpha/6);
                canvas.drawCircle(x,y,f.size*1.9f,paint);
            }
            paint.setAlpha(f.alpha);
            canvas.drawCircle(x,y,f.size,paint);
        }
    }
}
