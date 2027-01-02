package dev.voxflow.app;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.view.View;
import android.view.Window;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

/**
 * Centralizes Android 15/16 Edge-to-Edge WindowInsets handling and explicit
 * light/dark status-bar & navigation-bar icon synchronization across theme changes.
 */
final class SystemBarsHelper {

    private SystemBarsHelper() {}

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
     *
     * @param activity          target Activity
     * @param root              root container (receives horizontal system-bar + cutout padding)
     * @param topView           top chrome receiving status-bar + cutout top padding
     * @param bottomViews       bottom chrome / scroll containers receiving navigation-bar bottom padding
     * @param includeImeBottom  whether IME insets should also push the bottom padding up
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
}
