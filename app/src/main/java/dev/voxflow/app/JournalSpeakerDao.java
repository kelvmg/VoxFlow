package dev.voxflow.app;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Package-private DAO extracted from {@link JournalStore} for {@code speaker_profiles}
 * persistence and per-profile recording counts.
 */
final class JournalSpeakerDao {
    private JournalSpeakerDao() {}

    static List<SpeakerMatcher.SpeakerProfile> list(SQLiteOpenHelper dbHelper) {
        List<SpeakerMatcher.SpeakerProfile> out = new ArrayList<>();
        try (Cursor c = dbHelper.getReadableDatabase().query(
                JournalStore.TABLE_SPEAKERS, null, null, null, null, null, "name COLLATE NOCASE ASC, id ASC")) {
            while (c.moveToNext()) {
                out.add(readRow(c));
            }
        }
        return out;
    }

    static long upsert(SQLiteOpenHelper dbHelper, long existingProfileId, String name, float[] embedding) {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty() || embedding == null || embedding.length == 0) return -1L;
        long now = System.currentTimeMillis();

        SpeakerMatcher.SpeakerProfile target = null;
        if (existingProfileId > 0) {
            target = getById(dbHelper, existingProfileId);
        }
        if (target == null) {
            for (SpeakerMatcher.SpeakerProfile p : list(dbHelper)) {
                if (p.name.equalsIgnoreCase(cleanName)) {
                    target = p;
                    break;
                }
            }
        }

        if (target != null) {
            float[] merged = SpeakerMatcher.mergeCentroid(target.embedding, target.sampleCount, embedding);
            ContentValues cv = new ContentValues();
            cv.put("name", cleanName);
            cv.put("embedding_json", SpeakerMatcher.encodeEmbedding(merged));
            cv.put("sample_count", target.sampleCount + 1);
            cv.put("updated_at", now);
            dbHelper.getWritableDatabase().update(
                    JournalStore.TABLE_SPEAKERS, cv, "id = ?", new String[]{String.valueOf(target.id)});
            return target.id;
        }

        ContentValues cv = new ContentValues();
        cv.put("name", cleanName);
        cv.put("embedding_json", SpeakerMatcher.encodeEmbedding(SpeakerMatcher.l2Normalize(embedding)));
        cv.put("sample_count", 1);
        cv.put("updated_at", now);
        return dbHelper.getWritableDatabase().insert(JournalStore.TABLE_SPEAKERS, null, cv);
    }

    static SpeakerMatcher.SpeakerProfile getById(SQLiteOpenHelper dbHelper, long id) {
        if (id <= 0) return null;
        try (Cursor c = dbHelper.getReadableDatabase().query(
                JournalStore.TABLE_SPEAKERS, null, "id = ?", new String[]{String.valueOf(id)},
                null, null, null, "1")) {
            if (c.moveToFirst()) return readRow(c);
        }
        return null;
    }

    static boolean rename(SQLiteOpenHelper dbHelper, long id, String newName) {
        String clean = newName == null ? "" : newName.trim();
        if (id <= 0 || clean.isEmpty()) return false;
        ContentValues cv = new ContentValues();
        cv.put("name", clean);
        cv.put("updated_at", System.currentTimeMillis());
        return dbHelper.getWritableDatabase().update(
                JournalStore.TABLE_SPEAKERS, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
    }

    static boolean delete(SQLiteOpenHelper dbHelper, long id) {
        if (id <= 0) return false;
        return dbHelper.getWritableDatabase().delete(
                JournalStore.TABLE_SPEAKERS, "id = ?", new String[]{String.valueOf(id)}) > 0;
    }

    static Map<Long, Integer> countRecordings(SQLiteOpenHelper dbHelper,
                                              List<SpeakerMatcher.SpeakerProfile> profiles) {
        Map<Long, Integer> counts = new HashMap<>();
        if (profiles == null || profiles.isEmpty()) return counts;
        for (SpeakerMatcher.SpeakerProfile p : profiles) {
            counts.put(p.id, 0);
        }
        try (Cursor c = dbHelper.getReadableDatabase().query(
                JournalStore.TABLE,
                new String[]{"speakers_json"},
                "kind = ? AND speakers_json != '' AND deleted_at = 0",
                new String[]{JournalEntry.KIND_RECORDING},
                null, null, null)) {
            while (c.moveToNext()) {
                List<SpeakerMatcher.RecordingSpeaker> recSpeakers =
                        SpeakerMatcher.decodeRecordingSpeakers(c.getString(0));
                if (recSpeakers.isEmpty()) continue;
                for (SpeakerMatcher.SpeakerProfile p : profiles) {
                    if (SpeakerMatcher.recordingHasSpeaker(recSpeakers, p.id, p.name)) {
                        Integer prev = counts.get(p.id);
                        counts.put(p.id, (prev == null ? 0 : prev) + 1);
                    }
                }
            }
        }
        return counts;
    }

    private static SpeakerMatcher.SpeakerProfile readRow(Cursor c) {
        return new SpeakerMatcher.SpeakerProfile(
                c.getLong(c.getColumnIndexOrThrow("id")),
                c.getString(c.getColumnIndexOrThrow("name")),
                SpeakerMatcher.decodeEmbedding(c.getString(c.getColumnIndexOrThrow("embedding_json"))),
                c.getInt(c.getColumnIndexOrThrow("sample_count")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")));
    }
}
