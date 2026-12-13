package dev.voxflow.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser and serializer for interactive action items extracted from
 * recording summaries or note Markdown checklists, with stable IDs and timecode
 * validation against recording duration.
 */
final class RecordingTasks {
    private static final Pattern CHECKBOX_LINE =
            Pattern.compile("^\\s*[-*+]\\s+\\[([ xX])\\]\\s+(.+?)\\s*$");
    private static final Pattern TIMECODE_TOKEN =
            Pattern.compile("\\[(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\]");

    static final class TaskItem {
        final String id;
        final String text;
        final boolean done;
        final long timeMs; // -1 if none or outside duration

        TaskItem(String id, String text, boolean done, long timeMs) {
            this.id = id == null ? "" : id;
            this.text = text == null ? "" : text.trim();
            this.done = done;
            this.timeMs = timeMs;
        }

        TaskItem withDone(boolean nextDone) {
            return new TaskItem(id, text, nextDone, timeMs);
        }
    }

    static final class Progress {
        final int done;
        final int total;

        Progress(int done, int total) {
            this.done = done;
            this.total = total;
        }
    }

    private RecordingTasks() {}

    /**
     * CommonMark fenced-code tracker shared by task extraction and selective export.
     * Tracks opening fence character (backtick or tilde) and fence run length (>= 3);
     * a closing fence must use the same character, at least the same length, and no trailing text.
     */
    static final class FenceTracker {
        private char fenceChar = 0;
        private int fenceLen = 0;

        boolean inFence() {
            return fenceChar != 0;
        }

        /** Updates state for {@code line}. Returns true if {@code line} is a fence delimiter itself. */
        boolean consumeLine(String line) {
            if (line == null) return false;
            String trimmed = line.trim();
            if (trimmed.length() < 3) return false;
            char first = trimmed.charAt(0);
            if (first != '`' && first != '~') return false;
            int run = 0;
            while (run < trimmed.length() && trimmed.charAt(run) == first) {
                run++;
            }
            if (run < 3) return false;
            String rest = trimmed.substring(run).trim();
            if (fenceChar == 0) {
                // Backtick info strings cannot contain backticks per CommonMark.
                if (first == '`' && rest.indexOf('`') >= 0) return false;
                fenceChar = first;
                fenceLen = run;
                return true;
            }
            if (first == fenceChar && run >= fenceLen && rest.isEmpty()) {
                fenceChar = 0;
                fenceLen = 0;
                return true;
            }
            return false;
        }
    }

    /**
     * Parses GFM checklist lines ({@code - [ ] ...} / {@code - [x] ...}) from
     * Markdown (skipping fenced code blocks), preserves prior manual checkmarks
     * by stable task ID when {@code existing} is provided, and validates any
     * embedded timecode against {@code durationMs}.
     */
    static List<TaskItem> parseFromMarkdown(String markdown, long durationMs, List<TaskItem> existing) {
        List<TaskItem> out = new ArrayList<>();
        if (markdown == null || markdown.isEmpty()) return out;

        Map<String, Boolean> priorState = new HashMap<>();
        if (existing != null) {
            for (TaskItem item : existing) {
                if (item != null && !item.id.isEmpty()) {
                    priorState.put(item.id, item.done);
                }
            }
        }

        String[] lines = markdown.split("\\r?\\n");
        FenceTracker fence = new FenceTracker();
        Map<String, Integer> seenCounts = new HashMap<>();

        for (String line : lines) {
            if (fence.consumeLine(line)) {
                continue;
            }
            if (fence.inFence()) continue;

            Matcher m = CHECKBOX_LINE.matcher(line);
            if (!m.matches()) continue;
            boolean checkedInMd = !" ".equals(m.group(1));
            String rawText = m.group(2).trim();
            if (rawText.isEmpty()) continue;

            String normKey = rawText.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
            int occurrence = seenCounts.containsKey(normKey) ? seenCounts.get(normKey) + 1 : 0;
            seenCounts.put(normKey, occurrence);

            String id = stableId(normKey + "#" + occurrence);
            boolean done = priorState.containsKey(id) ? Boolean.TRUE.equals(priorState.get(id)) : checkedInMd;
            long timeMs = extractValidTimecodeMs(rawText, durationMs);
            out.add(new TaskItem(id, rawText, done, timeMs));
        }
        return out;
    }

    /**
     * Synchronizes updated task checkmarks back into the summary Markdown so the
     * summary preview, interactive checklist, and exported .md never diverge.
     */
    static String syncCheckmarksIntoMarkdown(String markdown, List<TaskItem> tasks) {
        if (markdown == null || markdown.isEmpty() || tasks == null || tasks.isEmpty()) {
            return markdown == null ? "" : markdown;
        }
        Map<String, Boolean> desired = new HashMap<>();
        for (TaskItem t : tasks) {
            if (t != null && !t.id.isEmpty()) {
                desired.put(t.id, t.done);
            }
        }
        String[] lines = markdown.split("\\r?\\n", -1);
        FenceTracker fence = new FenceTracker();
        Map<String, Integer> seenCounts = new HashMap<>();
        StringBuilder out = new StringBuilder(markdown.length());

        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            String line = lines[i];
            if (fence.consumeLine(line)) {
                out.append(line);
                continue;
            }
            if (fence.inFence()) {
                out.append(line);
                continue;
            }
            Matcher m = CHECKBOX_LINE.matcher(line);
            if (!m.matches()) {
                out.append(line);
                continue;
            }
            String rawText = m.group(2).trim();
            String normKey = rawText.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
            int occurrence = seenCounts.containsKey(normKey) ? seenCounts.get(normKey) + 1 : 0;
            seenCounts.put(normKey, occurrence);
            String id = stableId(normKey + "#" + occurrence);
            if (desired.containsKey(id)) {
                boolean done = Boolean.TRUE.equals(desired.get(id));
                out.append(line.replaceFirst("\\[[ xX]\\]", done ? "[x]" : "[ ]"));
            } else {
                out.append(line);
            }
        }
        return out.toString();
    }

    /**
     * Counts GFM checklist progress directly from any Markdown body (used for note cards).
     */
    static Progress countMarkdownTasks(String markdown) {
        List<TaskItem> items = parseFromMarkdown(markdown, 0L, null);
        int done = 0;
        for (TaskItem item : items) {
            if (item.done) done++;
        }
        return new Progress(done, items.size());
    }

    static long extractValidTimecodeMs(String text, long durationMs) {
        if (text == null || text.isEmpty()) return -1L;
        Matcher m = TIMECODE_TOKEN.matcher(text);
        if (!m.find()) return -1L;
        try {
            long first = Long.parseLong(m.group(1));
            long second = Long.parseLong(m.group(2));
            String thirdStr = m.group(3);
            long ms;
            if (thirdStr != null) {
                long third = Long.parseLong(thirdStr);
                if (second >= 60 || third >= 60) return -1L;
                ms = ((first * 3600L) + (second * 60L) + third) * 1000L;
            } else {
                if (second >= 60) return -1L;
                ms = ((first * 60L) + second) * 1000L;
            }
            if (ms < 0L) return -1L;
            if (durationMs > 0L && ms > durationMs) return -1L;
            return ms;
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    static String encode(List<TaskItem> items) {
        if (items == null || items.isEmpty()) return "";
        JSONArray arr = new JSONArray();
        for (TaskItem item : items) {
            if (item == null || item.text.isEmpty()) continue;
            JSONObject obj = new JSONObject();
            try {
                obj.put("id", item.id);
                obj.put("text", item.text);
                obj.put("done", item.done);
                if (item.timeMs >= 0L) {
                    obj.put("timeMs", item.timeMs);
                }
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        return arr.toString();
    }

    static List<TaskItem> decode(String json) {
        List<TaskItem> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String id = obj.optString("id", "");
                String text = obj.optString("text", "").trim();
                if (text.isEmpty()) continue;
                if (id.isEmpty()) id = stableId(text.toLowerCase(Locale.ROOT) + "#" + i);
                boolean done = obj.optBoolean("done", false);
                long timeMs = obj.has("timeMs") ? obj.optLong("timeMs", -1L) : -1L;
                out.add(new TaskItem(id, text, done, timeMs));
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** Formats tasks as GFM checklist lines for `.md` mirror export. */
    static String formatAsMarkdown(List<TaskItem> items) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            TaskItem item = items.get(i);
            if (item == null || item.text.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(item.done ? "- [x] " : "- [ ] ").append(item.text);
        }
        return sb.toString();
    }

    static List<TaskItem> toggleById(List<TaskItem> items, String taskId) {
        List<TaskItem> out = new ArrayList<>();
        if (items == null) return out;
        for (TaskItem item : items) {
            if (item == null) continue;
            if (item.id.equals(taskId)) {
                out.add(item.withDone(!item.done));
            } else {
                out.add(item);
            }
        }
        return out;
    }

    private static String stableId(String seed) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(seed.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format(Locale.US, "%02x", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(seed.hashCode());
        }
    }
}
