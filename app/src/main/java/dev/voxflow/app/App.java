package dev.voxflow.app;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Applies the saved dark-mode choice synchronously before any activity or IME
 * view is created, while offloading disk and SQLite startup maintenance onto a
 * dedicated background worker so cold keyboard startup never blocks the UI
 * thread.
 *
 * <p>Material You dynamic color is intentionally not applied: the app and the
 * keyboard use the brand scheme declared in the theme, so the palette does not
 * change with the wallpaper. See {@code docs/design/android-guidelines.md}.
 */
public class App extends Application {
    private static final String TAG = "VoxFlowApp";

    private static final ExecutorService STARTUP_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-app-startup");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean STARTUP_SCHEDULED = new AtomicBoolean(false);

    @Override
    public void onCreate() {
        super.onCreate();
        // Keep theme application synchronous so the very first Activity/IME
        // frame renders with the right night mode without flicker.
        ThemePrefs.apply(this);
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
                SystemBarsHelper.syncSystemBarIcons(activity);
            }

            @Override
            public void onActivityResumed(@NonNull Activity activity) {
                SystemBarsHelper.syncSystemBarIcons(activity);
            }

            @Override public void onActivityStarted(@NonNull Activity activity) {}
            @Override public void onActivityPaused(@NonNull Activity activity) {}
            @Override public void onActivityStopped(@NonNull Activity activity) {}
            @Override public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {}
            @Override public void onActivityDestroyed(@NonNull Activity activity) {}
        });
        scheduleStartupMaintenance(this);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        NativeMemoryTrimmer.onTrimMemory(level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        NativeMemoryTrimmer.onLowMemory();
    }

    static void scheduleStartupMaintenance(Context context) {
        if (!STARTUP_SCHEDULED.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        STARTUP_EXECUTOR.execute(() -> runStartupMaintenance(app));
    }

    static void runStartupMaintenance(Context app) {
        try {
            ModelStore.migrateLegacyModel(app);
        } catch (Throwable t) {
            Log.w(TAG, "Legacy model migration failed", t);
        }
        try {
            ModelStore.ensureValidSelection(app);
        } catch (Throwable t) {
            Log.w(TAG, "Model selection validation failed", t);
        }
        try {
            StreamingSettings.cleanupIncompleteInstall(app);
        } catch (Throwable t) {
            Log.w(TAG, "Incomplete streaming install cleanup failed", t);
        }
        try {
            VariantStore.syncNativeGlossary(app);
        } catch (Throwable t) {
            Log.w(TAG, "Native glossary sync failed", t);
        }
        try {
            JournalStore.get(app).reconcileInterruptedJobsOnce();
        } catch (Throwable t) {
            Log.w(TAG, "Background job startup reconciliation failed", t);
        }
        try {
            DeletionFinalizer.scheduleOrFinalizePending(app);
        } catch (Throwable t) {
            Log.w(TAG, "Pending deletion finalization failed", t);
        }
    }
}
