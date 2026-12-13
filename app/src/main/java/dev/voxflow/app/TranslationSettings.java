package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

/** Translation is optional even when the user has enabled text processing. */
final class TranslationSettings {
    static final String ORIGINAL = "";
    static final String CHINESE = "zh";
    static final String ENGLISH = "en";

    private TranslationSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("dictation_translation", Context.MODE_PRIVATE);
    }

    static void registerListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener);
        PostProcessingSettings.prefs(context).registerOnSharedPreferenceChangeListener(listener);
    }

    static void unregisterListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener);
        PostProcessingSettings.prefs(context).unregisterOnSharedPreferenceChangeListener(listener);
    }

    static boolean featureEnabled(Context context) {
        return prefs(context).getBoolean("enabled", false);
    }

    static boolean available(Context context) {
        return PostProcessingSettings.isEnabled(context)
                && PostProcessingSettings.hasProcessingConsent(context)
                && featureEnabled(context)
                && PostProcessingSettings.hasTranslationConsent(context);
    }

    static long epoch(Context context) {
        return prefs(context).getLong("epoch", 0);
    }

    static void setEnabled(Context context, boolean enabled) {
        if (enabled && (!PostProcessingSettings.isEnabled(context)
                || !PostProcessingSettings.hasTranslationConsent(context))) {
            return;
        }
        if (featureEnabled(context) == enabled) return;
        prefs(context).edit()
                .putBoolean("enabled", enabled)
                .putLong("epoch", epoch(context) + 1)
                .remove("language")
                .commit();
    }

    /** Unconditionally disables dictation translation, clears target language and bumps epoch. */
    static boolean revokeAndDisable(Context context) {
        return prefs(context).edit()
                .putBoolean("enabled", false)
                .putLong("epoch", epoch(context) + 1)
                .remove("language")
                .commit();
    }

    static String selected(Context context) {
        String language = prefs(context).getString("language", ORIGINAL);
        return CHINESE.equals(language) || ENGLISH.equals(language) ? language : ORIGINAL;
    }

    static void select(Context context, String language) {
        if (!available(context)) return;
        if (ORIGINAL.equals(language) || CHINESE.equals(language) || ENGLISH.equals(language)) {
            prefs(context).edit().putString("language", language).commit();
        }
    }
}
