package dev.voxflow.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Timestamped bookmark placed by the user during a voice recording session.
 * Persisted inside {@link JournalEntry#marksJson}.
 */
final class RecorderMark {
    final long timeMs;
    String label;

    RecorderMark(long timeMs, String label) {
        this.timeMs = Math.max(0L, timeMs);
        this.label = label == null ? "" : label.trim();
    }

    static String formatTime(long ms) {
        long totalSeconds = Math.max(0L, ms / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.US, "%02d:%02d", minutes, seconds);
    }

    static String formatBytes(long bytes) {
        if (bytes <= 0L) return "0 КБ";
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.getDefault(), "%.0f КБ", Math.max(1.0, kb));
        }
        double mb = kb / 1024.0;
        if (mb < 100.0) {
            return String.format(Locale.getDefault(), "%.1f МБ", mb);
        }
        return String.format(Locale.getDefault(), "%.0f МБ", mb);
    }

    static String encodeList(List<RecorderMark> marks) {
        JSONArray array = new JSONArray();
        if (marks == null) return array.toString();
        for (RecorderMark mark : marks) {
            if (mark == null) continue;
            JSONObject obj = new JSONObject();
            try {
                obj.put("timeMs", mark.timeMs);
                obj.put("label", mark.label == null ? "" : mark.label);
                array.put(obj);
            } catch (JSONException ignored) {
            }
        }
        return array.toString();
    }

    static List<RecorderMark> decodeList(String json) {
        List<RecorderMark> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj == null) continue;
                long timeMs = obj.optLong("timeMs", 0L);
                String label = obj.optString("label", "");
                out.add(new RecorderMark(timeMs, label));
            }
        } catch (JSONException ignored) {
        }
        return out;
    }
}
