package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Preferences and smart local-ASR model resolution for the two-way Dialogue
 * Translator. Kept completely separate from the keyboard's active model so
 * dialogue choices never alter everyday dictation settings.
 */
final class DialogueSettings {
    static final String DEFAULT_LANG_A = "ru-RU";
    static final String DEFAULT_LANG_B = "zh-CN";
    static final String MODEL_AUTO = "";
    static final String MODEL_STREAMING = "__streaming__";

    private static final String PREFS = "dialogue_translator";
    private static final String KEY_LANG_A = "lang_a";
    private static final String KEY_LANG_B = "lang_b";
    private static final String KEY_MODEL_A = "model_a";
    private static final String KEY_MODEL_B = "model_b";
    private static final String KEY_FACE_TO_FACE = "face_to_face";
    private static final String KEY_AUTO_SPEAK = "auto_speak";
    private static final String KEY_OFFLINE_ONLY = "offline_only";

    static final class LangOption {
        final String tag;
        final String shortCode;
        final String nativeLabel;
        final int ruNameRes;

        LangOption(String tag, String shortCode, String nativeLabel, int ruNameRes) {
            this.tag = tag;
            this.shortCode = shortCode;
            this.nativeLabel = nativeLabel;
            this.ruNameRes = ruNameRes;
        }
    }

    static final List<LangOption> LANGUAGES = Arrays.asList(
            new LangOption("ru-RU", "RU", "Русский", R.string.dialogue_lang_ru),
            new LangOption("zh-CN", "ZH", "中文", R.string.dialogue_lang_zh),
            new LangOption("en-US", "EN", "English", R.string.dialogue_lang_en),
            new LangOption("yue-HK", "YUE", "粵語", R.string.dialogue_lang_yue),
            new LangOption("ja-JP", "JA", "日本語", R.string.dialogue_lang_ja),
            new LangOption("ko-KR", "KO", "한국어", R.string.dialogue_lang_ko),
            new LangOption("es-ES", "ES", "Español", R.string.dialogue_lang_es),
            new LangOption("de-DE", "DE", "Deutsch", R.string.dialogue_lang_de),
            new LangOption("fr-FR", "FR", "Français", R.string.dialogue_lang_fr),
            new LangOption("tr-TR", "TR", "Türkçe", R.string.dialogue_lang_tr)
    );

    /** A concrete installed model that can serve one speaker side. */
    static final class InstalledModel {
        final String key;
        final String name;
        final String fileName;
        final boolean streaming;
        final String languages;

        InstalledModel(String key, String name, String fileName, boolean streaming, String languages) {
            this.key = key;
            this.name = name;
            this.fileName = fileName;
            this.streaming = streaming;
            this.languages = languages == null ? "" : languages;
        }
    }

    private DialogueSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String getLangA(Context context) {
        return prefs(context).getString(KEY_LANG_A, DEFAULT_LANG_A);
    }

    static String getLangB(Context context) {
        return prefs(context).getString(KEY_LANG_B, DEFAULT_LANG_B);
    }

    static void setLangA(Context context, String tag) {
        prefs(context).edit().putString(KEY_LANG_A, tag).apply();
    }

    static void setLangB(Context context, String tag) {
        prefs(context).edit().putString(KEY_LANG_B, tag).apply();
    }

    static String getPreferredModelA(Context context) {
        return prefs(context).getString(KEY_MODEL_A, MODEL_AUTO);
    }

    static String getPreferredModelB(Context context) {
        return prefs(context).getString(KEY_MODEL_B, MODEL_AUTO);
    }

    static void setPreferredModelA(Context context, String key) {
        prefs(context).edit().putString(KEY_MODEL_A, key == null ? MODEL_AUTO : key).apply();
    }

    static void setPreferredModelB(Context context, String key) {
        prefs(context).edit().putString(KEY_MODEL_B, key == null ? MODEL_AUTO : key).apply();
    }

    static boolean isFaceToFace(Context context) {
        return prefs(context).getBoolean(KEY_FACE_TO_FACE, false);
    }

    static void setFaceToFace(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_FACE_TO_FACE, enabled).apply();
    }

    static boolean isAutoSpeak(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_SPEAK, false);
    }

    static void setAutoSpeak(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_AUTO_SPEAK, enabled).apply();
    }

    /**
     * Explicit local-only recognition mode ("Recognize without translation").
     * Persisted until the user explicitly turns translation back on.
     */
    static boolean isOfflineOnly(Context context) {
        return prefs(context).getBoolean(KEY_OFFLINE_ONLY, false);
    }

    static void setOfflineOnly(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_OFFLINE_ONLY, enabled).apply();
    }

    /** Catalog filter tab matching a dialogue language (used for direct 1-tap download jump). */
    static String catalogFilterForLanguage(String langTag) {
        if ("ru-RU".equals(langTag)) return ModelCatalog.FILTER_RU;
        if ("en-US".equals(langTag)) return ModelCatalog.FILTER_EN;
        if ("zh-CN".equals(langTag) || "yue-HK".equals(langTag)
                || "ja-JP".equals(langTag) || "ko-KR".equals(langTag)) {
            return ModelCatalog.FILTER_ASIA;
        }
        return ModelCatalog.FILTER_MULTI;
    }

    /** Recommends the lightest high-value downloadable model when not installed yet. */
    static ModelCatalog.Entry recommendedDownload(
            List<ModelCatalog.Entry> catalog,
            List<InstalledModel> installed,
            String langTag
    ) {
        if (catalog == null) return null;
        String wantedId;
        if ("zh-CN".equals(langTag) || "yue-HK".equals(langTag)
                || "ja-JP".equals(langTag) || "ko-KR".equals(langTag)) {
            wantedId = "sensevoice-small";
        } else if ("en-US".equals(langTag)) {
            wantedId = "parakeet-tdt-110m";
        } else if ("ru-RU".equals(langTag)) {
            wantedId = "gigaam-v4-stream-320-int8";
        } else {
            wantedId = "qwen3-asr-0.6b";
        }
        for (ModelCatalog.Entry entry : catalog) {
            if (!entry.offerDownload || !wantedId.equals(entry.id)) continue;
            boolean already = false;
            if (installed != null) {
                for (InstalledModel m : installed) {
                    if (entry.isStreaming() ? m.streaming : entry.file.equals(m.fileName)) {
                        already = true;
                        break;
                    }
                }
            }
            if (!already) return entry;
        }
        return null;
    }

    static LangOption languageFor(String tag) {
        for (LangOption opt : LANGUAGES) {
            if (opt.tag.equals(tag)) return opt;
        }
        return LANGUAGES.get(0);
    }

    static String nativeName(String tag) {
        return languageFor(tag).nativeLabel;
    }

    /**
     * Returns the display name of {@code selfTag} written in {@code targetLangTag}'s
     * language (e.g. "俄语" for Russian when paired with Chinese, or "Китайский"
     * for Chinese when paired with Russian), so both speakers immediately recognize
     * both buttons.
     */
    static String translatedName(String selfTag, String targetLangTag) {
        if (selfTag == null || targetLangTag == null || selfTag.equals(targetLangTag)) {
            return "";
        }
        Locale selfLocale = DialogueTts.resolveLocale(selfTag);
        Locale targetLocale = DialogueTts.resolveLocale(targetLangTag);
        String name = selfLocale.getDisplayLanguage(targetLocale);
        if (name == null) return "";
        name = name.trim();
        if (name.isEmpty() || name.equalsIgnoreCase(nativeName(selfTag))) {
            return "";
        }
        return capitalizeFirst(name, targetLocale);
    }

    private static String capitalizeFirst(String text, Locale locale) {
        if (text == null || text.isEmpty()) return "";
        int firstCp = text.codePointAt(0);
        int charCount = Character.charCount(firstCp);
        String head = text.substring(0, charCount).toUpperCase(locale);
        return head + text.substring(charCount);
    }

    static String buttonLabel(Context context, String tag) {
        LangOption opt = languageFor(tag);
        String localized = context.getString(opt.ruNameRes);
        if (opt.nativeLabel.equalsIgnoreCase(localized)) {
            return localized;
        }
        return opt.nativeLabel + " · " + localized;
    }

    static String shortCode(String tag) {
        return languageFor(tag).shortCode;
    }

    /** Lists all currently installed local speech models (streaming + offline + imported). */
    static List<InstalledModel> listInstalledModels(Context context, List<ModelCatalog.Entry> catalog) {
        List<InstalledModel> out = new ArrayList<>();
        boolean hasRuntime = StreamingSettings.runtimePath(context) != null;
        if (catalog != null) {
            for (ModelCatalog.Entry entry : catalog) {
                boolean streaming = entry.isStreaming();
                if ((streaming || entry.isBundle() || ModelCatalog.ORDINARY_GIGAAM_V4.equals(entry.file))
                        && !hasRuntime) {
                    continue;
                }
                if (ModelStore.isInstalled(context, entry)) {
                    String key = streaming ? MODEL_STREAMING : entry.file;
                    out.add(new InstalledModel(key, entry.name, entry.file, streaming, entry.languages));
                }
            }
        }
        for (String imported : ModelStore.importedModels(context)) {
            boolean already = false;
            for (InstalledModel m : out) {
                if (!m.streaming && imported.equals(m.fileName)) {
                    already = true;
                    break;
                }
            }
            if (!already) {
                out.add(new InstalledModel(imported, imported, imported, false, ""));
            }
        }
        return out;
    }

    /**
     * True when a model with catalog language key {@code languagesKey} actually
     * supports recognizing {@code langTag}. Manually imported GGUF files with an
     * unknown (empty) key are treated as compatible so user imports stay usable.
     */
    static boolean supportsLanguage(String languagesKey, boolean streaming, String langTag) {
        String key = languagesKey == null ? "" : languagesKey;
        if (key.isEmpty() && !streaming) return true; // Custom imported GGUF
        if ("ru-RU".equals(langTag)) {
            return streaming || "ru".equals(key) || "ru-en".equals(key)
                    || "qwen30".equals(key) || "gigaam21".equals(key)
                    || "whisper".equals(key) || "whisper100".equals(key);
        }
        if ("zh-CN".equals(langTag) || "yue-HK".equals(langTag)
                || "ja-JP".equals(langTag) || "ko-KR".equals(langTag)) {
            return "asia".equals(key) || "qwen30".equals(key)
                    || "whisper".equals(key) || "whisper100".equals(key);
        }
        if ("en-US".equals(langTag)) {
            return "en".equals(key) || "ru-en".equals(key) || "asia".equals(key)
                    || "qwen30".equals(key) || "gigaam21".equals(key)
                    || "euro".equals(key) || "nemotron".equals(key)
                    || "whisper".equals(key) || "whisper100".equals(key);
        }
        if ("tr-TR".equals(langTag)) {
            return "qwen30".equals(key) || "gigaam21".equals(key)
                    || "whisper".equals(key) || "whisper100".equals(key);
        }
        // European languages (es-ES, de-DE, fr-FR, etc.)
        return "qwen30".equals(key) || "gigaam21".equals(key) || "euro".equals(key)
                || "whisper".equals(key) || "whisper100".equals(key);
    }

    static boolean hasCompatibleInstalledModel(List<InstalledModel> installed, String langTag) {
        return resolveModel(installed, langTag, MODEL_AUTO) != null;
    }

    /** Installed models that support {@code langTag}, ordered best-first. */
    static List<InstalledModel> compatibleInstalledModels(List<InstalledModel> installed, String langTag) {
        List<InstalledModel> out = new ArrayList<>();
        if (installed == null) return out;
        for (InstalledModel m : installed) {
            if (supportsLanguage(m.languages, m.streaming, langTag)) {
                out.add(m);
            }
        }
        Collections.sort(out, (a, b) -> Integer.compare(
                scoreModelForLanguage(b, langTag), scoreModelForLanguage(a, langTag)));
        return out;
    }

    /** Downloadable catalog models that support {@code langTag} and are not installed yet, best-first. */
    static List<ModelCatalog.Entry> compatibleDownloadableModels(
            List<ModelCatalog.Entry> catalog,
            List<InstalledModel> installed,
            String langTag,
            boolean hasRuntime
    ) {
        List<ModelCatalog.Entry> out = new ArrayList<>();
        if (catalog == null) return out;
        for (ModelCatalog.Entry entry : catalog) {
            if (!entry.offerDownload) continue;
            boolean streaming = entry.isStreaming();
            if ((streaming || entry.isBundle() || ModelCatalog.ORDINARY_GIGAAM_V4.equals(entry.file))
                    && !hasRuntime) {
                continue;
            }
            if (!supportsLanguage(entry.languages, streaming, langTag)) continue;
            boolean already = false;
            if (installed != null) {
                for (InstalledModel m : installed) {
                    if (streaming ? m.streaming : entry.file.equals(m.fileName)) {
                        already = true;
                        break;
                    }
                }
            }
            if (!already) out.add(entry);
        }
        Collections.sort(out, (a, b) -> Integer.compare(
                scoreEntryForLanguage(b, langTag), scoreEntryForLanguage(a, langTag)));
        return out;
    }

    private static int scoreEntryForLanguage(ModelCatalog.Entry entry, String langTag) {
        InstalledModel stub = new InstalledModel(
                entry.isStreaming() ? MODEL_STREAMING : entry.file,
                entry.name, entry.file, entry.isStreaming(), entry.languages);
        return scoreModelForLanguage(stub, langTag);
    }

    /**
     * Picks the explicitly preferred installed model when available and compatible,
     * otherwise picks the strongest compatible installed match for {@code langTag}.
     * Returns {@code null} when no installed model supports {@code langTag}.
     */
    static InstalledModel resolveModel(List<InstalledModel> installed, String langTag, String preferredKey) {
        if (installed == null || installed.isEmpty()) return null;
        if (preferredKey != null && !preferredKey.isEmpty()) {
            for (InstalledModel m : installed) {
                if (preferredKey.equals(m.key) && supportsLanguage(m.languages, m.streaming, langTag)) {
                    return m;
                }
            }
        }
        InstalledModel best = null;
        int bestScore = Integer.MIN_VALUE;
        for (InstalledModel m : installed) {
            if (!supportsLanguage(m.languages, m.streaming, langTag)) continue;
            int score = scoreModelForLanguage(m, langTag);
            if (score > bestScore) {
                bestScore = score;
                best = m;
            }
        }
        return best;
    }

    static int scoreModelForLanguage(InstalledModel m, String langTag) {
        String lang = m.languages == null ? "" : m.languages;
        if ("ru-RU".equals(langTag)) {
            if (m.streaming) return 100; // GigaAM v4 RNN-T: instant streaming + best RU
            if ("ru-en".equals(lang) || "ru".equals(lang)) return 90;
            if ("qwen30".equals(lang)) return 75;
            if ("gigaam21".equals(lang)) return 70;
            if ("whisper100".equals(lang) || "whisper".equals(lang)) return 60;
            return 10;
        }
        if ("zh-CN".equals(langTag) || "yue-HK".equals(langTag)
                || "ja-JP".equals(langTag) || "ko-KR".equals(langTag)) {
            if ("asia".equals(lang)) return 95; // SenseVoice Small: fast & compact
            if ("qwen30".equals(lang)) return 90;
            if ("whisper100".equals(lang) || "whisper".equals(lang)) return 60;
            return m.streaming ? 0 : 15;
        }
        if ("en-US".equals(langTag)) {
            if ("en".equals(lang)) return 95; // Parakeet TDT 110M
            if ("ru-en".equals(lang)) return 85;
            if ("asia".equals(lang)) return 80;
            if ("qwen30".equals(lang)) return 78;
            if ("euro".equals(lang) || "nemotron".equals(lang)) return 75;
            if ("whisper100".equals(lang) || "whisper".equals(lang)) return 65;
            return m.streaming ? 0 : 15;
        }
        if ("qwen30".equals(lang)) return 90;
        if ("gigaam21".equals(lang) || "euro".equals(lang)) return 75;
        if ("whisper100".equals(lang) || "whisper".equals(lang)) return 70;
        return m.streaming ? 0 : 20;
    }

    /**
     * True when alternating between side A and side B requires zero weight
     * reloads from disk: either both sides share the same GGUF model (in-place
     * language switch) or one side uses streaming ONNX while the other uses
     * offline GGUF/ONNX (separate native caches).
     */
    static boolean isZeroReloadPair(InstalledModel a, InstalledModel b) {
        if (a == null || b == null) return false;
        if (a.streaming != b.streaming) return true;
        if (a.key.equals(b.key)) {
            return !ModelCatalog.MULTILINGUAL_V2.equals(a.fileName);
        }
        return false;
    }

    /** Compact summary for the Dialogue top bar pill (e.g. "Qwen3-ASR 0.6B" or "GigaAM + SenseVoice"). */
    static String pairSummary(InstalledModel a, InstalledModel b) {
        if (a == null && b == null) return "";
        if (a == null) return compactName(b.name);
        if (b == null || a.key.equals(b.key)) return compactName(a.name);
        return compactName(a.name) + " + " + compactName(b.name);
    }

    private static String compactName(String name) {
        if (name == null) return "";
        if (name.startsWith("GigaAM v4")) return "GigaAM v4";
        if (name.startsWith("GigaAM Multilingual")) return "GigaAM Multi";
        if (name.startsWith("SenseVoice")) return "SenseVoice";
        if (name.startsWith("Parakeet")) return "Parakeet";
        if (name.startsWith("Qwen3-ASR")) return "Qwen3-ASR";
        return name;
    }
}
