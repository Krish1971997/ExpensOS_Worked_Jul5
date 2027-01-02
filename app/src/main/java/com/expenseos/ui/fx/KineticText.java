package com.expenseos.ui.fx;

import android.animation.ObjectAnimator;
import android.view.animation.DecelerateInterpolator;
import android.widget.TextView;

/**
 * KineticText — kinetic typography helpers for static labels.
 *
 * kineticIn(tv)      → letters arrive with a widening → tightening
 *                      tracking (letterSpacing) + soft rise + fade.
 * kineticIn(tv,delay)→ same, choreographed.
 *
 * Only opacity / translation / letter-spacing are animated, so the text never
 * re-flows the layout mid-animation and remains fully readable to TalkBack.
 */
public final class KineticText {

    private KineticText() {
    }

    public static void kineticIn(TextView tv) {
        kineticIn(tv, 0L);
    }

    public static void kineticIn(final TextView tv, final long startDelay) {
        if (tv == null || tv.getText() == null) return;
        if (!Motion.animationsEnabled(tv.getContext())) return;

        final float dp = tv.getResources().getDisplayMetrics().density;
        final float restingTracking = tv.getLetterSpacing();   // style baseline
        final float entryTracking = Math.max(0.10f, restingTracking) + 0.16f;

        tv.setAlpha(0f);
        tv.setTranslationY(10f * dp);
        tv.setLetterSpacing(entryTracking);

        tv.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(startDelay)
                .setDuration(520)
                .setInterpolator(new DecelerateInterpolator(1.9f))
                .start();

        ObjectAnimator tracking = ObjectAnimator.ofFloat(tv, "letterSpacing", entryTracking, restingTracking);
        tracking.setStartDelay(startDelay + 30);
        tracking.setDuration(780);
        tracking.setInterpolator(new DecelerateInterpolator(2.4f));
        tracking.start();
    }
}
