package dev.voxflow.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Local on-device SQLite storage for VoxFlow journal items (text notes, saved
 * dialogue translator sessions, and Stage 2 voice recordings).
 *
 * <p>Uses Android's built-in {@link SQLiteOpenHelper} with zero external
 * dependencies. Nothing is ever synced off the device.
 */
final class JournalStore extends SQLiteOpenHelper {
    private static final String DB_NAME = "voxflow_journal.db";
    private static final int DB_VERSION = 2;
    private static final String TABLE = "entries";
    private static final String TABLE_SPEAKERS = "speaker_profiles";

    private static volatile JournalStore instance;
    private final Context appContext;
    private final boolean mirrorEnabled;

    static JournalStore get(Context context) {
        if (instance == null) {
            synchronized (JournalStore.class) {
                if (instance == null) {
                    instance = new JournalStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    /** Package-private constructor for isolated instrumentation tests. */
    JournalStore(Context context, String dbName) {
        super(context.getApplicationContext(), dbName, null, DB_VERSION);
        this.appContext = context.getApplicationContext();
        this.mirrorEnabled = DB_NAME.equals(dbName);
    }

    private JournalStore(Context context) {
        this(context, DB_NAME);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "kind TEXT NOT NULL, "
                + "title TEXT NOT NULL, "
                + "body TEXT NOT NULL, "
                + "summary TEXT NOT NULL DEFAULT '', "
                + "summary_template TEXT NOT NULL DEFAULT '', "
                + "audio_path TEXT, "
                + "audio_size_bytes INTEGER NOT NULL DEFAULT 0, "
                + "duration_ms INTEGER NOT NULL DEFAULT 0, "
                + "lang_a TEXT NOT NULL DEFAULT '', "
                + "lang_b TEXT NOT NULL DEFAULT '', "
                + "model_name TEXT NOT NULL DEFAULT '', "
                + "turn_count INTEGER NOT NULL DEFAULT 0, "
                + "turns_json TEXT NOT NULL DEFAULT '', "
                + "marks_json TEXT NOT NULL DEFAULT '', "
                + "speakers_json TEXT NOT NULL DEFAULT '', "
                + "created_at INTEGER NOT NULL, "
                + "updated_at INTEGER NOT NULL"
                + ")");
        db.execSQL("CREATE INDEX idx_entries_updated ON " + TABLE + " (updated_at DESC)");
        db.execSQL("CREATE INDEX idx_entries_kind ON " + TABLE + " (kind, updated_at DESC)");
        createSpeakersTable(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN speakers_json TEXT NOT NULL DEFAULT ''");
            createSpeakersTable(db);
        }
    }

    private static void createSpeakersTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_SPEAKERS + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "name TEXT NOT NULL, "
                + "embedding_json TEXT NOT NULL, "
                + "sample_count INTEGER NOT NULL DEFAULT 1, "
                + "updated_at INTEGER NOT NULL"
                + ")");
    }

    File recordingsDir() {
        File dir = new File(appContext.getFilesDir(), "recordings");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private void notifyMirrorUpdated(long id) {
        if (!mirrorEnabled || id <= 0 || !MarkdownMirror.isEnabled(appContext)) return;
        MarkdownMirror.syncEntryAsync(appContext, getById(id));
    }

    private void notifyMirrorDeleted(String kind, long id) {
        if (!mirrorEnabled || id <= 0 || !MarkdownMirror.isEnabled(appContext)) return;
        MarkdownMirror.deleteEntryAsync(appContext, kind, id);
    }

    long insertNote(String title, String body) {
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("kind", JournalEntry.KIND_NOTE);
        cv.put("title", title == null ? "" : title.trim());
        cv.put("body", body == null ? "" : body);
        cv.put("created_at", now);
        cv.put("updated_at", now);
        long id = getWritableDatabase().insert(TABLE, null, cv);
        notifyMirrorUpdated(id);
        return id;
    }

    boolean updateNote(long id, String title, String body) {
        if (id <= 0) return false;
        ContentValues cv = new ContentValues();
        cv.put("title", title == null ? "" : title.trim());
        cv.put("body", body == null ? "" : body);
        cv.put("updated_at", System.currentTimeMillis());
        boolean ok = getWritableDatabase().update(TABLE, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
        if (ok) notifyMirrorUpdated(id);
        return ok;
    }

    long insertRecording(String title, String body, String audioFileName,
                         long audioSizeBytes, long durationMs,
                         String modelName, String marksJson) {
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("kind", JournalEntry.KIND_RECORDING);
        cv.put("title", title == null ? "" : title.trim());
        cv.put("body", body == null ? "" : body);
        if (audioFileName != null && !audioFileName.trim().isEmpty()) {
            cv.put("audio_path", new File(audioFileName).getName());
            cv.put("audio_size_bytes", Math.max(0L, audioSizeBytes));
        } else {
            cv.putNull("audio_path");
            cv.put("audio_size_bytes", 0L);
        }
        cv.put("duration_ms", Math.max(0L, durationMs));
        cv.put("model_name", modelName == null ? "" : modelName.trim());
        cv.put("marks_json", marksJson == null ? "" : marksJson);
        cv.put("created_at", now);
        cv.put("updated_at", now);
        long id = getWritableDatabase().insert(TABLE, null, cv);
        notifyMirrorUpdated(id);
        return id;
    }

    boolean updateRecordingTranscript(long id, String title, String body, String modelName) {
        if (id <= 0) return false;
        ContentValues cv = new ContentValues();
        if (title != null) cv.put("title", title.trim());
        cv.put("body", body == null ? "" : body);
        if (modelName != null) cv.put("model_name", modelName.trim());
        cv.put("updated_at", System.currentTimeMillis());
        boolean ok = getWritableDatabase().update(TABLE, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
        if (ok) notifyMirrorUpdated(id);
        return ok;
    }

    boolean updateRecordingMarks(long id, String marksJson) {
        if (id <= 0) return false;
        ContentValues cv = new ContentValues();
        cv.put("marks_json", marksJson == null ? "" : marksJson);
        cv.put("updated_at", System.currentTimeMillis());
        boolean ok = getWritableDatabase().update(TABLE, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
        if (ok) notifyMirrorUpdated(id);
        return ok;
    }

    boolean updateRecordingSpeakers(long id, String speakersJson) {
        if (id <= 0) return false;
        ContentValues cv = new ContentValues();
        cv.put("speakers_json", speakersJson == null ? "" : speakersJson);
        cv.put("updated_at", System.currentTimeMillis());
        boolean ok = getWritableDatabase().update(TABLE, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
        if (ok) notifyMirrorUpdated(id);
        return ok;
    }

    List<SpeakerMatcher.SpeakerProfile> listSpeakerProfiles() {
        List<SpeakerMatcher.SpeakerProfile> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE_SPEAKERS, null, null, null, null, null, "name COLLATE NOCASE ASC, id ASC")) {
            while (c.moveToNext()) {
                out.add(readSpeakerRow(c));
            }
        }
        return out;
    }

    /**
     * Saves a new voice profile or updates an existing profile (by id or case-insensitive name),
     * merging the 192-dim voiceprint centroid with weighted averaging.
     */
    long upsertSpeakerProfile(long existingProfileId, String name, float[] embedding) {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty() || embedding == null || embedding.length == 0) return -1L;
        long now = System.currentTimeMillis();

        SpeakerMatcher.SpeakerProfile target = null;
        if (existingProfileId > 0) {
            target = getSpeakerProfileById(existingProfileId);
        }
        if (target == null) {
            for (SpeakerMatcher.SpeakerProfile p : listSpeakerProfiles()) {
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
            getWritableDatabase().update(TABLE_SPEAKERS, cv, "id = ?", new String[]{String.valueOf(target.id)});
            return target.id;
        }

        ContentValues cv = new ContentValues();
        cv.put("name", cleanName);
        cv.put("embedding_json", SpeakerMatcher.encodeEmbedding(SpeakerMatcher.l2Normalize(embedding)));
        cv.put("sample_count", 1);
        cv.put("updated_at", now);
        return getWritableDatabase().insert(TABLE_SPEAKERS, null, cv);
    }

    SpeakerMatcher.SpeakerProfile getSpeakerProfileById(long id) {
        if (id <= 0) return null;
        try (Cursor c = getReadableDatabase().query(
                TABLE_SPEAKERS, null, "id = ?", new String[]{String.valueOf(id)},
                null, null, null, "1")) {
            if (c.moveToFirst()) return readSpeakerRow(c);
        }
        return null;
    }

    boolean renameSpeakerProfile(long id, String newName) {
        String clean = newName == null ? "" : newName.trim();
        if (id <= 0 || clean.isEmpty()) return false;
        ContentValues cv = new ContentValues();
        cv.put("name", clean);
        cv.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(TABLE_SPEAKERS, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
    }

    boolean deleteSpeakerProfile(long id) {
        if (id <= 0) return false;
        return getWritableDatabase().delete(TABLE_SPEAKERS, "id = ?", new String[]{String.valueOf(id)}) > 0;
    }

    /**
     * Counts how many distinct current recordings each speaker profile participates in,
     * based on confirmed/auto-matched profile IDs or speaker names in {@code speakers_json}.
     */
    java.util.Map<Long, Integer> countRecordingsBySpeakerProfile(List<SpeakerMatcher.SpeakerProfile> profiles) {
        java.util.Map<Long, Integer> counts = new java.util.HashMap<>();
        if (profiles == null || profiles.isEmpty()) return counts;
        for (SpeakerMatcher.SpeakerProfile p : profiles) {
            counts.put(p.id, 0);
        }
        try (Cursor c = getReadableDatabase().query(
                TABLE,
                new String[]{"speakers_json"},
                "kind = ? AND speakers_json != ''",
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

    private static SpeakerMatcher.SpeakerProfile readSpeakerRow(Cursor c) {
        return new SpeakerMatcher.SpeakerProfile(
                c.getLong(c.getColumnIndexOrThrow("id")),
                c.getString(c.getColumnIndexOrThrow("name")),
                SpeakerMatcher.decodeEmbedding(c.getString(c.getColumnIndexOrThrow("embedding_json"))),
                c.getInt(c.getColumnIndexOrThrow("sample_count")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")));
    }

    boolean updateSummary(long id, String summary, String templateLabel) {
        if (id <= 0) return false;
        ContentValues cv = new ContentValues();
        cv.put("summary", summary == null ? "" : summary);
        if (templateLabel != null) {
            cv.put("summary_template", templateLabel.trim());
        }
        cv.put("updated_at", System.currentTimeMillis());
        boolean ok = getWritableDatabase().update(TABLE, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
        if (ok) notifyMirrorUpdated(id);
        return ok;
    }

    File audioFileFor(JournalEntry entry) {
        if (entry == null || !entry.hasAudio()) return null;
        return new File(recordingsDir(), new File(entry.audioPath).getName());
    }

    /**
     * Saves a new dialogue session or updates an existing saved entry when the
     * user saves again or continues a previously saved dialogue.
     */
    long saveDialogue(long existingId, String title, String langA, String langB,
                      List<DialogueTurn> turns) {
        long now = System.currentTimeMillis();
        String safeTitle = title == null ? "" : title.trim();
        String turnsJson = JournalEntry.encodeTurns(turns);
        String searchBody = JournalEntry.formatDialoguePlainText("", turns);
        int count = turns == null ? 0 : turns.size();

        ContentValues cv = new ContentValues();
        cv.put("kind", JournalEntry.KIND_DIALOGUE);
        cv.put("title", safeTitle);
        cv.put("body", searchBody);
        cv.put("lang_a", langA == null ? "" : langA);
        cv.put("lang_b", langB == null ? "" : langB);
        cv.put("turn_count", count);
        cv.put("turns_json", turnsJson);
        cv.put("updated_at", now);

        SQLiteDatabase db = getWritableDatabase();
        if (existingId > 0) {
            int updated = db.update(TABLE, cv, "id = ?", new String[]{String.valueOf(existingId)});
            if (updated > 0) {
                notifyMirrorUpdated(existingId);
                return existingId;
            }
        }
        cv.put("created_at", now);
        long insertedId = db.insert(TABLE, null, cv);
        notifyMirrorUpdated(insertedId);
        return insertedId;
    }

    boolean updateTitle(long id, String title) {
        if (id <= 0) return false;
        ContentValues cv = new ContentValues();
        cv.put("title", title == null ? "" : title.trim());
        cv.put("updated_at", System.currentTimeMillis());
        boolean ok = getWritableDatabase().update(TABLE, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
        if (ok) notifyMirrorUpdated(id);
        return ok;
    }

    JournalEntry getById(long id) {
        if (id <= 0) return null;
        try (Cursor c = getReadableDatabase().query(
                TABLE, null, "id = ?", new String[]{String.valueOf(id)},
                null, null, null, "1")) {
            if (c.moveToFirst()) return readRow(c);
        }
        return null;
    }

    /**
     * Lists entries ordered by most recently updated. Filtering by
     * {@code searchQuery} is performed in Java with case-insensitive Unicode
     * matching so Cyrillic and CJK queries work accurately (SQLite's default
     * LIKE is ASCII-only for case folding).
     */
    List<JournalEntry> list(String kindFilter, String searchQuery) {
        String selection = null;
        String[] args = null;
        if (kindFilter != null && !kindFilter.isEmpty()) {
            selection = "kind = ?";
            args = new String[]{kindFilter};
        }
        String needle = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);
        List<JournalEntry> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE, null, selection, args, null, null, "updated_at DESC, id DESC")) {
            while (c.moveToNext()) {
                JournalEntry entry = readRow(c);
                if (needle.isEmpty() || matchesSearch(entry, needle)) {
                    out.add(entry);
                }
            }
        }
        return out;
    }

    static boolean matchesSearch(JournalEntry entry, String lowerNeedle) {
        if (lowerNeedle == null || lowerNeedle.isEmpty()) return true;
        if (entry.title.toLowerCase(Locale.ROOT).contains(lowerNeedle)) return true;
        if (entry.body.toLowerCase(Locale.ROOT).contains(lowerNeedle)) return true;
        if (entry.summary.toLowerCase(Locale.ROOT).contains(lowerNeedle)) return true;
        return entry.isRecording()
                && SpeakerMatcher.matchesDisplayedSpeakerName(entry.speakersJson, lowerNeedle);
    }

    int countAll() {
        return countByKind(null);
    }

    int countByKind(String kind) {
        String sql = kind == null
                ? "SELECT COUNT(*) FROM " + TABLE
                : "SELECT COUNT(*) FROM " + TABLE + " WHERE kind = ?";
        String[] args = kind == null ? null : new String[]{kind};
        try (Cursor c = getReadableDatabase().rawQuery(sql, args)) {
            if (c.moveToFirst()) return c.getInt(0);
        }
        return 0;
    }

    long totalAudioBytes() {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COALESCE(SUM(audio_size_bytes), 0) FROM " + TABLE, null)) {
            if (c.moveToFirst()) return c.getLong(0);
        }
        return 0L;
    }

    boolean deleteAudioOnly(long id) {
        JournalEntry entry = getById(id);
        if (entry == null) return false;
        deleteAudioFile(entry.audioPath);
        ContentValues cv = new ContentValues();
        cv.putNull("audio_path");
        cv.put("audio_size_bytes", 0L);
        cv.put("updated_at", System.currentTimeMillis());
        boolean ok = getWritableDatabase().update(TABLE, cv, "id = ?", new String[]{String.valueOf(id)}) > 0;
        if (ok) notifyMirrorUpdated(id);
        return ok;
    }

    boolean deleteEntry(long id) {
        JournalEntry entry = getById(id);
        if (entry != null && entry.hasAudio()) {
            deleteAudioFile(entry.audioPath);
        }
        boolean ok = getWritableDatabase().delete(TABLE, "id = ?", new String[]{String.valueOf(id)}) > 0;
        if (ok && entry != null) {
            notifyMirrorDeleted(entry.kind, id);
        }
        return ok;
    }

    private void deleteAudioFile(String audioPath) {
        if (audioPath == null || audioPath.trim().isEmpty()) return;
        File file = new File(recordingsDir(), new File(audioPath).getName());
        if (file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private static JournalEntry readRow(Cursor c) {
        return new JournalEntry(
                c.getLong(c.getColumnIndexOrThrow("id")),
                c.getString(c.getColumnIndexOrThrow("kind")),
                c.getString(c.getColumnIndexOrThrow("title")),
                c.getString(c.getColumnIndexOrThrow("body")),
                c.getString(c.getColumnIndexOrThrow("summary")),
                c.getString(c.getColumnIndexOrThrow("summary_template")),
                c.isNull(c.getColumnIndexOrThrow("audio_path"))
                        ? null : c.getString(c.getColumnIndexOrThrow("audio_path")),
                c.getLong(c.getColumnIndexOrThrow("audio_size_bytes")),
                c.getLong(c.getColumnIndexOrThrow("duration_ms")),
                c.getString(c.getColumnIndexOrThrow("lang_a")),
                c.getString(c.getColumnIndexOrThrow("lang_b")),
                c.getString(c.getColumnIndexOrThrow("model_name")),
                c.getInt(c.getColumnIndexOrThrow("turn_count")),
                c.getString(c.getColumnIndexOrThrow("turns_json")),
                c.getString(c.getColumnIndexOrThrow("marks_json")),
                c.getColumnIndex("speakers_json") >= 0
                        ? c.getString(c.getColumnIndexOrThrow("speakers_json")) : "",
                c.getLong(c.getColumnIndexOrThrow("created_at")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")));
    }
}
