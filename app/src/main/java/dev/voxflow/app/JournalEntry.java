package dev.voxflow.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * One locally stored journal item: a text/voice note, a saved dialogue session,
 * or a voice recording with transcript, optional AI summary, tasks, and audio peaks.
 *
 * <p>All data stays strictly on the device inside {@link JournalStore}.
 */
final class JournalEntry {
    static final String KIND_NOTE = "note";
    static final String KIND_DIALOGUE = "dialogue";
    static final String KIND_RECORDING = "recording";

    final long id;
    final String kind;
    final String title;
    final String body;
    final String summary;
    final String summaryTemplate;
    final String audioPath;
    final long audioSizeBytes;
    final long durationMs;
    final String langA;
    final String langB;
    final String modelName;
    final int turnCount;
    final String turnsJson;
    final String marksJson;
    final String speakersJson;
    final long createdAt;
    final long updatedAt;
    final int revision;
    final boolean hasExplicitTitle;
    final long deletedAt;
    final long deleteDeadlineAt;
    final String tasksJson;
    final String peaksJson;

    JournalEntry(long id, String kind, String title, String body,
                 String summary, String summaryTemplate,
                 String audioPath, long audioSizeBytes, long durationMs,
                 String langA, String langB, String modelName,
                 int turnCount, String turnsJson, String marksJson,
                 long createdAt, long updatedAt) {
        this(id, kind, title, body, summary, summaryTemplate,
                audioPath, audioSizeBytes, durationMs, langA, langB, modelName,
                turnCount, turnsJson, marksJson, "", createdAt, updatedAt,
                1, true, 0L, 0L, "", "");
    }

    JournalEntry(long id, String kind, String title, String body,
                 String summary, String summaryTemplate,
                 String audioPath, long audioSizeBytes, long durationMs,
                 String langA, String langB, String modelName,
                 int turnCount, String turnsJson, String marksJson, String speakersJson,
                 long createdAt, long updatedAt) {
        this(id, kind, title, body, summary, summaryTemplate,
                audioPath, audioSizeBytes, durationMs, langA, langB, modelName,
                turnCount, turnsJson, marksJson, speakersJson, createdAt, updatedAt,
                1, true, 0L, 0L, "", "");
    }

    JournalEntry(long id, String kind, String title, String body,
                 String summary, String summaryTemplate,
                 String audioPath, long audioSizeBytes, long durationMs,
                 String langA, String langB, String modelName,
                 int turnCount, String turnsJson, String marksJson, String speakersJson,
                 long createdAt, long updatedAt,
                 int revision, boolean hasExplicitTitle,
                 long deletedAt, long deleteDeadlineAt,
                 String tasksJson, String peaksJson) {
        this.id = id;
        this.kind = kind == null ? KIND_NOTE : kind;
        this.title = title == null ? "" : title;
        this.body = body == null ? "" : body;
        this.summary = summary == null ? "" : summary;
        this.summaryTemplate = summaryTemplate == null ? "" : summaryTemplate;
        this.audioPath = audioPath;
        this.audioSizeBytes = Math.max(0L, audioSizeBytes);
        this.durationMs = Math.max(0L, durationMs);
        this.langA = langA == null ? "" : langA;
        this.langB = langB == null ? "" : langB;
        this.modelName = modelName == null ? "" : modelName;
        this.turnCount = Math.max(0, turnCount);
        this.turnsJson = turnsJson == null ? "" : turnsJson;
        this.marksJson = marksJson == null ? "" : marksJson;
        this.speakersJson = speakersJson == null ? "" : speakersJson;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.revision = Math.max(1, revision);
        this.hasExplicitTitle = hasExplicitTitle;
        this.deletedAt = Math.max(0L, deletedAt);
        this.deleteDeadlineAt = Math.max(0L, deleteDeadlineAt);
        this.tasksJson = tasksJson == null ? "" : tasksJson;
        this.peaksJson = peaksJson == null ? "" : peaksJson;
    }

    boolean isNote() {
        return KIND_NOTE.equals(kind);
    }

    boolean isDialogue() {
        return KIND_DIALOGUE.equals(kind);
    }

    boolean isRecording() {
        return KIND_RECORDING.equals(kind);
    }

    boolean hasAudio() {
        return audioPath != null && !audioPath.trim().isEmpty();
    }

    boolean isDeleted() {
        return deletedAt > 0L;
    }

    List<DialogueTurn> parseTurns() {
        return decodeTurns(turnsJson);
    }

    float[] parsePeaks() {
        return decodePeaks(peaksJson);
    }

    static String encodePeaks(float[] peaks) {
        if (peaks == null || peaks.length == 0) return "";
        JSONArray arr = new JSONArray();
        for (float p : peaks) {
            int clamped = Math.max(0, Math.min(100, Math.round(p * 100f)));
            arr.put(clamped);
        }
        return arr.toString();
    }

    static float[] decodePeaks(String json) {
        if (json == null || json.trim().isEmpty()) return new float[0];
        try {
            JSONArray arr = new JSONArray(json);
            float[] out = new float[arr.length()];
            for (int i = 0; i < arr.length(); i++) {
                out[i] = Math.max(0f, Math.min(1f, arr.optInt(i, 0) / 100f));
            }
            return out;
        } catch (JSONException ignored) {
            return new float[0];
        }
    }

    /**
     * Derives a concise display title when the user leaves the title field blank.
     */
    static String deriveNoteTitle(String explicitTitle, String body, String fallback) {
        String trimmedTitle = explicitTitle == null ? "" : explicitTitle.trim();
        if (!trimmedTitle.isEmpty()) return trimmedTitle;
        if (body != null) {
            for (String rawLine : body.split("\\r?\\n")) {
                String line = JournalMarkdownFormatter.stripForPreview(rawLine).trim();
                if (!line.isEmpty()) {
                    if (line.length() > 64) {
                        return line.substring(0, 61).trim() + "...";
                    }
                    return line;
                }
            }
        }
        return fallback == null ? "" : fallback;
    }

    /**
     * Builds a clean, non-glued preview snippet for the journal list card.
     * Keeps prose separated from checklist items so tasks and paragraphs never
     * merge into one flat line. Returns empty if the body only duplicates title.
     */
    static String buildSnippet(String title, String body) {
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) return "";
        String trimmedTitle = JournalMarkdownFormatter.stripForPreview(title == null ? "" : title).trim();
        List<String> proseLines = new ArrayList<>();
        List<String> taskLines = new ArrayList<>();
        for (String rawLine : text.split("\\r?\\n")) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("```")) continue;
            boolean isTask = trimmed.matches("^[-*+]\\s+\\[[ xX]\\]\\s+.*");
            String clean = JournalMarkdownFormatter.stripForPreview(trimmed).trim();
            if (clean.isEmpty()) continue;
            if (!trimmedTitle.isEmpty() && clean.equalsIgnoreCase(trimmedTitle)) {
                continue;
            }
            if (isTask) {
                if (taskLines.size() < 2) taskLines.add(clean);
            } else {
                // Skip bare H2 headings when prose follows, or keep clean heading text if needed.
                if (trimmed.startsWith("#")) continue;
                if (proseLines.size() < 2) proseLines.add(clean);
            }
        }
        List<String> chosen = !proseLines.isEmpty() ? proseLines : taskLines;
        if (chosen.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chosen.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(chosen.get(i));
        }
        String out = sb.toString().trim();
        if (out.length() > 160) {
            return out.substring(0, 157).trim() + "...";
        }
        return out;
    }

    static String encodeTurns(List<DialogueTurn> turns) {
        JSONArray array = new JSONArray();
        if (turns == null) return array.toString();
        for (DialogueTurn turn : turns) {
            if (turn == null) continue;
            JSONObject obj = new JSONObject();
            try {
                obj.put("id", turn.id);
                obj.put("fromSideA", turn.fromSideA);
                obj.put("sourceLang", turn.sourceLang == null ? "" : turn.sourceLang);
                obj.put("targetLang", turn.targetLang == null ? "" : turn.targetLang);
                obj.put("originalText", turn.originalText == null ? "" : turn.originalText);
                obj.put("translatedText", turn.translatedText == null ? "" : turn.translatedText);
                if (turn.translationError != null) {
                    obj.put("translationError", turn.translationError);
                }
                if (turn.localOnly) {
                    obj.put("localOnly", true);
                }
                array.put(obj);
            } catch (JSONException ignored) {
            }
        }
        return array.toString();
    }

    static List<DialogueTurn> decodeTurns(String json) {
        List<DialogueTurn> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj == null) continue;
                int id = obj.optInt("id", i + 1);
                boolean fromSideA = obj.optBoolean("fromSideA", true);
                String src = obj.optString("sourceLang", DialogueSettings.DEFAULT_LANG_A);
                String dst = obj.optString("targetLang", DialogueSettings.DEFAULT_LANG_B);
                String orig = obj.optString("originalText", "");
                DialogueTurn turn = new DialogueTurn(id, fromSideA, src, dst, orig);
                turn.translatedText = obj.optString("translatedText", "");
                if (obj.has("translationError") && !obj.isNull("translationError")) {
                    turn.translationError = obj.optString("translationError", null);
                }
                turn.localOnly = obj.optBoolean("localOnly", false);
                out.add(turn);
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    /**
     * Plain-text representation used both for Copy / Share actions and search.
     */
    static String formatDialoguePlainText(String title, List<DialogueTurn> turns) {
        StringBuilder sb = new StringBuilder();
        if (title != null && !title.trim().isEmpty()) {
            sb.append(title.trim()).append("\n\n");
        }
        if (turns != null) {
            for (int i = 0; i < turns.size(); i++) {
                DialogueTurn turn = turns.get(i);
                if (turn == null) continue;
                String srcCode = DialogueSettings.shortCode(turn.sourceLang);
                String dstCode = DialogueSettings.shortCode(turn.targetLang);
                String orig = turn.originalText == null ? "" : turn.originalText.trim();
                String trans = turn.translatedText == null ? "" : turn.translatedText.trim();
                if (!orig.isEmpty()) {
                    sb.append("[").append(srcCode).append("] ").append(orig);
                }
                if (!trans.isEmpty()) {
                    if (!orig.isEmpty()) sb.append("\n");
                    sb.append("[").append(dstCode).append("] ").append(trans);
                }
                if (i + 1 < turns.size()) sb.append("\n\n");
            }
        }
        return sb.toString().trim();
    }

    /**
     * Collects distinct language codes actually used across all turns of a dialogue,
     * falling back to {@code langA}/{@code langB} if turns are empty.
     */
    static List<String> distinctLanguageTags(String langA, String langB, List<DialogueTurn> turns) {
        Set<String> tags = new LinkedHashSet<>();
        if (turns != null) {
            for (DialogueTurn t : turns) {
                if (t == null) continue;
                if (t.sourceLang != null && !t.sourceLang.trim().isEmpty()) {
                    tags.add(t.sourceLang.trim());
                }
                if (t.targetLang != null && !t.targetLang.trim().isEmpty()) {
                    tags.add(t.targetLang.trim());
                }
            }
        }
        if (tags.isEmpty()) {
            if (langA != null && !langA.trim().isEmpty()) tags.add(langA.trim());
            if (langB != null && !langB.trim().isEmpty()) tags.add(langB.trim());
        }
        return new ArrayList<>(tags);
    }

    /**
     * Returns searchable language names (Russian, English, native, and short codes)
     * for every language actually spoken or translated in a dialogue.
     */
    static String buildDialogueLanguageSearchText(String langA, String langB, List<DialogueTurn> turns) {
        List<String> tags = distinctLanguageTags(langA, langB, turns);
        if (tags.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String tag : tags) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(DialogueSettings.shortCode(tag));
            sb.append(' ').append(tag);
            String ruName = languageSearchNameRu(tag);
            if (!ruName.isEmpty()) sb.append(' ').append(ruName);
            String enName = languageSearchNameEn(tag);
            if (!enName.isEmpty()) sb.append(' ').append(enName);
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static String languageSearchNameRu(String tag) {
        if (tag == null) return "";
        String base = tag.toLowerCase(Locale.ROOT);
        if (base.startsWith("ru")) return "русский";
        if (base.startsWith("en")) return "английский";
        if (base.startsWith("zh")) return "китайский";
        if (base.startsWith("yue")) return "кантонский китайский";
        if (base.startsWith("es")) return "испанский";
        if (base.startsWith("de")) return "немецкий";
        if (base.startsWith("fr")) return "французский";
        if (base.startsWith("it")) return "итальянский";
        if (base.startsWith("pt")) return "португальский";
        if (base.startsWith("tr")) return "турецкий";
        if (base.startsWith("ja")) return "японский";
        if (base.startsWith("ko")) return "корейский";
        if (base.startsWith("ar")) return "арабский";
        if (base.startsWith("pl")) return "польский";
        if (base.startsWith("uk")) return "украинский";
        if (base.startsWith("kk")) return "казахский";
        if (base.startsWith("vi")) return "вьетнамский";
        if (base.startsWith("th")) return "тайский";
        if (base.startsWith("hi")) return "хинди";
        return "";
    }

    private static String languageSearchNameEn(String tag) {
        if (tag == null) return "";
        String base = tag.toLowerCase(Locale.ROOT);
        if (base.startsWith("ru")) return "russian";
        if (base.startsWith("en")) return "english";
        if (base.startsWith("zh")) return "chinese mandarin";
        if (base.startsWith("yue")) return "cantonese chinese";
        if (base.startsWith("es")) return "spanish";
        if (base.startsWith("de")) return "german";
        if (base.startsWith("fr")) return "french";
        if (base.startsWith("it")) return "italian";
        if (base.startsWith("pt")) return "portuguese";
        if (base.startsWith("tr")) return "turkish";
        if (base.startsWith("ja")) return "japanese";
        if (base.startsWith("ko")) return "korean";
        if (base.startsWith("ar")) return "arabic";
        if (base.startsWith("pl")) return "polish";
        if (base.startsWith("uk")) return "ukrainian";
        if (base.startsWith("kk")) return "kazakh";
        if (base.startsWith("vi")) return "vietnamese";
        if (base.startsWith("th")) return "thai";
        if (base.startsWith("hi")) return "hindi";
        return "";
    }

    /**
     * Returns true when {@code title} matches the exact auto-generated language-pair
     * title produced by {@link DialogueActivity} for {@code langA}/{@code langB}
     * (e.g. "Диалог RU ⇄ EN" or "Dialogue RU ⇄ EN"), preserving manual titles verbatim.
     */
    static boolean isAutoDialogueTitle(String title, String langA, String langB) {
        if (title == null) return true;
        String t = title.trim();
        if (t.isEmpty()) return true;
        String codeA = DialogueSettings.shortCode(langA);
        String codeB = DialogueSettings.shortCode(langB);
        String pair = codeA + " \u21C4 " + codeB;
        String revPair = codeB + " \u21C4 " + codeA;
        return t.equals("Диалог " + pair)
                || t.equals("Dialogue " + pair)
                || t.equals("Диалог " + revPair)
                || t.equals("Dialogue " + revPair);
    }

    /**
     * Builds a short 2-line preview of a saved dialogue for the list card.
     */
    static String buildDialoguePreview(List<DialogueTurn> turns) {
        if (turns == null || turns.isEmpty()) return "";
        for (int i = turns.size() - 1; i >= 0; i--) {
            DialogueTurn turn = turns.get(i);
            if (turn == null) continue;
            String orig = turn.originalText == null ? "" : turn.originalText.trim();
            String trans = turn.translatedText == null ? "" : turn.translatedText.trim();
            if (!orig.isEmpty() && !trans.isEmpty()) {
                return orig + " · " + trans;
            }
            if (!orig.isEmpty()) return orig;
            if (!trans.isEmpty()) return trans;
        }
        return "";
    }
}
