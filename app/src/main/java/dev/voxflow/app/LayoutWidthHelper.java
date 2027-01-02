package dev.voxflow.app;

import android.content.res.Configuration;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Applies a centered {@code 640dp} maximum content width on wide screens
 * ({@code sw600dp} tablets and unfolded foldables) while restoring standard
 * horizontal padding on compact phone widths.
 */
final class LayoutWidthHelper {

    static final int WIDE_BREAKPOINT_DP = 600;
    static final int DEFAULT_MAX_WIDTH_DP = 640;

    private LayoutWidthHelper() {}

    /**
     * Applies centered horizontal padding to {@code content} (typically the
     * child container of a {@link ScrollView}) so forms and settings cards never
     * stretch beyond {@code R.dimen.content_max_width} ({@code 640dp}) on wide
     * windows, and cleanly restores {@code baseHorizontalPaddingDp} on narrow windows.
     */
    static void applyMaxContentWidth(@Nullable View content,
                                     @NonNull Configuration cfg,
                                     int baseHorizontalPaddingDp) {
        if (content == null) return;
        float d = content.getResources().getDisplayMetrics().density;
        int basePadPx = Math.round(baseHorizontalPaddingDp * d);
        int sidePad = basePadPx;
        if (cfg.screenWidthDp >= WIDE_BREAKPOINT_DP) {
            int dimenMaxPx = content.getResources().getDimensionPixelSize(R.dimen.content_max_width);
            int maxPx = dimenMaxPx > 0 ? dimenMaxPx : Math.round(DEFAULT_MAX_WIDTH_DP * d);
            int screenPx = Math.round(cfg.screenWidthDp * d);
            sidePad = Math.max(basePadPx, (screenPx - maxPx) / 2);
        }
        content.setPadding(sidePad, content.getPaddingTop(), sidePad, content.getPaddingBottom());
    }

    /**
     * Convenience helper that locates the first {@link ScrollView} child under
     * {@code root} and applies {@link #applyMaxContentWidth(View, Configuration, int)}
     * to its inner content container.
     */
    static void applyToFirstScrollContent(@Nullable View root,
                                          @NonNull Configuration cfg,
                                          int baseHorizontalPaddingDp) {
        View target = findFirstScrollContent(root);
        applyMaxContentWidth(target, cfg, baseHorizontalPaddingDp);
    }

    @Nullable
    static View findFirstScrollContent(@Nullable View root) {
        if (root instanceof ScrollView) {
            ScrollView sv = (ScrollView) root;
            return sv.getChildCount() > 0 ? sv.getChildAt(0) : null;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findFirstScrollContent(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }
}
