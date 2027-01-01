package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Package-private delegate extracted from {@link JournalStore} for durable pending
 * recording recovery when SQLite insertion fails during stop-and-save.
 */
final class JournalPendingRecovery {
    private static final List<JournalStore.PendingRecording> inMemoryPendingRecovery = new ArrayList<>();

    private JournalPendingRecovery() {}

    static String encode(List<JournalStore.PendingRecording> items) {
        JSONArray arr = new JSONArray();
        if (items != null) {
            for (JournalStore.PendingRecording p : items) {
                if (p == null || p.audioFileName.isEmpty()) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("file", p.audioFileName);
                    o.put("title", p.title);
                    o.put("size", p.audioSizeBytes);
                    o.put("duration", p.durationMs);
                    o.put("model", p.modelName);
                    o.put("marks", p.marksJson);
                    o.put("peaks", p.peaksJson);
                    arr.put(o);
                } catch (Exception ignored) {
                }
            }
        }
        return arr.toString();
    }

    static List<JournalStore.PendingRecording> decode(@Nullable String json) {
        List<JournalStore.PendingRecording> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String file = o.optString("file", "").trim();
                if (file.isEmpty()) continue;
                out.add(new JournalStore.PendingRecording(
                        file,
                        o.optString("title", ""),
                        o.optLong("size", 0L),
                        o.optLong("duration", 0L),
                        o.optString("model", ""),
                        o.optString("marks", ""),
                        o.optString("peaks", "")));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static boolean enqueue(Context context, JournalStore.PendingRecording pending) {
        if (context == null || pending == null || pending.audioFileName.isEmpty()) return false;
        synchronized (JournalStore.class) {
            boolean inMemExists = false;
            for (JournalStore.PendingRecording existing : inMemoryPendingRecovery) {
                if (pending.audioFileName.equals(existing.audioFileName)) {
                    inMemExists = true;
                    break;
                }
            }
            if (!inMemExists) {
                inMemoryPendingRecovery.add(pending);
            }
            SharedPreferences p = context.getApplicationContext()
                    .getSharedPreferences(JournalStore.RECOVERY_PREFS, Context.MODE_PRIVATE);
            List<JournalStore.PendingRecording> list = decode(p.getString(JournalStore.KEY_PENDING_RECORDINGS, ""));
            boolean diskExists = false;
            for (JournalStore.PendingRecording existing : list) {
                if (pending.audioFileName.equals(existing.audioFileName)) {
                    diskExists = true;
                    break;
                }
            }
            if (!diskExists) {
                list.add(pending);
            }
            return p.edit().putString(JournalStore.KEY_PENDING_RECORDINGS, encode(list)).commit();
        }
    }

    static int recover(JournalStore store,
                       Context appContext,
                       @Nullable String activeRecordingFileName,
                       String fallbackTitle) {
        synchronized (JournalStore.class) {
            SharedPreferences p = appContext.getSharedPreferences(JournalStore.RECOVERY_PREFS, Context.MODE_PRIVATE);
            List<JournalStore.PendingRecording> queue = decode(p.getString(JournalStore.KEY_PENDING_RECORDINGS, ""));
            Set<String> seen = new HashSet<>();
            for (JournalStore.PendingRecording item : queue) {
                seen.add(item.audioFileName);
            }
            for (JournalStore.PendingRecording mem : inMemoryPendingRecovery) {
                if (seen.add(mem.audioFileName)) {
                    queue.add(mem);
                }
            }
            if (queue.isEmpty()) return 0;

            List<JournalStore.PendingRecording> remaining = new ArrayList<>();
            int recovered = 0;
            File dir = store.recordingsDir();
            for (JournalStore.PendingRecording item : queue) {
                if (activeRecordingFileName != null && activeRecordingFileName.equals(item.audioFileName)) {
                    remaining.add(item);
                    continue;
                }
                File audioFile = new File(dir, item.audioFileName);
                if (!audioFile.isFile() || audioFile.length() <= 0L) {
                    continue;
                }
                String title = !item.title.isEmpty()
                        ? item.title
                        : (fallbackTitle != null && !fallbackTitle.trim().isEmpty()
                        ? fallbackTitle.trim() : item.audioFileName);
                long id = store.insertRecording(
                        title, "", item.audioFileName, audioFile.length(),
                        item.durationMs, item.modelName, item.marksJson, item.peaksJson);
                if (id > 0) {
                    recovered++;
                } else {
                    remaining.add(item);
                }
            }
            inMemoryPendingRecovery.clear();
            inMemoryPendingRecovery.addAll(remaining);
            p.edit().putString(JournalStore.KEY_PENDING_RECORDINGS, encode(remaining)).commit();
            return recovered;
        }
    }
}
