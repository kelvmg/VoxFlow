package dev.voxflow.app;

import android.app.Application;

/**
 * Applies the saved dark-mode choice before any activity is created. Runs in
 * every process (including the keyboard service).
 *
 * <p>Material You dynamic color is intentionally not applied: the app and the
 * keyboard use the brand scheme declared in the theme, so the palette does not
 * change with the wallpaper. See {@code docs/design/android-guidelines.md}.
 */
public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        ModelStore.migrateLegacyModel(this);
        ModelStore.ensureValidSelection(this);
        StreamingSettings.cleanupIncompleteInstall(this);
        VariantStore.syncNativeGlossary(this);
        JournalStore.get(this).markActiveJobsInterruptedBySystem();
        DeletionFinalizer.scheduleOrFinalizePending(this);
        ThemePrefs.apply(this);
    }
}
