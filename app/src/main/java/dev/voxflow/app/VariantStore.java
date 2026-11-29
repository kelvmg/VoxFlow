package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Four editable processing variants shared by the app and the keyboard.
 *
 * <p>A variant is a name, an emoji and a full instruction. The instruction is
 * the whole prompt: there is no hidden base text, so what the editor shows is
 * exactly what the model receives. The numbered slots never move; only the
 * name, the emoji and the text change.
 */
final class VariantStore {

    static final int COUNT = 4;

    private static final String PREFS = "processing_variants";
    private static final String KEY_SELECTED = "selected";

    private static final int[] NAME_IDS = {
            R.string.variant_name_1, R.string.variant_name_2,
            R.string.variant_name_3, R.string.variant_name_4
    };

    private static final int[] TASK_IDS = {
            R.string.variant_task_1, R.string.variant_task_2,
            R.string.variant_task_3, R.string.variant_task_4
    };

    private static final String[] DEFAULT_EMOJI = {
            "\u270D\uFE0F", "\uD83D\uDCAC", "\u2702\uFE0F", "\uD83D\uDCCB"
    };

    private VariantStore() {
    }

    static String defaultPrompt(Context context, int index) {
        return context.getString(TASK_IDS[clamp(index)])
                + context.getString(R.string.variant_rules, PostProcessingLogic.PLACEHOLDER);
    }

    static String defaultName(Context context, int index) {
        return context.getString(NAME_IDS[clamp(index)]);
    }

    static String defaultEmoji(int index) {
        return DEFAULT_EMOJI[clamp(index)];
    }

    static String getName(Context context, int index) {
        String stored = prefs(context).getString(key(index, "name"), null);
        return stored == null || stored.trim().isEmpty() ? defaultName(context, index) : stored;
    }

    static String getEmoji(Context context, int index) {
        String stored = prefs(context).getString(key(index, "emoji"), null);
        return stored == null ? defaultEmoji(index) : stored;
    }

    static String getPrompt(Context context, int index) {
        String stored = prefs(context).getString(key(index, "prompt"), null);
        return stored == null || stored.trim().isEmpty() ? defaultPrompt(context, index) : stored;
    }

    static void save(Context context, int index, String name, String emoji, String prompt) {
        prefs(context).edit()
                .putString(key(index, "name"), name == null ? "" : name.trim())
                .putString(key(index, "emoji"), emoji == null ? "" : emoji.trim())
                .putString(key(index, "prompt"), prompt == null ? "" : prompt)
                .apply();
    }

    /** Drops the stored values of one slot, so it falls back to the defaults. */
    static void reset(Context context, int index) {
        prefs(context).edit()
                .remove(key(index, "name"))
                .remove(key(index, "emoji"))
                .remove(key(index, "prompt"))
                .apply();
    }

    static boolean isCustomised(Context context, int index) {
        SharedPreferences p = prefs(context);
        return p.contains(key(index, "name"))
                || p.contains(key(index, "emoji"))
                || p.contains(key(index, "prompt"));
    }

    static int getSelected(Context context) {
        int value = prefs(context).getInt(KEY_SELECTED, 0);
        return value >= 0 && value < COUNT ? value : 0;
    }

    static void setSelected(Context context, int index) {
        prefs(context).edit().putInt(KEY_SELECTED, clamp(index)).apply();
    }

    /** The prompt of the selected variant, sent to the server as is. */
    static String getSelectedPrompt(Context context) {
        return getPrompt(context, getSelected(context));
    }

    /** The short label shown on the keyboard, for example "1 ✍️". */
    static String shortLabel(Context context, int index) {
        return (clamp(index) + 1) + " " + getEmoji(context, index);
    }

    private static int clamp(int index) {
        return Math.max(0, Math.min(COUNT - 1, index));
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(int index, String field) {
        return clamp(index) + "_" + field;
    }
}
