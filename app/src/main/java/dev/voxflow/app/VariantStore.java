package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** Shared rules, per-style tasks and backward-compatible full instructions. */
final class VariantStore {

    static final int COUNT = 4;
    /** UTF-8 file in {@code filesDir} read by the native GGUF engine before each dictation. */
    static final String NATIVE_GLOSSARY_FILE = "model_glossary";

    private static final String TAG = "VariantStore";
    private static final String PREFS = "processing_variants";
    private static final String KEY_SELECTED = "selected";
    private static final Object GLOSSARY_LOCK = new Object();

    private static final int[] NAME_IDS = {
            R.string.variant_name_1, R.string.variant_name_2,
            R.string.variant_name_3, R.string.variant_name_4
    };

    private static final int[] TASK_IDS = {
            R.string.variant_task_1, R.string.variant_task_2,
            R.string.variant_task_3, R.string.variant_task_4
    };

    private static final int[] EXAMPLE_IDS = {
            R.string.variant_example_1, R.string.variant_example_2,
            R.string.variant_example_3, R.string.variant_example_4
    };

    private static final StyleIcon[] DEFAULT_ICONS = {
            StyleIcon.TEXT, StyleIcon.BRIEFCASE, StyleIcon.CAKE, StyleIcon.LIST
    };

    private VariantStore() {
    }

    static String defaultTask(Context context, int index) {
        return context.getString(TASK_IDS[clamp(index)]);
    }

    static String commonRules(Context context) {
        return prefs(context).getString("common_rules", context.getString(R.string.variant_rules));
    }

    static void saveCommonRules(Context context, String text) {
        String clean = text.trim();
        SharedPreferences.Editor edit = prefs(context).edit();
        if (clean.isEmpty() || clean.equals(context.getString(R.string.variant_rules))) {
            edit.remove("common_rules");
        } else {
            edit.putString("common_rules", clean);
        }
        edit.apply();
    }

    private static final int[] LEGACY_TEMPLATES = {
            R.array.legacy_style_1, R.array.legacy_style_2,
            R.array.legacy_style_3, R.array.legacy_style_4
    };

    static String legacyPrompt(Context context, int index) {
        String text = prefs(context).getString(key(index, "prompt"), null);
        if (text == null || text.trim().isEmpty()) return null;
        try {
            String digest = ModelDownloader.sha256Hex(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            for (String factory : context.getResources().getStringArray(LEGACY_TEMPLATES[clamp(index)])) {
                if (factory.equals(digest)) return null;
            }
        } catch (Exception ignored) {
            // Preserve the complete user instruction if a factory match cannot be established.
        }
        return text;
    }

    static String styleTask(Context context, int index) {
        return prefs(context).getString(key(index, "task"), defaultTask(context, index));
    }

    static String defaultName(Context context, int index) {
        return context.getString(NAME_IDS[clamp(index)]);
    }

    static StyleIcon defaultIcon(int index) {
        return DEFAULT_ICONS[clamp(index)];
    }

    static String getName(Context context, int index) {
        String stored = prefs(context).getString(key(index, "name"), null);
        return stored == null || stored.trim().isEmpty() ? defaultName(context, index) : stored;
    }

    static String legacyEmoji(Context context, int index) {
        return prefs(context).getString(key(index, "emoji"), "");
    }

    static StyleIcon getIcon(Context context, int index) {
        SharedPreferences p = prefs(context);
        StyleIcon icon = StyleIcon.fromKey(p.getString(key(index, "icon"), null));
        if (icon != null) return icon;
        // A stored emoji, including an explicitly empty value, is the user's choice.
        return p.contains(key(index, "emoji")) ? null : defaultIcon(index);
    }

    static void save(Context context, int index, String name, StyleIcon icon, String text, boolean legacy) {
        SharedPreferences.Editor edit = prefs(context).edit();
        if (name.equals(defaultName(context, index))) edit.remove(key(index, "name"));
        else edit.putString(key(index, "name"), name);
        if (icon != null) {
            edit.remove(key(index, "emoji"));
            edit.putString(key(index, "icon"), icon.name());
        }

        edit.remove(key(index, "task")).remove(key(index, "prompt"));
        if (legacy) edit.putString(key(index, "prompt"), text);
        else if (!text.equals(defaultTask(context, index))) edit.putString(key(index, "task"), text);
        edit.apply();
    }

    static int getSelected(Context context) {
        int value = prefs(context).getInt(KEY_SELECTED, 0);
        return value >= 0 && value < COUNT ? value : 0;
    }

    static void setSelected(Context context, int index) {
        prefs(context).edit().putInt(KEY_SELECTED, clamp(index)).apply();
    }

    static String getGlossary(Context context) {
        return prefs(context).getString("term_dictionary", context.getString(R.string.default_glossary));
    }

    static void saveGlossary(Context context, String terms) {
        String clean = terms == null ? "" : terms.trim();
        synchronized (GLOSSARY_LOCK) {
            prefs(context).edit().putString("term_dictionary", clean).apply();
            writeNativeGlossaryFileLocked(context.getFilesDir(), clean);
        }
    }

    /** Mirrors the stored SharedPreferences dictionary to {@code filesDir/model_glossary} on startup. */
    static void syncNativeGlossary(Context context) {
        synchronized (GLOSSARY_LOCK) {
            writeNativeGlossaryFileLocked(context.getFilesDir(), getGlossary(context));
        }
    }

    /**
     * Atomically writes (or removes when empty) the compact glossary file read
     * by {@code src/engine.rs}, so an edit takes effect on the next GGUF
     * dictation without reloading the speech model or racing an active read.
     */
    static void writeNativeGlossaryFile(File filesDir, String rawTerms) {
        synchronized (GLOSSARY_LOCK) {
            writeNativeGlossaryFileLocked(filesDir, rawTerms);
        }
    }

    private static void writeNativeGlossaryFileLocked(File filesDir, String rawTerms) {
        if (filesDir == null) return;
        File target = new File(filesDir, NATIVE_GLOSSARY_FILE);
        String compact = compactGlossary(rawTerms);
        if (compact.isEmpty()) {
            if (target.exists() && !target.delete()) {
                Log.w(TAG, "Failed to remove empty native glossary file");
            }
            return;
        }
        File tmp = new File(filesDir, NATIVE_GLOSSARY_FILE + "." + UUID.randomUUID().toString() + ".tmp");
        try {
            Files.write(tmp.toPath(), compact.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Log.w(TAG, "Failed to sync native glossary file", e);
            tmp.delete();
        }
    }

    static String glossaryPrefix(Context context) {
        String terms = compactGlossary(getGlossary(context));
        if (terms.isEmpty()) return "";
        return context.getString(R.string.glossary_instruction) + "\n" + terms + "\n\n";
    }

    /** Drops blank lines so empty entries never leak into the LLM prompt. */
    static String compactGlossary(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        StringBuilder compact = new StringBuilder();
        for (String line : raw.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (compact.length() > 0) compact.append('\n');
            compact.append(trimmed);
        }
        return compact.toString();
    }

    static boolean isCommonRulesModified(Context context) {
        return !commonRules(context).trim().equals(context.getString(R.string.variant_rules).trim());
    }

    static int glossaryCount(Context context) {
        String compact = compactGlossary(getGlossary(context));
        if (compact.isEmpty()) return 0;
        return compact.split("\n", -1).length;
    }

    static boolean isStyleCustomized(Context context, int index) {
        int i = clamp(index);
        if (legacyPrompt(context, i) != null) return true;
        if (!styleTask(context, i).equals(defaultTask(context, i))) return true;
        if (!getName(context, i).equals(defaultName(context, i))) return true;
        return getIcon(context, i) != defaultIcon(i);
    }

    static String buildPromptForTask(Context context, int index, String draftTask, boolean legacy) {
        int i = clamp(index);
        String text = draftTask == null ? "" : draftTask;
        if (legacy) return text;
        String prompt = text + "\n\n" + commonRules(context);
        if (text.equals(defaultTask(context, i))) {
            prompt += "\n\n" + context.getString(EXAMPLE_IDS[i]);
        }
        return prompt + "\n\n" + context.getString(R.string.dictation_template, PostProcessingLogic.PLACEHOLDER);
    }

    /** The editable instruction of the selected variant. */
    static String getSelectedPrompt(Context context) {
        return getPromptForIndex(context, getSelected(context));
    }

    static String getPromptForIndex(Context context, int index) {
        int clamped = clamp(index);
        String legacy = legacyPrompt(context, clamped);
        if (legacy != null) return legacy;
        return buildPromptForTask(context, clamped, styleTask(context, clamped), false);
    }

    static CharSequence shortLabel(Context context, int index) {
        StyleIcon icon = getIcon(context, index);
        CharSequence symbol = icon == null ? legacyEmoji(context, index) : icon.symbol(context);
        return symbol.length() == 0 ? String.valueOf(clamp(index) + 1) : symbol;
    }

    static CharSequence namedLabel(Context context, int index) {
        return android.text.TextUtils.expandTemplate(context.getText(R.string.processing_variants_value),
                shortLabel(context, index), getName(context, index));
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
