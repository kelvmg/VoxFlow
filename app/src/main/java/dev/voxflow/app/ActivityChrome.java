package dev.voxflow.app;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.CompoundButton;
import android.widget.ScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

/**
 * Deep UI chrome module consolidating:
 * <ul>
 *   <li>Android 15/16 Edge-to-Edge WindowInsets (including conditional bottom
 *       audio-dock routing used by {@link RecordingDetailActivity}).</li>
 *   <li>Automatic light/dark status-bar &amp; navigation-bar icon sync.</li>
 *   <li>Responsive {@code sw600dp} {@code 640dp} maximum content width centering
 *       for scrollable settings and form screens.</li>
 *   <li>Single-focus TalkBack switch-row accessibility semantics.</li>
 * </ul>
 */
final class ActivityChrome {

    static final int WIDE_BREAKPOINT_DP = 600;
    static final int DEFAULT_MAX_WIDTH_DP = 640;

    private ActivityChrome() {}

    /**
     * Synchronizes status-bar and navigation-bar icon appearance (light vs dark)
     * with the activity's current night-mode configuration.
     */
    static void syncSystemBarIcons(@NonNull Activity activity) {
        Window window = activity.getWindow();
        if (window == null) return;
        View decor = window.getDecorView();
        boolean isNight = isNightMode(activity);
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(window, decor);
        controller.setAppearanceLightStatusBars(!isNight);
        controller.setAppearanceLightNavigationBars(!isNight);
    }

    static boolean isNightMode(@NonNull Activity activity) {
        return (activity.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    /**
     * Enables full Edge-to-Edge drawing so top bars pad cleanly below status bar &
     * display cutouts while bottom chrome extends its surface background seamlessly
     * behind the gesture navigation bar.
     */
    @SuppressWarnings("deprecation")
    static void enableEdgeToEdge(@NonNull Activity activity,
                                 @NonNull View root,
                                 @Nullable View topView,
                                 @NonNull View[] bottomViews,
                                 boolean includeImeBottom) {
        Window window = activity.getWindow();
        if (window == null) return;
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        syncSystemBarIcons(activity);

        final int rootBaseLeft = root.getPaddingLeft();
        final int rootBaseRight = root.getPaddingRight();
        final int topBaseTop = topView != null ? topView.getPaddingTop() : 0;
        final int[] bottomBases = new int[bottomViews.length];
        for (int i = 0; i < bottomViews.length; i++) {
            bottomBases[i] = bottomViews[i] != null ? bottomViews[i].getPaddingBottom() : 0;
        }

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, windowInsets) -> {
            Insets topCutout = windowInsets.getInsets(
                    WindowInsetsCompat.Type.statusBars() | WindowInsetsCompat.Type.displayCutout());
            Insets sysBars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars());
            Insets ime = includeImeBottom
                    ? windowInsets.getInsets(WindowInsetsCompat.Type.ime())
                    : Insets.NONE;

            v.setPadding(
                    rootBaseLeft + sysBars.left,
                    v.getPaddingTop(),
                    rootBaseRight + sysBars.right,
                    v.getPaddingBottom());

            if (topView != null) {
                topView.setPadding(
                        topView.getPaddingLeft(),
                        topBaseTop + topCutout.top,
                        topView.getPaddingRight(),
                        topView.getPaddingBottom());
            }

            int bottomInset = Math.max(navBars.bottom, ime.bottom);
            for (int i = 0; i < bottomViews.length; i++) {
                View bv = bottomViews[i];
                if (bv != null) {
                    bv.setPadding(
                            bv.getPaddingLeft(),
                            bv.getPaddingTop(),
                            bv.getPaddingRight(),
                            bottomBases[i] + bottomInset);
                }
            }
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    /**
     * Edge-to-Edge inset handler for screens with an optional bottom dock
     * (such as {@link RecordingDetailActivity}'s audio player dock): when the
     * dock is visible it absorbs the bottom nav/IME inset; when hidden, the
     * fallback scroll/coordinator container absorbs it instead.
     */
    @SuppressWarnings("deprecation")
    static void enableEdgeToEdgeWithOptionalDock(@NonNull Activity activity,
                                                 @NonNull View root,
                                                 @Nullable View topView,
                                                 @Nullable View dockView,
                                                 @Nullable View fallbackBottomView,
                                                 boolean includeImeBottom) {
        Window window = activity.getWindow();
        if (window == null) return;
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        syncSystemBarIcons(activity);

        final int rootBaseLeft = root.getPaddingLeft();
        final int rootBaseRight = root.getPaddingRight();
        final int topBaseTop = topView != null ? topView.getPaddingTop() : 0;
        final int dockBaseBottom = dockView != null ? dockView.getPaddingBottom() : 0;
        final int fallbackBaseBottom = fallbackBottomView != null ? fallbackBottomView.getPaddingBottom() : 0;

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets topCutout = insets.getInsets(
                    WindowInsetsCompat.Type.statusBars() | WindowInsetsCompat.Type.displayCutout());
            Insets sysBars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
            Insets ime = includeImeBottom
                    ? insets.getInsets(WindowInsetsCompat.Type.ime())
                    : Insets.NONE;

            v.setPadding(
                    rootBaseLeft + sysBars.left,
                    v.getPaddingTop(),
                    rootBaseRight + sysBars.right,
                    v.getPaddingBottom());
            if (topView != null) {
                topView.setPadding(
                        topView.getPaddingLeft(),
                        topBaseTop + topCutout.top,
                        topView.getPaddingRight(),
                        topView.getPaddingBottom());
            }

            int bottomInset = Math.max(navBars.bottom, ime.bottom);
            boolean dockVisible = dockView != null && dockView.getVisibility() == View.VISIBLE;
            if (dockView != null) {
                dockView.setPadding(
                        dockView.getPaddingLeft(),
                        dockView.getPaddingTop(),
                        dockView.getPaddingRight(),
                        dockBaseBottom + (dockVisible ? bottomInset : 0));
            }
            if (fallbackBottomView != null) {
                fallbackBottomView.setPadding(
                        fallbackBottomView.getPaddingLeft(),
                        fallbackBottomView.getPaddingTop(),
                        fallbackBottomView.getPaddingRight(),
                        fallbackBaseBottom + (dockVisible ? 0 : bottomInset));
            }
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    /**
     * Applies centered horizontal padding to {@code content} so forms and
     * settings cards never stretch beyond {@code R.dimen.content_max_width}
     * ({@code 640dp}) on {@code sw600dp} windows, and cleanly restores
     * {@code baseHorizontalPaddingDp} on compact phone widths.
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
     * Locates the first {@link ScrollView} child under {@code root} and applies
     * {@link #applyMaxContentWidth(View, Configuration, int)} to its inner container.
     */
    static void applyToFirstScrollContent(@Nullable View root,
                                          @NonNull Configuration cfg,
                                          int baseHorizontalPaddingDp) {
        View target = findFirstScrollContent(root);
        applyMaxContentWidth(target, cfg, baseHorizontalPaddingDp);
    }

    /**
     * Applies {@code 640dp} wide-screen centering immediately and keeps it in
     * sync automatically on window/configuration width changes or replaced
     * scroll content without requiring per-Activity {@code onConfigurationChanged}
     * boilerplate. Idempotent when called more than once on the same Activity.
     */
    static void bindScrollContentWidth(@NonNull Activity activity, int baseHorizontalPaddingDp) {
        View contentRoot = activity.findViewById(android.R.id.content);
        if (contentRoot == null) return;
        Object existing = contentRoot.getTag(R.id.tag_content_width_listener);
        if (existing instanceof View.OnLayoutChangeListener) {
            contentRoot.removeOnLayoutChangeListener((View.OnLayoutChangeListener) existing);
        }
        Configuration initialCfg = activity.getResources().getConfiguration();
        View initialTarget = findFirstScrollContent(contentRoot);
        applyMaxContentWidth(initialTarget, initialCfg, baseHorizontalPaddingDp);
        final int[] lastWidthDp = { initialCfg.screenWidthDp };
        final View[] lastTarget = { initialTarget };
        View.OnLayoutChangeListener listener = (v, l, t, r, b, ol, ot, or, ob) -> {
            Configuration cfg = activity.getResources().getConfiguration();
            View currentTarget = findFirstScrollContent(contentRoot);
            if (cfg.screenWidthDp != lastWidthDp[0] || currentTarget != lastTarget[0]) {
                lastWidthDp[0] = cfg.screenWidthDp;
                lastTarget[0] = currentTarget;
                contentRoot.post(() -> applyToFirstScrollContent(
                        contentRoot, activity.getResources().getConfiguration(), baseHorizontalPaddingDp));
            }
        };
        contentRoot.setTag(R.id.tag_content_width_listener, listener);
        contentRoot.addOnLayoutChangeListener(listener);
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

    /**
     * Prevents TalkBack double-focus on a clickable settings row that contains a
     * {@link CompoundButton} / {@code MaterialSwitch}. TalkBack sees a single
     * checkable Switch node on {@code row}, while direct taps on either {@code row}
     * or {@code toggle} continue to work cleanly.
     */
    static void bindSwitchRow(@NonNull View row, @NonNull CompoundButton toggle) {
        toggle.setFocusable(false);
        toggle.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ViewCompat.setAccessibilityDelegate(row, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(@NonNull View host,
                                                          @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Switch.class.getName());
                info.setCheckable(true);
                info.setChecked(toggle.isChecked());
            }
        });
    }
}
