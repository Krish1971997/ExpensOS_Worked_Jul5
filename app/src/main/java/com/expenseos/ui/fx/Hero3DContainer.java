package com.expenseos.ui.fx;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Hero3DContainer — the 3D hero.
 *
 * The balance card sits inside this container. While the AppBar scrolls it
 * folds backwards (rotationX), shrinks and dims — a real camera-perspective
 * cue instead of a flat translate. It also owns the ambient "aurora" breathe
 * on the glow layer so the hero is alive before any interaction happens.
 *
 * Everything is post-layout transforms only: no view is re-measured, so the
 * existing layout / animation code is untouched.
 */
public class Hero3DContainer extends FrameLayout {

    private static final float MAX_FOLD_DEG = 15f;   // rotationX at full scroll
    private static final float MAX_SHRINK = 0.055f;  // scale lost at full scroll

    private float progress;                          // 0 = resting, 1 = folded away
    private View glow;
    private ValueAnimator ambient;

    public Hero3DContainer(@NonNull Context context) {
        this(context, null);
    }

    public Hero3DContainer(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public Hero3DContainer(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        setClipChildren(false);
        setClipToPadding(false);
        float dp = getResources().getDisplayMetrics().density;
        // strong perspective so the fold reads as depth, not as a squash
        setCameraDistance(2400f * dp);
        setLayerType(LAYER_TYPE_HARDWARE, null);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        if (getChildCount() > 0) {
            final View card = getChildAt(0);
            final float r = getResources().getDisplayMetrics().density * 24f;
            card.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
                }
            });
            card.setClipToOutline(true);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        setPivotX(w / 2f);
        setPivotY(0f);          // fold from the top edge, like a card tipping back
    }

    /** Called by ScrollFx as the AppBar scrolls (0 → 1). */
    public void setScrollProgress(float p) {
        progress = p < 0f ? 0f : (p > 1f ? 1f : p);
        if (!Motion.animationsEnabled(getContext())) {
            setRotationX(0f);
            setScaleX(1f);
            setScaleY(1f);
            return;
        }
        setRotationX(MAX_FOLD_DEG * progress);
        float s = 1f - MAX_SHRINK * progress;
        setScaleX(s);
        setScaleY(s);
    }

    public float getScrollProgress() {
        return progress;
    }

    /**
     * Bind the aurora glow layer that lives inside the card. It slowly
     * breathes (alpha + drift) so the glass has light moving under it.
     */
    public void bindGlow(@Nullable View glowView) {
        this.glow = glowView;
        if (glowView == null) return;
        if (!Motion.animationsEnabled(getContext())) return;

        final float dp = getResources().getDisplayMetrics().density;
        glowView.setAlpha(0.55f);

        ambient = ValueAnimator.ofFloat(0f, 1f);
        ambient.setDuration(3400);
        ambient.setRepeatCount(ValueAnimator.INFINITE);
        ambient.setRepeatMode(ValueAnimator.REVERSE);
        ambient.setInterpolator(new AccelerateDecelerateInterpolator());
        ambient.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                float t = (float) a.getAnimatedValue();
                glowView.setAlpha(0.45f + 0.35f * t);
                glowView.setTranslationX(-18f * dp * t);
                glowView.setTranslationY(10f * dp * t);
                glowView.setScaleX(1f + 0.12f * t);
                glowView.setScaleY(1f + 0.12f * t);
            }
        });
        ambient.start();
    }

    /** One-shot "hero lands" entrance. */
    public void entrance(long delayMs) {
        if (!Motion.animationsEnabled(getContext())) return;
        float dp = getResources().getDisplayMetrics().density;
        setAlpha(0f);
        setRotationX(22f);
        setTranslationY(26f * dp);
        setScaleX(0.94f);
        setScaleY(0.94f);
        animate().alpha(1f)
                .rotationX(0f)
                .translationY(0f)
                .scaleX(1f).scaleY(1f)
                .setStartDelay(delayMs)
                .setDuration(660)
                .setInterpolator(new DecelerateInterpolator(1.8f))
                .start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (ambient != null) ambient.cancel();
        ambient = null;
        super.onDetachedFromWindow();
    }
}
