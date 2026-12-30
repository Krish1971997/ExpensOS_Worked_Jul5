package com.expenseos.ui.fx;

import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.AppBarLayout;

/**
 * ScrollFx — scroll-driven motion.
 *
 *  heroDepth(appBar, hero) : as the hero scrolls out it folds backwards in 3D
 *                            (rotationX + scale + fade) — the "card lifts off" cue.
 *  listReveal(recyclerView) : rows fade + scale up with their visible fraction,
 *                            fully reversible, and the last row always settles
 *                            at 100 % (no permanently dim row at the end).
 *  pressItems(recyclerView) : spring press on every row that gets attached.
 */
public final class ScrollFx {

    private ScrollFx() {
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // ─────────────────────────────────────────────────────────
    // Hero: scroll-linked 3D depth
    // ─────────────────────────────────────────────────────────
    public static void heroDepth(AppBarLayout appBar, final Hero3DContainer hero) {
        if (appBar == null || hero == null) return;
        appBar.addOnOffsetChangedListener(new AppBarLayout.OnOffsetChangedListener() {
            @Override
            public void onOffsetChanged(AppBarLayout layout, int verticalOffset) {
                int range = layout.getTotalScrollRange();
                if (range <= 0) return;
                float p = clamp(-verticalOffset / (float) range, 0f, 1f);
                hero.setScrollProgress(p);
                hero.setAlpha(1f - 0.32f * p);
            }
        });
    }

    // ─────────────────────────────────────────────────────────
    // List: reversible reveal
    // ─────────────────────────────────────────────────────────
    public static void listReveal(final RecyclerView rv) {
        if (rv == null) return;
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                paint(recyclerView);
            }
        });
        rv.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                paint(rv);
            }
        });
        rv.post(new Runnable() {
            @Override
            public void run() {
                paint(rv);
            }
        });
    }

    private static void paint(RecyclerView rv) {
        if (rv == null) return;
        final int viewport = rv.getHeight();
        if (viewport <= 0) return;
        for (int i = 0; i < rv.getChildCount(); i++) {
            View child = rv.getChildAt(i);
            final int h = Math.max(1, child.getHeight());
            float t = clamp((viewport - child.getTop()) / (float) h, 0f, 1f);
            float ease = 1f - (1f - t) * (1f - t);          // easeOutQuad
            child.setAlpha(0.50f + 0.50f * ease);
            float s = 0.955f + 0.045f * ease;
            child.setScaleX(s);
            child.setScaleY(s);
        }
    }

    // ─────────────────────────────────────────────────────────
    // List rows: press feel
    // ─────────────────────────────────────────────────────────
    public static void pressItems(RecyclerView rv) {
        if (rv == null) return;
        rv.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                Motion.press(view, 0.985f, false);
            }

            @Override
            public void onChildViewDetachedFromWindow(@NonNull View view) {
            }
        });
    }

    /** Convenience: apply the reveal to a plain container (bento rows, etc.). */
    public static void staggerChildren(ViewGroup group, long start, long step) {
        if (group == null) return;
        long d = start;
        for (int i = 0; i < group.getChildCount(); i++) {
            Motion.popIn(group.getChildAt(i), d);
            d += step;
        }
    }
}
