package dev.voxflow.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * One locally stored journal item: a text/voice note, a saved dialogue session,
 * or (in Stage 2) an audio recording with transcript and optional AI summary.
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

    JournalEntry(long id, String kind, String title, String body,
                 String summary, String summaryTemplate,
                 String audioPath, long audioSizeBytes, long durationMs,
                 String langA, String langB, String modelName,
                 int turnCount, String turnsJson, String marksJson,
                 long createdAt, long updatedAt) {
        this(id, kind, title, body, summary, summaryTemplate,
                audioPath, audioSizeBytes, durationMs, langA, langB, modelName,
                turnCount, turnsJson, marksJson, "", createdAt, updatedAt);
    }

    JournalEntry(long id, String kind, String title, String body,
                 String summary, String summaryTemplate,
                 String audioPath, long audioSizeBytes, long durationMs,
                 String langA, String langB, String modelName,
                 int turnCount, String turnsJson, String marksJson, String speakersJson,
                 long createdAt, long updatedAt) {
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

    List<DialogueTurn> parseTurns() {
        return decodeTurns(turnsJson);
    }

    /**
     * Derives a concise display title when the user leaves the title field blank.
     */
    static String deriveNoteTitle(String explicitTitle, String body, String fallback) {
        String trimmedTitle = explicitTitle == null ? "" : explicitTitle.trim();
        if (!trimmedTitle.isEmpty()) return trimmedTitle;
        if (body != null) {
            for (String rawLine : body.split("\\r?\\n")) {
                String line = rawLine.trim();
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
     * Builds a short preview snippet for the journal list card.
     */
    static String buildSnippet(String title, String body) {
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) return "";
        String normalized = JournalMarkdownFormatter.stripForPreview(text);
        if (normalized.isEmpty()) return "";
        String trimmedTitle = title == null ? "" : title.trim();
        if (!trimmedTitle.isEmpty() && normalized.startsWith(trimmedTitle)) {
            String rest = normalized.substring(trimmedTitle.length()).trim();
            if (!rest.isEmpty()) normalized = rest;
        }
        if (normalized.length() > 160) {
            return normalized.substring(0, 157).trim() + "...";
        }
        return normalized;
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
     * Plain-text representation used both for full-text search inside SQLite
     * and for Copy / Share actions.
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
