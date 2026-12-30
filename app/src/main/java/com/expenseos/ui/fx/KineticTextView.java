package com.expenseos.ui.fx;

import android.animation.ValueAnimator;
import android.content.Context;
import android.util.AttributeSet;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;

import androidx.annotation.Nullable;
import androidx.appcompat.widget.AppCompatTextView;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

/**
 * KineticTextView — a drop-in TextView that rolls its number when it changes.
 * <p>
 * Hero balances used to just snap from ₹0.00 to ₹1,24,500.00. Now the digits
 * count up/down over ~700 ms with an ease-out curve and a tiny scale pulse,
 * which is what makes a number feel "live".
 * <p>
 * Safety:
 * - the currency prefix / suffix of the ORIGINAL string is preserved byte for
 * byte (e.g. "−₹", "₹", " entries");
 * - the final frame writes the caller's own string, so formatting is never
 * altered permanently;
 * - non-numeric text, the first layout pass, detached views and
 * "Remove animations" all fall back to a plain setText;
 * - the animator is cancelled on detach, so recycled rows never leak.
 */
public class KineticTextView extends AppCompatTextView {

    private ValueAnimator roll;
    private boolean plainCall;      // guards against re-entrancy
    private boolean detached;
    private String lastText;

    public KineticTextView(Context context) {
        this(context, null);
    }

    public KineticTextView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, android.R.attr.textViewStyle);
    }

    public KineticTextView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    public void setText(CharSequence text, BufferType type) {
        if (plainCall || text == null) {
            super.setText(text, type);
            lastText = text == null ? null : text.toString();
            return;
        }

        final String next = text.toString();
        final String prev = lastText;
        lastText = next;

        if (!animatable(prev, next)) {
            super.setText(text, type);
            return;
        }

        final int pFrom = firstDigit(next);
        final int pTo = lastDigit(next);
        final String prefix = next.substring(0, pFrom);
        final String suffix = next.substring(pTo + 1);
        final DecimalFormat fmt = formatter(next.substring(pFrom, pTo + 1));

        final double from = number(prev, firstDigit(prev), lastDigit(prev));
        final double to = number(next, pFrom, pTo);

        if (roll != null && roll.isRunning()) {
            // a new value landed mid-roll (fast reload / search typing) → snap to it
            roll.cancel();
            plainCall = true;
            super.setText(text, type);
            plainCall = false;
            return;
        }
        if (roll != null) roll.cancel();
        roll = ValueAnimator.ofFloat(0f, 1f);
        roll.setDuration(720);
        roll.setInterpolator(new DecelerateInterpolator(2.2f));
        roll.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                float t = (float) a.getAnimatedValue();
                double v = from + (to - from) * t;
                plainCall = true;
                KineticTextView.super.setText(prefix + fmt.format(v) + suffix, BufferType.NORMAL);
                plainCall = false;
            }
        });

        // Always restore the caller's exact string when the roll ends or is cancelled
        roll.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                KineticTextView.super.setText(text, type);
            }
        });
        
        roll.start();

        // micro "pop" so the eye catches the number that moved
        animate().cancel();
        animate().scaleX(1.035f).scaleY(1.035f).setDuration(160)
                .setInterpolator(new DecelerateInterpolator(1.6f))
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        animate().scaleX(1f).scaleY(1f).setDuration(280)
                                .setInterpolator(new OvershootInterpolator(1.5f)).start();
                    }
                }).start();
    }

    // ─────────────────────────────────────────────────────────
    // guards
    // ─────────────────────────────────────────────────────────
    private boolean animatable(String prev, String next) {
        if (prev == null || prev.equals(next)) return false;
        if (detached || !isAttachedToWindow() || !isLaidOut()) return false;
        if (!Motion.animationsEnabled(getContext())) return false;

        final int a1 = firstDigit(prev), b1 = lastDigit(prev);
        final int a2 = firstDigit(next), b2 = lastDigit(next);
        if (a1 < 0 || b1 < 0 || a2 < 0 || b2 < 0) return false;
        if (!prev.substring(0, a1).equals(next.substring(0, a2))) return false;
        if (!prev.substring(b1 + 1).equals(next.substring(b2 + 1))) return false;
        try {
            number(prev, a1, b1);
            number(next, a2, b2);
        } catch (Exception e) {
            return false;
        }
        return true;
    }

    private static int firstDigit(CharSequence s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isDigit(s.charAt(i))) return i;
        }
        return -1;
    }

    private static int lastDigit(CharSequence s) {
        for (int i = s.length() - 1; i >= 0; i--) {
            if (Character.isDigit(s.charAt(i))) return i;
        }
        return -1;
    }

    private static double number(CharSequence s, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i <= to; i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c) || c == '.') sb.append(c);
        }
        return Double.parseDouble(sb.toString());
    }

    /**
     * Mirrors the decimal count / grouping style of the target string.
     */
    private static DecimalFormat formatter(String numericCore) {
        int dot = numericCore.indexOf('.');
        int decimals = dot < 0 ? 0 : numericCore.length() - dot - 1;
        boolean grouped = numericCore.indexOf(',') >= 0;
        StringBuilder pattern = new StringBuilder(grouped ? "#,##0" : "0");
        if (decimals > 0) {
            pattern.append('.');
            for (int i = 0; i < decimals; i++) pattern.append('0');
        }
        DecimalFormat f = new DecimalFormat(pattern.toString(),
                DecimalFormatSymbols.getInstance(Locale.US));
        f.setGroupingUsed(grouped);
        return f;
    }

    // ─────────────────────────────────────────────────────────
    // lifecycle
    // ─────────────────────────────────────────────────────────
    @Override
    protected void onDetachedFromWindow() {
        detached = true;
        if (roll != null) roll.cancel();
        animate().cancel();
        scaleX_settle();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onAttachedToWindow() {
        detached = false;
        super.onAttachedToWindow();
    }

    /**
     * Cancel any in-flight roll (call from onDestroyView).
     */
    public void stopRoll() {
        if (roll != null) roll.cancel();
        setScaleX(1f);
        setScaleY(1f);
    }

    private void scaleX_settle() {
        setScaleX(1f);
        setScaleY(1f);
    }
}
