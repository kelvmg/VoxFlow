package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Local-only learned dictation fixes inspired by Hex's {@code DictationFixes}:
 * observes repeated manual corrections right after voice dictation and automatically
 * fixes recurring recognition mistakes on-device without requiring an AI server.
 *
 * <p>Safety rules:
 * <ul>
 *   <li>A pair becomes active only after at least {@value #MIN_CONFIRMATIONS} identical corrections.</li>
 *   <li>Pure numeric replacements and broad sentence rewrites are ignored.</li>
 *   <li>If a user later keeps the original word or reverts a fix, {@code contradictions} increments
 *       and retires noisy rules automatically.</li>
 *   <li>Every learned rule can be toggled off or deleted in Glossary settings.</li>
 * </ul>
 */
final class DictationFixStore {
    static final int MIN_CONFIRMATIONS = 2;
    static final int MAX_RECORDS = 200;

    private static final String PREFS = "dictation_fixes";
    private static final String KEY_LEARNING_ENABLED = "learning_enabled";
    private static final String KEY_FIXES_JSON = "fixes_json";

    static final class LearnedFix {
        final String heard;
        final String meant;
        final int count;
        final int contradictions;
        final boolean enabled;
        final long updatedAt;

        LearnedFix(String heard, String meant, int count, int contradictions, boolean enabled, long updatedAt) {
            this.heard = heard == null ? "" : heard.trim();
            this.meant = meant == null ? "" : meant.trim();
            this.count = Math.max(0, count);
            this.contradictions = Math.max(0, contradictions);
            this.enabled = enabled;
            this.updatedAt = updatedAt;
        }

        String id() {
            return normalizePhrase(heard) + "->" + normalizePhrase(meant);
        }

        boolean isActive() {
            return enabled && count >= MIN_CONFIRMATIONS && count > contradictions
                    && !heard.isEmpty() && !meant.isEmpty();
        }
    }

    static final class FixCandidate {
        final String heard;
        final String meant;

        FixCandidate(String heard, String meant) {
            this.heard = heard;
            this.meant = meant;
        }
    }

    private DictationFixStore() {}

    // --- Persistence ---

    static boolean isLearningEnabled(Context context) {
        if (context == null) return false;
        return prefs(context).getBoolean(KEY_LEARNING_ENABLED, true);
    }

    static void setLearningEnabled(Context context, boolean enabled) {
        if (context == null) return;
        prefs(context).edit().putBoolean(KEY_LEARNING_ENABLED, enabled).apply();
    }

    static synchronized List<LearnedFix> list(Context context) {
        if (context == null) return Collections.emptyList();
        return decodeJson(prefs(context).getString(KEY_FIXES_JSON, ""));
    }

    static synchronized void saveAll(Context context, List<LearnedFix> fixes) {
        if (context == null) return;
        prefs(context).edit().putString(KEY_FIXES_JSON, encodeJson(fixes)).apply();
    }

    static synchronized void setFixEnabled(Context context, String id, boolean enabled) {
        List<LearnedFix> cur = new ArrayList<>(list(context));
        for (int i = 0; i < cur.size(); i++) {
            LearnedFix f = cur.get(i);
            if (f.id().equals(id)) {
                cur.set(i, new LearnedFix(f.heard, f.meant, f.count, f.contradictions, enabled, f.updatedAt));
                break;
            }
        }
        saveAll(context, cur);
    }

    static synchronized void deleteFix(Context context, String id) {
        List<LearnedFix> cur = new ArrayList<>(list(context));
        cur.removeIf(f -> f.id().equals(id));
        saveAll(context, cur);
    }

    static synchronized String applyToDictation(Context context, String text) {
        if (context == null || text == null || text.isEmpty()) return text;
        if (!isLearningEnabled(context)) return text;
        return applyActiveFixes(text, list(context));
    }

    static synchronized void observeEdit(Context context, String insertedText, String editedText) {
        if (context == null || !isLearningEnabled(context)) return;
        if (insertedText == null || editedText == null) return;
        List<LearnedFix> updated = foldObservation(list(context), insertedText, editedText, System.currentTimeMillis());
        saveAll(context, updated);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // --- Pure-Java Core Logic (JVM-testable) ---

    static List<LearnedFix> foldObservation(List<LearnedFix> existing, String insertedText,
                                            String editedText, long nowMs) {
        List<LearnedFix> list = new ArrayList<>(existing == null ? Collections.emptyList() : existing);
        FixCandidate candidate = extractFix(insertedText, editedText);

        // Track contradictions when user kept an enabled rule's heard phrase untouched or reverted it
        String editedNorm = normalizePhrase(editedText);
        String insertedNorm = normalizePhrase(insertedText);
        if (candidate == null && insertedNorm.equals(editedNorm)) {
            for (int i = 0; i < list.size(); i++) {
                LearnedFix f = list.get(i);
                if (f.enabled && containsWholePhrase(editedNorm, normalizePhrase(f.heard))) {
                    list.set(i, new LearnedFix(f.heard, f.meant, f.count, f.contradictions + 1, f.enabled, f.updatedAt));
                }
            }
            return list;
        }

        if (candidate == null) return list;

        String candHeardKey = normalizePhrase(candidate.heard);
        String candMeantKey = normalizePhrase(candidate.meant);
        boolean merged = false;

        for (int i = 0; i < list.size(); i++) {
            LearnedFix f = list.get(i);
            String fHeardKey = normalizePhrase(f.heard);
            String fMeantKey = normalizePhrase(f.meant);
            if (fHeardKey.equals(candHeardKey) && fMeantKey.equals(candMeantKey)) {
                list.set(i, new LearnedFix(candidate.heard, candidate.meant,
                        f.count + 1, f.contradictions, f.enabled, nowMs));
                merged = true;
            } else if (f.enabled && fHeardKey.equals(candMeantKey) && fMeantKey.equals(candHeardKey)) {
                // Reverse edit contradicts the old rule
                list.set(i, new LearnedFix(f.heard, f.meant, f.count, f.contradictions + 1, f.enabled, f.updatedAt));
            }
        }
        if (!merged) {
            list.add(new LearnedFix(candidate.heard, candidate.meant, 1, 0, true, nowMs));
        }

        list.sort((a, b) -> {
            int actCmp = Boolean.compare(b.isActive(), a.isActive());
            if (actCmp != 0) return actCmp;
            int cntCmp = Integer.compare(b.count, a.count);
            if (cntCmp != 0) return cntCmp;
            return Long.compare(b.updatedAt, a.updatedAt);
        });
        while (list.size() > MAX_RECORDS) {
            list.remove(list.size() - 1);
        }
        return list;
    }

    /**
     * Extracts one conservative word/phrase correction between {@code insertedText} and
     * {@code editedText}, or {@code null} when the edit is too broad, numeric-only, or unchanged.
     */
    static FixCandidate extractFix(String insertedText, String editedText) {
        if (insertedText == null || editedText == null) return null;
        String insTrim = insertedText.trim();
        String edTrim = editedText.trim();
        if (insTrim.isEmpty() || edTrim.isEmpty() || insTrim.equals(edTrim)) return null;

        List<String> a = tokenizeWords(insTrim);
        List<String> b = tokenizeWords(edTrim);
        if (a.isEmpty() || b.isEmpty()) return null;

        int prefix = 0;
        int minLen = Math.min(a.size(), b.size());
        while (prefix < minLen && a.get(prefix).equals(b.get(prefix))) {
            prefix++;
        }

        int suffix = 0;
        while (suffix < (minLen - prefix)
                && a.get(a.size() - 1 - suffix).equals(b.get(b.size() - 1 - suffix))) {
            suffix++;
        }

        int aMid = a.size() - prefix - suffix;
        int bMid = b.size() - prefix - suffix;
        if (aMid <= 0 || bMid <= 0 || aMid > 3 || bMid > 3) return null;

        // For multi-word sentences, require at least one unchanged anchor word if >2 words changed
        if (a.size() >= 4 && (prefix + suffix) == 0) return null;

        String heard = joinRange(a, prefix, a.size() - suffix);
        String meant = joinRange(b, prefix, b.size() - suffix);
        if (heard.length() < 2 || meant.length() < 2) return null;
        if (heard.equals(meant)) return null;
        if (isPureNumeric(heard) && isPureNumeric(meant)) return null;
        return new FixCandidate(heard, meant);
    }

    /** Applies all active learned fixes on whole-word boundaries (longest phrase first). */
    static String applyActiveFixes(String text, List<LearnedFix> fixes) {
        if (text == null || text.isEmpty() || fixes == null || fixes.isEmpty()) return text;
        List<LearnedFix> active = new ArrayList<>();
        for (LearnedFix f : fixes) {
            if (f != null && f.isActive()) active.add(f);
        }
        if (active.isEmpty()) return text;
        active.sort((x, y) -> Integer.compare(y.heard.length(), x.heard.length()));

        String result = text;
        for (LearnedFix fix : active) {
            result = replaceWholePhraseIgnoreCase(result, fix.heard, fix.meant);
        }
        return result;
    }

    private static String replaceWholePhraseIgnoreCase(String text, String needle, String replacement) {
        String lowerText = text.toLowerCase(Locale.ROOT);
        String lowerNeedle = needle.toLowerCase(Locale.ROOT);
        if (lowerNeedle.isEmpty()) return text;
        StringBuilder out = null;
        int searchFrom = 0;
        int nLen = lowerNeedle.length();
        while (searchFrom <= lowerText.length() - nLen) {
            int idx = lowerText.indexOf(lowerNeedle, searchFrom);
            if (idx < 0) break;
            boolean leftOk = idx == 0 || !isWordChar(text.charAt(idx - 1));
            int end = idx + nLen;
            boolean rightOk = end == text.length() || !isWordChar(text.charAt(end));
            if (leftOk && rightOk) {
                if (out == null) out = new StringBuilder(text.length() + 16);
                out.append(text, searchFrom, idx);
                out.append(matchLeadingCase(text.substring(idx, end), replacement));
                searchFrom = end;
            } else {
                if (out != null) out.append(text, searchFrom, idx + 1);
                searchFrom = idx + 1;
            }
        }
        if (out == null) return text;
        out.append(text, searchFrom, text.length());
        return out.toString();
    }

    /**
     * Preserves explicit casing in {@code replacement} (e.g. "VoxFlow", "GigaAM"),
     * and capitalizes sentence-leading lowercase replacements when the source started uppercase.
     */
    private static String matchLeadingCase(String matchedSource, String replacement) {
        if (replacement.isEmpty() || matchedSource.isEmpty()) return replacement;
        for (int i = 0; i < replacement.length(); i++) {
            if (Character.isUpperCase(replacement.charAt(i))) {
                return replacement;
            }
        }
        if (Character.isUpperCase(matchedSource.charAt(0))) {
            return Character.toUpperCase(replacement.charAt(0)) + replacement.substring(1);
        }
        return replacement;
    }

    static List<String> tokenizeWords(String text) {
        List<String> out = new ArrayList<>();
        int start = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean internalJoin = (c == '\'' || c == '\u2019' || c == '-')
                    && start >= 0 && i + 1 < text.length() && isWordChar(text.charAt(i + 1));
            if (isWordChar(c) || internalJoin) {
                if (start < 0) start = i;
            } else if (start >= 0) {
                out.add(text.substring(start, i));
                start = -1;
            }
        }
        if (start >= 0) out.add(text.substring(start));
        return out;
    }

    private static String joinRange(List<String> words, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (i > from) sb.append(' ');
            sb.append(words.get(i));
        }
        return sb.toString();
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || Character.getType(c) == Character.NON_SPACING_MARK;
    }

    private static boolean isPureNumeric(String s) {
        boolean hasDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c)) {
                hasDigit = true;
            } else if (c != ' ' && c != ',' && c != '.' && c != ':' && c != '-') {
                return false;
            }
        }
        return hasDigit;
    }

    static String normalizePhrase(String phrase) {
        if (phrase == null) return "";
        List<String> words = tokenizeWords(phrase);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.size(); i++) {
            if (i > 0) sb.append(' ');
            sb.append(words.get(i).toLowerCase(Locale.ROOT).replace('\u2019', '\''));
        }
        return sb.toString();
    }

    private static boolean containsWholePhrase(String haystackNorm, String needleNorm) {
        if (needleNorm.isEmpty() || haystackNorm.isEmpty()) return false;
        String paddedHay = " " + haystackNorm + " ";
        return paddedHay.contains(" " + needleNorm + " ");
    }

    static String encodeJson(List<LearnedFix> fixes) {
        JSONArray arr = new JSONArray();
        if (fixes != null) {
            for (LearnedFix f : fixes) {
                if (f == null || f.heard.isEmpty() || f.meant.isEmpty()) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("heard", f.heard);
                    o.put("meant", f.meant);
                    o.put("count", f.count);
                    o.put("contradictions", f.contradictions);
                    o.put("enabled", f.enabled);
                    o.put("updatedAt", f.updatedAt);
                    arr.put(o);
                } catch (Exception ignored) {}
            }
        }
        return arr.toString();
    }

    static List<LearnedFix> decodeJson(String json) {
        List<LearnedFix> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String heard = o.optString("heard", "").trim();
                String meant = o.optString("meant", "").trim();
                if (heard.isEmpty() || meant.isEmpty()) continue;
                out.add(new LearnedFix(
                        heard,
                        meant,
                        o.optInt("count", 1),
                        o.optInt("contradictions", 0),
                        o.optBoolean("enabled", true),
                        o.optLong("updatedAt", 0L)));
            }
        } catch (Exception ignored) {}
        return out;
    }
}
