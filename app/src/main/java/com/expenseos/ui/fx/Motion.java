package com.expenseos.ui.fx;

import android.content.Context;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;

/**
 * Motion — micro-interaction engine for ExpenseOS.
 *
 * One place for the "it feels alive" layer:
 *   press(view)            → spring-down + spring-back on touch (haptic tick)
 *   pressChildren(group)   → same, applied to every direct child
 *   popIn(view, delay)     → entrance (alpha + scale + rise)
 *   popInSequence(...)     → staggered entrance for bento tiles
 *
 * Every touch listener returns false, so click listeners, ripples and
 * RecyclerView scrolling keep working exactly as before.
 */
public final class Motion {

    private Motion() {
    }

    private static final DecelerateInterpolator EASE_OUT = new DecelerateInterpolator(1.7f);
    private static final OvershootInterpolator SPRING = new OvershootInterpolator(1.35f);

    // ─────────────────────────────────────────────────────────
    // Reduced-motion support (system "Remove animations")
    // ─────────────────────────────────────────────────────────
    public static boolean animationsEnabled(Context c) {
        if (c == null) return true;
        try {
            float s = android.provider.Settings.Global.getFloat(
                    c.getContentResolver(),
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            return s != 0f;
        } catch (Exception e) {
            return true;
        }
    }

    // ─────────────────────────────────────────────────────────
    // Press feedback
    // ─────────────────────────────────────────────────────────
    public static void press(View v) {
        press(v, 0.96f, true);
    }

    public static void press(View v, float scale) {
        press(v, scale, false);
    }

    public static void press(final View v, final float scale, final boolean haptic) {
        if (v == null) return;
        if (!animationsEnabled(v.getContext())) return;
        final float restZ = v.getTranslationZ();
        final float dp = v.getResources().getDisplayMetrics().density;
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View vv, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        vv.animate().cancel();
                        vv.animate()
                                .scaleX(scale).scaleY(scale)
                                .translationZ(restZ + 2f * dp)
                                .setDuration(110)
                                .setInterpolator(EASE_OUT)
                                .start();
                        if (haptic) {
                            vv.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY,
                                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        vv.animate().cancel();
                        vv.animate()
                                .scaleX(1f).scaleY(1f)
                                .translationZ(restZ)
                                .setDuration(340)
                                .setInterpolator(SPRING)
                                .start();
                        break;
                    default:
                        break;
                }
                return false; // never consume
            }
        });
    }

    public static void pressChildren(ViewGroup group, float scale) {
        if (group == null) return;
        for (int i = 0; i < group.getChildCount(); i++) {
            press(group.getChildAt(i), scale, false);
        }
    }

    // ─────────────────────────────────────────────────────────
    // Entrance choreography
    // ─────────────────────────────────────────────────────────
    public static void popIn(View v, long delayMs) {
        if (v == null) return;
        if (!animationsEnabled(v.getContext())) return;
        final float dp = v.getResources().getDisplayMetrics().density;
        v.setAlpha(0f);
        v.setTranslationY(18f * dp);
        v.setScaleX(0.94f);
        v.setScaleY(0.94f);
        v.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f).scaleY(1f)
                .setStartDelay(delayMs)
                .setDuration(460)
                .setInterpolator(new OvershootInterpolator(1.1f))
                .start();
    }

    public static void popInSequence(long startDelay, long step, View... views) {
        if (views == null) return;
        long d = startDelay;
        for (View v : views) {
            if (v == null) continue;
            popIn(v, d);
            d += step;
        }
    }

    /** Light "settle" for a single view — used after content refreshes. */
    public static void settle(View v) {
        if (v == null) return;
        if (!animationsEnabled(v.getContext())) return;
        final float dp = v.getResources().getDisplayMetrics().density;
        v.setAlpha(0.3f);
        v.setTranslationY(6f * dp);
        v.animate()
                .alpha(1f).translationY(0f)
                .setDuration(320)
                .setInterpolator(EASE_OUT)
                .start();
    }
}
