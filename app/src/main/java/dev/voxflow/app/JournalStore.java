package dev.voxflow.app;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Build;
import android.view.accessibility.AccessibilityManager;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local on-device SQLite storage for VoxFlow journal items (text notes, saved
 * dialogue translator sessions, voice recordings), speaker voiceprints,
 * resilient note drafts, and background job tracking.
 *
 * <p>Uses Android's built-in {@link SQLiteOpenHelper} with zero external
 * dependencies. Nothing is ever synced off the device.
 */
final class JournalStore extends SQLiteOpenHelper {
    private static final String DB_NAME = "voxflow_journal.db";
    static final int DB_VERSION = 3;
    private static final String TABLE = "entries";
    private static final String TABLE_SPEAKERS = "speaker_profiles";
    private static final String TABLE_DRAFTS = "note_drafts";
    private static final String TABLE_JOBS = "background_jobs";

    /** Minimum undo window for whole-object deletion (15 seconds). */
    static final long DEFAULT_UNDO_DELETE_MS = 15_000L;

    enum SaveDialogueStatus {
        SAVED,
        UPDATED,
        MISSING_ORIGINAL,
        REVISION_CONFLICT,
        WRITE_FAILED
    }

    enum TranscriptionApplyResult {
        APPLIED,
        REVISION_CONFLICT,
        MISSING_OR_DELETED,
        WRITE_FAILED
    }

    static final class SaveDialogueResult {
        final SaveDialogueStatus status;
        final long entryId;

        SaveDialogueResult(SaveDialogueStatus status, long entryId) {
            this.status = status;
            this.entryId = entryId;
        }

        boolean isOk() {
            return status == SaveDialogueStatus.SAVED || status == SaveDialogueStatus.UPDATED;
        }
    }

    static final class NoteDraft {
        final String draftUuid;
        final long entryId;
        final int baseRevision;
        final String title;
        final boolean hasExplicitTitle;
        final String body;
        final int cursorStart;
        final int cursorEnd;
        final long updatedAt;

        NoteDraft(String draftUuid, long entryId, int baseRevision,
                  String title, boolean hasExplicitTitle, String body,
                  int cursorStart, int cursorEnd, long updatedAt) {
            this.draftUuid = draftUuid == null ? "" : draftUuid;
            this.entryId = Math.max(0L, entryId);
            this.baseRevision = Math.max(0, baseRevision);
            this.title = title == null ? "" : title;
            this.hasExplicitTitle = hasExplicitTitle;
            this.body = body == null ? "" : body;
            this.cursorStart = Math.max(0, cursorStart);
            this.cursorEnd = Math.max(this.cursorStart, cursorEnd);
            this.updatedAt = updatedAt;
        }
    }

    static final class BackgroundJob {
        static final String KIND_TRANSCRIBE = "transcribe";
        static final String KIND_IMPORT = "import";
        static final String KIND_AI_SUMMARY = "ai_summary";
        static final String KIND_AI_NOTE = "ai_note";
        static final String KIND_DIALOGUE_TURN = "dialogue_turn";

        static final String STATUS_QUEUED = "queued";
        static final String STATUS_DIARIZING = "diarizing";
        static final String STATUS_RUNNING = "running";
        static final String STATUS_COMPLETED = "completed";
        static final String STATUS_CANCELLED = "cancelled";
        static final String STATUS_FAILED = "failed";
        static final String STATUS_INTERRUPTED = "interrupted_by_system";

        final String jobId;
        final String kind;
        final long entryId;
        final String draftUuid;
        final int baseRevision;
        final String recipientKey;
        final String status;
        final int progressDone;
        final int progressTotal;
        final String errorMessage;
        final String payloadJson;
        final long createdAt;
        final long updatedAt;

        BackgroundJob(String jobId, String kind, long entryId, String draftUuid,
                      int baseRevision, String recipientKey, String status,
                      int progressDone, int progressTotal, String errorMessage,
                      String payloadJson, long createdAt, long updatedAt) {
            this.jobId = jobId == null ? "" : jobId;
            this.kind = kind == null ? "" : kind;
            this.entryId = entryId;
            this.draftUuid = draftUuid == null ? "" : draftUuid;
            this.baseRevision = baseRevision;
            this.recipientKey = recipientKey == null ? "" : recipientKey;
            this.status = status == null ? STATUS_QUEUED : status;
            this.progressDone = Math.max(0, progressDone);
            this.progressTotal = Math.max(0, progressTotal);
            this.errorMessage = errorMessage == null ? "" : errorMessage;
            this.payloadJson = payloadJson == null ? "" : payloadJson;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        boolean isActive() {
            return STATUS_QUEUED.equals(status)
                    || STATUS_DIARIZING.equals(status)
                    || STATUS_RUNNING.equals(status);
        }

        boolean isInterrupted() {
            return STATUS_INTERRUPTED.equals(status);
        }
    }

    private static volatile JournalStore instance;
    private final Context appContext;
    private final boolean mirrorEnabled;
    private final AtomicBoolean interruptedJobsReconciled = new AtomicBoolean(false);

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

    /**
     * Returns the undo window for whole-object deletion, respecting
     * {@link AccessibilityManager#getRecommendedTimeoutMillis(int, int)} on API 29+
     * and never shorter than 15 seconds.
     */
    static long undoDeleteTimeoutMs(Context context) {
        long base = DEFAULT_UNDO_DELETE_MS;
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                AccessibilityManager am = (AccessibilityManager) context.getSystemService(Context.ACCESSIBILITY_SERVICE);
                if (am != null) {
                    int flags = AccessibilityManager.FLAG_CONTENT_TEXT | AccessibilityManager.FLAG_CONTENT_CONTROLS;
                    int rec = am.getRecommendedTimeoutMillis((int) base, flags);
                    if (rec > base) return rec;
                }
            } catch (RuntimeException ignored) {
            }
        }
        return base;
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
                + "updated_at INTEGER NOT NULL, "
                + "revision INTEGER NOT NULL DEFAULT 1, "
                + "has_explicit_title INTEGER NOT NULL DEFAULT 1, "
                + "deleted_at INTEGER NOT NULL DEFAULT 0, "
                + "delete_deadline_at INTEGER NOT NULL DEFAULT 0, "
                + "tasks_json TEXT NOT NULL DEFAULT '', "
                + "peaks_json TEXT NOT NULL DEFAULT ''"
                + ")");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_updated ON " + TABLE + " (updated_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_kind ON " + TABLE + " (kind, updated_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_deleted ON " + TABLE + " (deleted_at, delete_deadline_at)");
        createSpeakersTable(db);
        createDraftsTable(db);
        createJobsTable(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Idempotent column checks protect against interrupted/retried migrations.
        Set<String> cols = getTableColumns(db, TABLE);
        if (oldVersion < 2) {
            if (!cols.contains("speakers_json")) {
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN speakers_json TEXT NOT NULL DEFAULT ''");
            }
            createSpeakersTable(db);
        }
        if (oldVersion < 3) {
            if (!cols.contains("revision")) {
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN revision INTEGER NOT NULL DEFAULT 1");
            }
            if (!cols.contains("has_explicit_title")) {
                // Existing titles from 0.31.0 are treated as explicit so edits never clobber them.
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN has_explicit_title INTEGER NOT NULL DEFAULT 1");
            }
            if (!cols.contains("deleted_at")) {
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN deleted_at INTEGER NOT NULL DEFAULT 0");
            }
            if (!cols.contains("delete_deadline_at")) {
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN delete_deadline_at INTEGER NOT NULL DEFAULT 0");
            }
            if (!cols.contains("tasks_json")) {
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN tasks_json TEXT NOT NULL DEFAULT ''");
            }
            if (!cols.contains("peaks_json")) {
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN peaks_json TEXT NOT NULL DEFAULT ''");
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_deleted ON " + TABLE + " (deleted_at, delete_deadline_at)");
            createDraftsTable(db);
            createJobsTable(db);
        }
    }

    private static Set<String> getTableColumns(SQLiteDatabase db, String tableName) {
        Set<String> cols = new HashSet<>();
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + tableName + ")", null)) {
            int nameIdx = c.getColumnIndex("name");
            while (c.moveToNext()) {
                if (nameIdx >= 0) cols.add(c.getString(nameIdx));
            }
        }
        return cols;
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

    private static void createDraftsTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_DRAFTS + " ("
                + "draft_uuid TEXT PRIMARY KEY, "
                + "entry_id INTEGER NOT NULL DEFAULT 0, "
                + "base_revision INTEGER NOT NULL DEFAULT 0, "
                + "title TEXT NOT NULL DEFAULT '', "
                + "has_explicit_title INTEGER NOT NULL DEFAULT 0, "
                + "body TEXT NOT NULL DEFAULT '', "
                + "cursor_start INTEGER NOT NULL DEFAULT 0, "
                + "cursor_end INTEGER NOT NULL DEFAULT 0, "
                + "updated_at INTEGER NOT NULL"
                + ")");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_drafts_entry ON " + TABLE_DRAFTS + " (entry_id, updated_at DESC)");
    }

    private static void createJobsTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_JOBS + " ("
                + "job_id TEXT PRIMARY KEY, "
                + "kind TEXT NOT NULL, "
                + "entry_id INTEGER NOT NULL DEFAULT 0, "
                + "draft_uuid TEXT NOT NULL DEFAULT '', "
                + "base_revision INTEGER NOT NULL DEFAULT 0, "
                + "recipient_key TEXT NOT NULL DEFAULT '', "
                + "status TEXT NOT NULL, "
                + "progress_done INTEGER NOT NULL DEFAULT 0, "
                + "progress_total INTEGER NOT NULL DEFAULT 0, "
                + "error_message TEXT NOT NULL DEFAULT '', "
                + "payload_json TEXT NOT NULL DEFAULT '', "
                + "created_at INTEGER NOT NULL, "
                + "updated_at INTEGER NOT NULL"
                + ")");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_jobs_entry ON " + TABLE_JOBS + " (entry_id, updated_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_jobs_status ON " + TABLE_JOBS + " (status, created_at ASC)");
    }

    File recordingsDir() {
        File dir = new File(appContext.getFilesDir(), "recordings");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private static final String RECOVERY_PREFS = "voxflow_pending_recordings";
    private static final String KEY_PENDING_RECORDINGS = "pending_json";

    /**
     * Metadata for a recording whose audio file succeeded on disk but whose
     * initial SQLite insert failed, allowing exact, idempotent recovery without
     * resurrecting deleted files or touching temporary imports.
     */
    static final class PendingRecording {
        final String audioFileName;
        final String title;
        final long audioSizeBytes;
        final long durationMs;
        final String modelName;
        final String marksJson;
        final String peaksJson;

        PendingRecording(String audioFileName, String title, long audioSizeBytes,
                         long durationMs, String modelName, String marksJson, String peaksJson) {
            this.audioFileName = audioFileName == null ? "" : new File(audioFileName).getName();
            this.title = title == null ? "" : title.trim();
            this.audioSizeBytes = Math.max(0L, audioSizeBytes);
            this.durationMs = Math.max(0L, durationMs);
            this.modelName = modelName == null ? "" : modelName.trim();
            this.marksJson = marksJson == null ? "" : marksJson;
            this.peaksJson = peaksJson == null ? "" : peaksJson;
        }
    }

    static String encodePendingRecordings(List<PendingRecording> items) {
        JSONArray arr = new JSONArray();
        if (items != null) {
            for (PendingRecording p : items) {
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

    static List<PendingRecording> decodePendingRecordings(@Nullable String json) {
        List<PendingRecording> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String file = o.optString("file", "").trim();
                if (file.isEmpty()) continue;
                out.add(new PendingRecording(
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

    private static final List<PendingRecording> inMemoryPendingRecovery = new ArrayList<>();

    static boolean enqueuePendingRecordingRecovery(Context context, PendingRecording pending) {
        if (context == null || pending == null || pending.audioFileName.isEmpty()) return false;
        synchronized (JournalStore.class) {
            boolean inMemExists = false;
            for (PendingRecording existing : inMemoryPendingRecovery) {
                if (pending.audioFileName.equals(existing.audioFileName)) {
                    inMemExists = true;
                    break;
                }
            }
            if (!inMemExists) {
                inMemoryPendingRecovery.add(pending);
            }
            SharedPreferences p = context.getApplicationContext()
                    .getSharedPreferences(RECOVERY_PREFS, Context.MODE_PRIVATE);
            List<PendingRecording> list = decodePendingRecordings(p.getString(KEY_PENDING_RECORDINGS, ""));
            boolean diskExists = false;
            for (PendingRecording existing : list) {
                if (pending.audioFileName.equals(existing.audioFileName)) {
                    diskExists = true;
                    break;
                }
            }
            if (!diskExists) {
                list.add(pending);
            }
            return p.edit().putString(KEY_PENDING_RECORDINGS, encodePendingRecordings(list)).commit();
        }
    }

    /**
     * Atomically registers recordings that previously failed SQLite insertion
     * (stored in {@link #RECOVERY_PREFS} and in-memory fallback). Never touches
     * active recordings, temporary {@code imp_*} imports, or deleted files.
     */
    int recoverPendingRecordings(@Nullable String activeRecordingFileName, String fallbackTitle) {
        synchronized (JournalStore.class) {
            SharedPreferences p = appContext.getSharedPreferences(RECOVERY_PREFS, Context.MODE_PRIVATE);
            List<PendingRecording> queue = decodePendingRecordings(p.getString(KEY_PENDING_RECORDINGS, ""));
            Set<String> seen = new HashSet<>();
            for (PendingRecording item : queue) {
                seen.add(item.audioFileName);
            }
            for (PendingRecording mem : inMemoryPendingRecovery) {
                if (seen.add(mem.audioFileName)) {
                    queue.add(mem);
                }
            }
            if (queue.isEmpty()) return 0;

            List<PendingRecording> remaining = new ArrayList<>();
            int recovered = 0;
            File dir = recordingsDir();
            for (PendingRecording item : queue) {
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
                long id = insertRecording(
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
            p.edit().putString(KEY_PENDING_RECORDINGS, encodePendingRecordings(remaining)).commit();
            return recovered;
        }
    }

    private void notifyMirrorUpdated(long id) {
        if (!mirrorEnabled || id <= 0 || !MarkdownMirror.isEnabled(appContext)) return;
        JournalEntry entry = getById(id);
        if (entry != null && !entry.isDeleted()) {
            MarkdownMirror.syncEntryAsync(appContext, entry);
        }
    }

    private void notifyMirrorDeleted(String kind, long id, @Nullable MarkdownMirror.DeleteCallback callback) {
        if (!mirrorEnabled || id <= 0 || !MarkdownMirror.isEnabled(appContext)) {
            if (callback != null) callback.onComplete(MarkdownMirror.DeleteResult.NOT_ENABLED);
            return;
        }
        MarkdownMirror.deleteEntryAsync(appContext, kind, id, callback);
    }

    long insertNote(String title, String body) {
        return insertNote(title, true, body);
    }

    long insertNote(String title, boolean hasExplicitTitle, String body) {
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("kind", JournalEntry.KIND_NOTE);
        cv.put("title", title == null ? "" : title.trim());
        cv.put("has_explicit_title", hasExplicitTitle ? 1 : 0);
        cv.put("body", body == null ? "" : body);
        cv.put("revision", 1);
        cv.put("deleted_at", 0L);
        cv.put("delete_deadline_at", 0L);
        cv.put("created_at", now);
        cv.put("updated_at", now);
        try {
            long id = getWritableDatabase().insert(TABLE, null, cv);
            if (id > 0) notifyMirrorUpdated(id);
            return id;
        } catch (SQLiteException e) {
            return -1L;
        }
    }

    boolean updateNote(long id, String title, String body) {
        return updateNote(id, title, true, body);
    }

    boolean updateNote(long id, String title, boolean hasExplicitTitle, String body) {
        if (id <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            int nextRev = currentRevision(db, id) + 1;
            ContentValues cv = new ContentValues();
            cv.put("title", title == null ? "" : title.trim());
            cv.put("has_explicit_title", hasExplicitTitle ? 1 : 0);
            cv.put("body", body == null ? "" : body);
            cv.put("revision", nextRev);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    /**
     * Atomically updates a note body ONLY when the current DB revision matches
     * {@code expectedRevision} and the entry has not been soft-deleted.
     */
    boolean updateNoteBodyIfRevisionMatches(long id, String title, boolean hasExplicitTitle,
                                            String body, int expectedRevision) {
        if (id <= 0 || expectedRevision <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            if (title != null) {
                cv.put("title", title.trim());
                cv.put("has_explicit_title", hasExplicitTitle ? 1 : 0);
            }
            cv.put("body", body == null ? "" : body);
            cv.put("revision", expectedRevision + 1);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND revision = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id), String.valueOf(expectedRevision)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    long insertRecording(String title, String body, String audioFileName,
                         long audioSizeBytes, long durationMs,
                         String modelName, String marksJson) {
        return insertRecording(title, body, audioFileName, audioSizeBytes, durationMs,
                modelName, marksJson, "");
    }

    long insertRecording(String title, String body, String audioFileName,
                         long audioSizeBytes, long durationMs,
                         String modelName, String marksJson, String peaksJson) {
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("kind", JournalEntry.KIND_RECORDING);
        cv.put("title", title == null ? "" : title.trim());
        cv.put("has_explicit_title", 1);
        cv.put("body", body == null ? "" : body);
        String cleanAudioName = (audioFileName != null && !audioFileName.trim().isEmpty())
                ? new File(audioFileName).getName() : null;
        if (cleanAudioName != null) {
            cv.put("audio_path", cleanAudioName);
            cv.put("audio_size_bytes", Math.max(0L, audioSizeBytes));
        } else {
            cv.putNull("audio_path");
            cv.put("audio_size_bytes", 0L);
        }
        cv.put("duration_ms", Math.max(0L, durationMs));
        cv.put("model_name", modelName == null ? "" : modelName.trim());
        cv.put("marks_json", marksJson == null ? "" : marksJson);
        cv.put("peaks_json", peaksJson == null ? "" : peaksJson);
        cv.put("revision", 1);
        cv.put("deleted_at", 0L);
        cv.put("delete_deadline_at", 0L);
        cv.put("created_at", now);
        cv.put("updated_at", now);
        long id;
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                // Idempotent by audio_path: retries or recovery never duplicate an already-saved file.
                if (cleanAudioName != null) {
                    try (Cursor existing = db.rawQuery(
                            "SELECT id FROM " + TABLE + " WHERE audio_path = ? LIMIT 1",
                            new String[]{cleanAudioName})) {
                        if (existing.moveToFirst()) {
                            long existingId = existing.getLong(0);
                            db.setTransactionSuccessful();
                            return existingId;
                        }
                    }
                }
                id = db.insert(TABLE, null, cv);
                if (id > 0) {
                    db.setTransactionSuccessful();
                }
            } finally {
                db.endTransaction();
            }
        } catch (SQLiteException e) {
            return -1L;
        }
        // Notify mirror outside the SQLite insert try/catch so a mirror read failure
        // can never masquerade as a failed insert and trigger duplicate inserts.
        if (id > 0) {
            try {
                notifyMirrorUpdated(id);
            } catch (RuntimeException ignored) {
            }
        }
        return id;
    }

    boolean updateRecordingTranscript(long id, String title, String body, String modelName) {
        if (id <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            if (title != null) cv.put("title", title.trim());
            cv.put("body", body == null ? "" : body);
            if (modelName != null) cv.put("model_name", modelName.trim());
            cv.put("revision", currentRevision(db, id) + 1);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    boolean updateRecordingMarks(long id, String marksJson) {
        if (id <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("marks_json", marksJson == null ? "" : marksJson);
            cv.put("revision", currentRevision(db, id) + 1);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    boolean updateRecordingSpeakers(long id, String speakersJson) {
        if (id <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("speakers_json", speakersJson == null ? "" : speakersJson);
            cv.put("revision", currentRevision(db, id) + 1);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    boolean updateRecordingTasks(long id, String tasksJson) {
        if (id <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("tasks_json", tasksJson == null ? "" : tasksJson);
            cv.put("revision", currentRevision(db, id) + 1);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    boolean updateRecordingPeaks(long id, String peaksJson) {
        if (id <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("peaks_json", peaksJson == null ? "" : peaksJson);
            return db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
        } catch (SQLiteException e) {
            return false;
        }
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

    Map<Long, Integer> countRecordingsBySpeakerProfile(List<SpeakerMatcher.SpeakerProfile> profiles) {
        Map<Long, Integer> counts = new HashMap<>();
        if (profiles == null || profiles.isEmpty()) return counts;
        for (SpeakerMatcher.SpeakerProfile p : profiles) {
            counts.put(p.id, 0);
        }
        try (Cursor c = getReadableDatabase().query(
                TABLE,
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

    private static SpeakerMatcher.SpeakerProfile readSpeakerRow(Cursor c) {
        return new SpeakerMatcher.SpeakerProfile(
                c.getLong(c.getColumnIndexOrThrow("id")),
                c.getString(c.getColumnIndexOrThrow("name")),
                SpeakerMatcher.decodeEmbedding(c.getString(c.getColumnIndexOrThrow("embedding_json"))),
                c.getInt(c.getColumnIndexOrThrow("sample_count")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")));
    }

    boolean updateSummary(long id, String summary, String templateLabel) {
        return updateSummaryWithTasks(id, summary, templateLabel, null);
    }

    boolean updateSummaryWithTasks(long id, String summary, String templateLabel, @Nullable String tasksJson) {
        if (id <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("summary", summary == null ? "" : summary);
            if (templateLabel != null) {
                cv.put("summary_template", templateLabel.trim());
            }
            if (tasksJson != null) {
                cv.put("tasks_json", tasksJson);
            }
            cv.put("revision", currentRevision(db, id) + 1);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    /**
     * Atomically updates summary + parsed tasks ONLY when DB revision matches {@code expectedRevision}.
     */
    boolean updateSummaryWithTasksIfRevisionMatches(long id, int expectedRevision,
                                                    String summary, String templateLabel,
                                                    @Nullable String tasksJson) {
        if (id <= 0 || expectedRevision <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("summary", summary == null ? "" : summary);
            if (templateLabel != null) {
                cv.put("summary_template", templateLabel.trim());
            }
            if (tasksJson != null) {
                cv.put("tasks_json", tasksJson);
            }
            cv.put("revision", expectedRevision + 1);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND revision = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id), String.valueOf(expectedRevision)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    /**
     * Atomically applies background transcription transcript + speakers inside a single SQLite
     * transaction, verifying that the entry was not deleted or edited since {@code expectedRevision}.
     */
    TranscriptionApplyResult applyTranscriptionIfRevisionMatches(long id, int expectedRevision,
                                                                 String transcript,
                                                                 @Nullable String modelName,
                                                                 @Nullable String speakersJson) {
        return applyTranscriptionAndCompleteJobIfRevisionMatches(
                id, expectedRevision, transcript, modelName, speakersJson, null);
    }

    /**
     * Atomically applies transcription results to {@code entries} and (when
     * {@code jobId} is provided) marks that background job {@code completed} in
     * the same SQLite transaction so the entry body and job status can never
     * diverge on SQLite error or process death.
     */
    TranscriptionApplyResult applyTranscriptionAndCompleteJobIfRevisionMatches(
            long id,
            int expectedRevision,
            String transcript,
            @Nullable String modelName,
            @Nullable String speakersJson,
            @Nullable String jobId) {
        if (id <= 0) return TranscriptionApplyResult.MISSING_OR_DELETED;
        SQLiteDatabase db = null;
        boolean committed = false;
        try {
            db = getWritableDatabase();
            db.beginTransaction();
            int liveRev = -1;
            long liveDeletedAt = 0L;
            try (Cursor c = db.query(TABLE, new String[]{"revision", "deleted_at"},
                    "id = ?", new String[]{String.valueOf(id)}, null, null, null, "1")) {
                if (c.moveToFirst()) {
                    liveRev = c.getInt(0);
                    liveDeletedAt = c.getLong(1);
                }
            }
            if (liveRev < 0 || liveDeletedAt > 0L) {
                return TranscriptionApplyResult.MISSING_OR_DELETED;
            }
            if (expectedRevision > 0 && liveRev != expectedRevision) {
                return TranscriptionApplyResult.REVISION_CONFLICT;
            }
            long now = System.currentTimeMillis();
            ContentValues cv = new ContentValues();
            cv.put("body", transcript == null ? "" : transcript);
            if (modelName != null) {
                cv.put("model_name", modelName);
            }
            if (speakersJson != null) {
                cv.put("speakers_json", speakersJson);
            }
            cv.put("revision", liveRev + 1);
            cv.put("updated_at", now);
            int rows = db.update(TABLE, cv, "id = ? AND revision = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id), String.valueOf(liveRev)});
            if (rows != 1) {
                return TranscriptionApplyResult.REVISION_CONFLICT;
            }
            if (jobId != null && !jobId.isEmpty()) {
                ContentValues jobCv = new ContentValues();
                jobCv.put("status", BackgroundJob.STATUS_COMPLETED);
                jobCv.put("progress_done", 1);
                jobCv.put("progress_total", 1);
                jobCv.put("error_message", "");
                jobCv.put("updated_at", now);
                int jobRows = db.update(TABLE_JOBS, jobCv, "job_id = ?", new String[]{jobId});
                if (jobRows <= 0) {
                    return TranscriptionApplyResult.WRITE_FAILED;
                }
            }
            db.setTransactionSuccessful();
            // Commit explicitly inside try so any SQLite commit failure is caught
            // and returned as WRITE_FAILED rather than swallowed in finally.
            db.endTransaction();
            committed = true;
        } catch (RuntimeException e) {
            if (!committed) {
                return TranscriptionApplyResult.WRITE_FAILED;
            }
        } finally {
            if (!committed && db != null && db.inTransaction()) {
                try {
                    db.endTransaction();
                } catch (RuntimeException ignored) {
                }
            }
        }
        try {
            notifyMirrorUpdated(id);
        } catch (Throwable t) {
            android.util.Log.w("JournalStore", "Mirror sync failed after transcription commit", t);
        }
        return TranscriptionApplyResult.APPLIED;
    }

    File audioFileFor(JournalEntry entry) {
        if (entry == null || !entry.hasAudio()) return null;
        return new File(recordingsDir(), new File(entry.audioPath).getName());
    }

    /**
     * Explicit checked dialogue save: refuses to silently duplicate when updating
     * an {@code existingId} that was deleted unless {@code forceNewCopy} is true.
     */
    SaveDialogueResult saveDialogueChecked(long existingId, String title, String langA, String langB,
                                           List<DialogueTurn> turns, boolean forceNewCopy) {
        long now = System.currentTimeMillis();
        String safeTitle = title == null ? "" : title.trim();
        String turnsJson = JournalEntry.encodeTurns(turns);
        String searchBody = JournalEntry.formatDialoguePlainText("", turns);
        int count = turns == null ? 0 : turns.size();

        ContentValues cv = new ContentValues();
        cv.put("kind", JournalEntry.KIND_DIALOGUE);
        cv.put("title", safeTitle);
        cv.put("has_explicit_title", 1);
        cv.put("body", searchBody);
        cv.put("lang_a", langA == null ? "" : langA);
        cv.put("lang_b", langB == null ? "" : langB);
        cv.put("turn_count", count);
        cv.put("turns_json", turnsJson);
        cv.put("updated_at", now);

        try {
            SQLiteDatabase db = getWritableDatabase();
            if (existingId > 0 && !forceNewCopy) {
                cv.put("revision", currentRevision(db, existingId) + 1);
                int updated = db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                        new String[]{String.valueOf(existingId)});
                if (updated > 0) {
                    notifyMirrorUpdated(existingId);
                    return new SaveDialogueResult(SaveDialogueStatus.UPDATED, existingId);
                }
                return new SaveDialogueResult(SaveDialogueStatus.MISSING_ORIGINAL, -1L);
            }
            cv.put("revision", 1);
            cv.put("deleted_at", 0L);
            cv.put("delete_deadline_at", 0L);
            cv.put("created_at", now);
            long insertedId = db.insert(TABLE, null, cv);
            if (insertedId <= 0) {
                return new SaveDialogueResult(SaveDialogueStatus.WRITE_FAILED, -1L);
            }
            notifyMirrorUpdated(insertedId);
            return new SaveDialogueResult(SaveDialogueStatus.SAVED, insertedId);
        } catch (SQLiteException e) {
            return new SaveDialogueResult(SaveDialogueStatus.WRITE_FAILED, -1L);
        }
    }

    /**
     * Updates an existing dialogue ONLY when its DB revision still equals {@code expectedRevision},
     * preventing late single-phrase retries from overwriting newly added turns.
     */
    SaveDialogueResult saveDialogueIfRevisionMatches(long existingId, int expectedRevision,
                                                     String title, String langA, String langB,
                                                     List<DialogueTurn> turns) {
        if (existingId <= 0 || expectedRevision <= 0) {
            return new SaveDialogueResult(SaveDialogueStatus.MISSING_ORIGINAL, -1L);
        }
        long now = System.currentTimeMillis();
        String safeTitle = title == null ? "" : title.trim();
        String turnsJson = JournalEntry.encodeTurns(turns);
        String searchBody = JournalEntry.formatDialoguePlainText("", turns);
        int count = turns == null ? 0 : turns.size();

        ContentValues cv = new ContentValues();
        cv.put("title", safeTitle);
        cv.put("has_explicit_title", 1);
        cv.put("body", searchBody);
        cv.put("lang_a", langA == null ? "" : langA);
        cv.put("lang_b", langB == null ? "" : langB);
        cv.put("turn_count", count);
        cv.put("turns_json", turnsJson);
        cv.put("revision", expectedRevision + 1);
        cv.put("updated_at", now);

        try {
            SQLiteDatabase db = getWritableDatabase();
            int liveRev = -1;
            long liveDeletedAt = 0L;
            try (Cursor c = db.query(TABLE, new String[]{"revision", "deleted_at"},
                    "id = ?", new String[]{String.valueOf(existingId)}, null, null, null, "1")) {
                if (c.moveToFirst()) {
                    liveRev = c.getInt(0);
                    liveDeletedAt = c.getLong(1);
                }
            }
            if (liveRev < 0 || liveDeletedAt > 0L) {
                return new SaveDialogueResult(SaveDialogueStatus.MISSING_ORIGINAL, -1L);
            }
            if (liveRev != expectedRevision) {
                return new SaveDialogueResult(SaveDialogueStatus.REVISION_CONFLICT, existingId);
            }
            int updated = db.update(TABLE, cv, "id = ? AND revision = ? AND deleted_at = 0",
                    new String[]{String.valueOf(existingId), String.valueOf(expectedRevision)});
            if (updated > 0) {
                notifyMirrorUpdated(existingId);
                return new SaveDialogueResult(SaveDialogueStatus.UPDATED, existingId);
            }
            return new SaveDialogueResult(SaveDialogueStatus.REVISION_CONFLICT, existingId);
        } catch (SQLiteException e) {
            return new SaveDialogueResult(SaveDialogueStatus.WRITE_FAILED, -1L);
        }
    }

    /** Backwards-compatible wrapper used by existing callers and tests. */
    long saveDialogue(long existingId, String title, String langA, String langB,
                      List<DialogueTurn> turns) {
        SaveDialogueResult res = saveDialogueChecked(existingId, title, langA, langB, turns, false);
        if (res.isOk()) return res.entryId;
        if (res.status == SaveDialogueStatus.MISSING_ORIGINAL) {
            SaveDialogueResult fallback = saveDialogueChecked(0L, title, langA, langB, turns, true);
            return fallback.isOk() ? fallback.entryId : -1L;
        }
        return -1L;
    }

    boolean updateTitle(long id, String title) {
        if (id <= 0) return false;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("title", title == null ? "" : title.trim());
            cv.put("has_explicit_title", 1);
            cv.put("revision", currentRevision(db, id) + 1);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    JournalEntry getById(long id) {
        if (id <= 0) return null;
        try (Cursor c = getReadableDatabase().query(
                TABLE, null, "id = ? AND deleted_at = 0", new String[]{String.valueOf(id)},
                null, null, null, "1")) {
            if (c.moveToFirst()) return readRow(c);
        }
        return null;
    }

    JournalEntry getByIdIncludingDeleted(long id) {
        if (id <= 0) return null;
        try (Cursor c = getReadableDatabase().query(
                TABLE, null, "id = ?", new String[]{String.valueOf(id)},
                null, null, null, "1")) {
            if (c.moveToFirst()) return readRow(c);
        }
        return null;
    }

    List<JournalEntry> list(String kindFilter, String searchQuery) {
        String selection = "deleted_at = 0";
        String[] args = null;
        if (kindFilter != null && !kindFilter.isEmpty()) {
            selection = "kind = ? AND deleted_at = 0";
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
        if (entry == null || entry.isDeleted()) return false;
        if (lowerNeedle == null || lowerNeedle.isEmpty()) return true;
        if (entry.title.toLowerCase(Locale.ROOT).contains(lowerNeedle)) return true;
        if (entry.body.toLowerCase(Locale.ROOT).contains(lowerNeedle)) return true;
        if (entry.summary.toLowerCase(Locale.ROOT).contains(lowerNeedle)) return true;
        if (entry.isRecording()) {
            if (SpeakerMatcher.matchesDisplayedSpeakerName(entry.speakersJson, lowerNeedle)) {
                return true;
            }
            for (RecordingTasks.TaskItem item : RecordingTasks.decode(entry.tasksJson)) {
                if (item.text.toLowerCase(Locale.ROOT).contains(lowerNeedle)) return true;
            }
        }
        if (entry.isDialogue()) {
            String langSearch = JournalEntry.buildDialogueLanguageSearchText(
                    entry.langA, entry.langB, entry.parseTurns());
            if (langSearch.contains(lowerNeedle)) return true;
        }
        return false;
    }

    int countAll() {
        return countByKind(null);
    }

    int countByKind(String kind) {
        String sql = kind == null
                ? "SELECT COUNT(*) FROM " + TABLE + " WHERE deleted_at = 0"
                : "SELECT COUNT(*) FROM " + TABLE + " WHERE kind = ? AND deleted_at = 0";
        String[] args = kind == null ? null : new String[]{kind};
        try (Cursor c = getReadableDatabase().rawQuery(sql, args)) {
            if (c.moveToFirst()) return c.getInt(0);
        }
        return 0;
    }

    long totalAudioBytes() {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COALESCE(SUM(audio_size_bytes), 0) FROM " + TABLE + " WHERE deleted_at = 0", null)) {
            if (c.moveToFirst()) return c.getLong(0);
        }
        return 0L;
    }

    /** Irreversible audio-only deletion: preserves transcript, summary, tasks, and marks. */
    boolean deleteAudioOnly(long id) {
        JournalEntry entry = getById(id);
        if (entry == null) return false;
        deleteAudioFile(entry.audioPath);
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.putNull("audio_path");
            cv.put("audio_size_bytes", 0L);
            cv.put("peaks_json", "");
            cv.put("revision", currentRevision(db, id) + 1);
            cv.put("updated_at", System.currentTimeMillis());
            boolean ok = db.update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
            if (ok) notifyMirrorUpdated(id);
            return ok;
        } catch (SQLiteException e) {
            return false;
        }
    }

    /**
     * Soft-deletes a whole entry for the undo window ({@code deadlineAt}).
     * Excludes the item from lists, search, and full Markdown exports while keeping
     * audio and {@code .md} files intact until {@link #finalizeDeletionNow(long)}.
     */
    boolean softDeleteEntry(long id, long deadlineAt) {
        if (id <= 0) return false;
        long now = System.currentTimeMillis();
        long safeDeadline = Math.max(now + 1_000L, deadlineAt);
        try {
            ContentValues cv = new ContentValues();
            cv.put("deleted_at", now);
            cv.put("delete_deadline_at", safeDeadline);
            return getWritableDatabase().update(TABLE, cv, "id = ? AND deleted_at = 0",
                    new String[]{String.valueOf(id)}) > 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    /** Restores a soft-deleted entry within the undo window without triggering any network call. */
    boolean restoreDeletedEntry(long id) {
        if (id <= 0) return false;
        try {
            ContentValues cv = new ContentValues();
            cv.put("deleted_at", 0L);
            cv.put("delete_deadline_at", 0L);
            return getWritableDatabase().update(TABLE, cv, "id = ? AND deleted_at > 0",
                    new String[]{String.valueOf(id)}) > 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    List<JournalEntry> listPendingDeletions() {
        List<JournalEntry> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE, null, "deleted_at > 0", null, null, null, "delete_deadline_at ASC")) {
            while (c.moveToNext()) {
                out.add(readRow(c));
            }
        }
        return out;
    }

    /** Permanently deletes all soft-deleted rows whose deadline has passed. */
    int finalizeExpiredDeletions(long nowMs, @Nullable MarkdownMirror.DeleteCallback perItemCallback) {
        int finalized = 0;
        List<JournalEntry> pending = listPendingDeletions();
        for (JournalEntry entry : pending) {
            if (entry.deleteDeadlineAt <= nowMs) {
                if (finalizeDeletionNow(entry.id, perItemCallback)) {
                    finalized++;
                }
            }
        }
        return finalized;
    }

    boolean finalizeDeletionNow(long id, @Nullable MarkdownMirror.DeleteCallback mirrorCallback) {
        JournalEntry entry = getByIdIncludingDeleted(id);
        if (entry == null) return false;
        try {
            boolean ok = getWritableDatabase().delete(TABLE, "id = ?", new String[]{String.valueOf(id)}) > 0;
            if (!ok) return false;
            deleteDraftForEntry(id);
            if (entry.hasAudio()) {
                deleteAudioFile(entry.audioPath);
            }
            notifyMirrorDeleted(entry.kind, id, mirrorCallback);
            return true;
        } catch (SQLiteException e) {
            return false;
        }
    }

    /** Direct permanent deletion (kept for tests and immediate-finalize callers). */
    boolean deleteEntry(long id) {
        return finalizeDeletionNow(id, null);
    }

    // --- Note Drafts ---

    boolean upsertDraft(NoteDraft draft) {
        if (draft == null || draft.draftUuid.isEmpty()) return false;
        try {
            ContentValues cv = new ContentValues();
            cv.put("draft_uuid", draft.draftUuid);
            cv.put("entry_id", draft.entryId);
            cv.put("base_revision", draft.baseRevision);
            cv.put("title", draft.title);
            cv.put("has_explicit_title", draft.hasExplicitTitle ? 1 : 0);
            cv.put("body", draft.body);
            cv.put("cursor_start", draft.cursorStart);
            cv.put("cursor_end", draft.cursorEnd);
            cv.put("updated_at", draft.updatedAt > 0 ? draft.updatedAt : System.currentTimeMillis());
            return getWritableDatabase().insertWithOnConflict(
                    TABLE_DRAFTS, null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    @Nullable
    NoteDraft getDraftByUuid(String draftUuid) {
        if (draftUuid == null || draftUuid.isEmpty()) return null;
        try (Cursor c = getReadableDatabase().query(
                TABLE_DRAFTS, null, "draft_uuid = ?", new String[]{draftUuid},
                null, null, null, "1")) {
            if (c.moveToFirst()) return readDraftRow(c);
        }
        return null;
    }

    @Nullable
    NoteDraft getDraftByEntryId(long entryId) {
        if (entryId <= 0) return null;
        try (Cursor c = getReadableDatabase().query(
                TABLE_DRAFTS, null, "entry_id = ?", new String[]{String.valueOf(entryId)},
                null, null, "updated_at DESC", "1")) {
            if (c.moveToFirst()) return readDraftRow(c);
        }
        return null;
    }

    /** Returns unsaved drafts for new notes ({@code entry_id == 0}) ordered newest first. */
    List<NoteDraft> listUnsavedNewDrafts() {
        List<NoteDraft> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE_DRAFTS, null, "entry_id = 0", null, null, null, "updated_at DESC")) {
            while (c.moveToNext()) {
                out.add(readDraftRow(c));
            }
        }
        return out;
    }

    boolean deleteDraft(String draftUuid) {
        if (draftUuid == null || draftUuid.isEmpty()) return false;
        try {
            return getWritableDatabase().delete(TABLE_DRAFTS, "draft_uuid = ?", new String[]{draftUuid}) > 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    void deleteDraftForEntry(long entryId) {
        if (entryId <= 0) return;
        try {
            getWritableDatabase().delete(TABLE_DRAFTS, "entry_id = ?", new String[]{String.valueOf(entryId)});
        } catch (SQLiteException ignored) {
        }
    }

    private static NoteDraft readDraftRow(Cursor c) {
        return new NoteDraft(
                c.getString(c.getColumnIndexOrThrow("draft_uuid")),
                c.getLong(c.getColumnIndexOrThrow("entry_id")),
                c.getInt(c.getColumnIndexOrThrow("base_revision")),
                c.getString(c.getColumnIndexOrThrow("title")),
                c.getInt(c.getColumnIndexOrThrow("has_explicit_title")) != 0,
                c.getString(c.getColumnIndexOrThrow("body")),
                c.getInt(c.getColumnIndexOrThrow("cursor_start")),
                c.getInt(c.getColumnIndexOrThrow("cursor_end")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")));
    }

    // --- Background Jobs ---

    boolean upsertJob(BackgroundJob job) {
        if (job == null || job.jobId.isEmpty()) return false;
        if (!reconcileInterruptedJobsOnce()) return false;
        try {
            ContentValues cv = new ContentValues();
            cv.put("job_id", job.jobId);
            cv.put("kind", job.kind);
            cv.put("entry_id", job.entryId);
            cv.put("draft_uuid", job.draftUuid);
            cv.put("base_revision", job.baseRevision);
            cv.put("recipient_key", job.recipientKey);
            cv.put("status", job.status);
            cv.put("progress_done", job.progressDone);
            cv.put("progress_total", job.progressTotal);
            cv.put("error_message", job.errorMessage);
            cv.put("payload_json", job.payloadJson);
            cv.put("created_at", job.createdAt > 0 ? job.createdAt : System.currentTimeMillis());
            cv.put("updated_at", job.updatedAt > 0 ? job.updatedAt : System.currentTimeMillis());
            return getWritableDatabase().insertWithOnConflict(
                    TABLE_JOBS, null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    boolean updateJobState(String jobId, String status, int done, int total, @Nullable String errorMessage) {
        if (jobId == null || jobId.isEmpty()) return false;
        try {
            ContentValues cv = new ContentValues();
            cv.put("status", status);
            cv.put("progress_done", Math.max(0, done));
            cv.put("progress_total", Math.max(0, total));
            if (errorMessage != null) cv.put("error_message", errorMessage);
            cv.put("updated_at", System.currentTimeMillis());
            return getWritableDatabase().update(TABLE_JOBS, cv, "job_id = ?", new String[]{jobId}) > 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    /**
     * Updates non-terminal progress only while the row is still active in SQLite,
     * so a late progress tick can never overwrite an already persisted
     * {@code cancelled}, {@code completed}, or {@code failed} row.
     */
    boolean updateActiveJobProgress(String jobId, String status, int done, int total) {
        if (jobId == null || jobId.isEmpty()) return false;
        try {
            ContentValues cv = new ContentValues();
            cv.put("status", status);
            cv.put("progress_done", Math.max(0, done));
            cv.put("progress_total", Math.max(0, total));
            cv.put("updated_at", System.currentTimeMillis());
            return getWritableDatabase().update(
                    TABLE_JOBS,
                    cv,
                    "job_id = ? AND status IN (?, ?, ?)",
                    new String[]{
                            jobId,
                            BackgroundJob.STATUS_QUEUED,
                            BackgroundJob.STATUS_DIARIZING,
                            BackgroundJob.STATUS_RUNNING
                    }) > 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    @Nullable
    BackgroundJob getJob(String jobId) {
        if (jobId == null || jobId.isEmpty()) return null;
        boolean reconciled = reconcileInterruptedJobsOnce();
        try (Cursor c = getReadableDatabase().query(
                TABLE_JOBS, null, "job_id = ?", new String[]{jobId},
                null, null, null, "1")) {
            if (c.moveToFirst()) {
                return sanitizeUnreconciledJob(readJobRow(c), reconciled);
            }
        } catch (SQLiteException e) {
            return null;
        }
        return null;
    }

    @Nullable
    BackgroundJob getLatestJobForEntry(long entryId, String kind) {
        if (entryId <= 0) return null;
        boolean reconciled = reconcileInterruptedJobsOnce();
        String sel = kind == null ? "entry_id = ?" : "entry_id = ? AND kind = ?";
        String[] args = kind == null
                ? new String[]{String.valueOf(entryId)}
                : new String[]{String.valueOf(entryId), kind};
        try (Cursor c = getReadableDatabase().query(
                TABLE_JOBS, null, sel, args, null, null, "created_at DESC, rowid DESC", "1")) {
            if (c.moveToFirst()) {
                return sanitizeUnreconciledJob(readJobRow(c), reconciled);
            }
        } catch (SQLiteException e) {
            return null;
        }
        return null;
    }

    List<BackgroundJob> listJobsByStatus(String... statuses) {
        List<BackgroundJob> out = new ArrayList<>();
        if (statuses == null || statuses.length == 0) return out;
        boolean reconciled = reconcileInterruptedJobsOnce();
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < statuses.length; i++) {
            if (i > 0) placeholders.append(',');
            placeholders.append('?');
        }
        try (Cursor c = getReadableDatabase().query(
                TABLE_JOBS, null, "status IN (" + placeholders + ")", statuses,
                null, null, "created_at ASC")) {
            while (c.moveToNext()) {
                BackgroundJob row = readJobRow(c);
                // If startup reconciliation failed (transient SQLite write error), never
                // expose stale queued/diarizing/running rows from a prior process as active.
                if (!reconciled && isActiveJobStatus(row.status)) {
                    continue;
                }
                out.add(row);
            }
        } catch (SQLiteException e) {
            return out;
        }
        return out;
    }

    static boolean isActiveJobStatus(String status) {
        return BackgroundJob.STATUS_QUEUED.equals(status)
                || BackgroundJob.STATUS_DIARIZING.equals(status)
                || BackgroundJob.STATUS_RUNNING.equals(status);
    }

    static BackgroundJob sanitizeUnreconciledJob(BackgroundJob job, boolean reconciled) {
        if (job == null || reconciled || !isActiveJobStatus(job.status)) {
            return job;
        }
        return new BackgroundJob(
                job.jobId,
                job.kind,
                job.entryId,
                job.draftUuid,
                job.baseRevision,
                job.recipientKey,
                BackgroundJob.STATUS_INTERRUPTED,
                job.progressDone,
                job.progressTotal,
                job.errorMessage,
                job.payloadJson,
                job.createdAt,
                job.updatedAt);
    }

    /**
     * Ensures stale active jobs from a previous process are marked
     * {@code interrupted_by_system} exactly once, strictly before any new job
     * is inserted or queried in this process. Returns {@code true} once
     * reconciliation succeeded (even if 0 rows changed), or {@code false} on
     * transient SQLite failure so callers refuse to insert a new job until
     * stale rows are reconciled.
     */
    synchronized boolean reconcileInterruptedJobsOnce() {
        if (interruptedJobsReconciled.get()) {
            return true;
        }
        return markActiveJobsInterruptedBySystemInternal(true) >= 0;
    }

    /**
     * Called on process start (or directly in tests): marks any jobs that were
     * left {@code queued}, {@code diarizing}, or {@code running} as
     * {@code interrupted_by_system} so the UI offers explicit "Retry" without
     * auto-replaying network requests.
     */
    synchronized int markActiveJobsInterruptedBySystem() {
        int rows = markActiveJobsInterruptedBySystemInternal(true);
        return Math.max(0, rows);
    }

    /** Returns updated row count (>= 0) on success, or -1 on SQLiteException. */
    private int markActiveJobsInterruptedBySystemInternal(boolean markReconciledOnSuccess) {
        try {
            ContentValues cv = new ContentValues();
            cv.put("status", BackgroundJob.STATUS_INTERRUPTED);
            cv.put("updated_at", System.currentTimeMillis());
            int rows = getWritableDatabase().update(
                    TABLE_JOBS, cv, "status IN (?, ?, ?)",
                    new String[]{
                            BackgroundJob.STATUS_QUEUED,
                            BackgroundJob.STATUS_DIARIZING,
                            BackgroundJob.STATUS_RUNNING
                    });
            if (markReconciledOnSuccess) {
                interruptedJobsReconciled.set(true);
            }
            return rows;
        } catch (SQLiteException e) {
            return -1;
        }
    }

    private static BackgroundJob readJobRow(Cursor c) {
        return new BackgroundJob(
                c.getString(c.getColumnIndexOrThrow("job_id")),
                c.getString(c.getColumnIndexOrThrow("kind")),
                c.getLong(c.getColumnIndexOrThrow("entry_id")),
                c.getString(c.getColumnIndexOrThrow("draft_uuid")),
                c.getInt(c.getColumnIndexOrThrow("base_revision")),
                c.getString(c.getColumnIndexOrThrow("recipient_key")),
                c.getString(c.getColumnIndexOrThrow("status")),
                c.getInt(c.getColumnIndexOrThrow("progress_done")),
                c.getInt(c.getColumnIndexOrThrow("progress_total")),
                c.getString(c.getColumnIndexOrThrow("error_message")),
                c.getString(c.getColumnIndexOrThrow("payload_json")),
                c.getLong(c.getColumnIndexOrThrow("created_at")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")));
    }

    private int currentRevision(SQLiteDatabase db, long id) {
        try (Cursor c = db.rawQuery("SELECT revision FROM " + TABLE + " WHERE id = ?",
                new String[]{String.valueOf(id)})) {
            if (c.moveToFirst()) return Math.max(1, c.getInt(0));
        }
        return 1;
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
        int speakersIdx = c.getColumnIndex("speakers_json");
        int revIdx = c.getColumnIndex("revision");
        int explicitIdx = c.getColumnIndex("has_explicit_title");
        int delAtIdx = c.getColumnIndex("deleted_at");
        int delDeadlineIdx = c.getColumnIndex("delete_deadline_at");
        int tasksIdx = c.getColumnIndex("tasks_json");
        int peaksIdx = c.getColumnIndex("peaks_json");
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
                speakersIdx >= 0 ? c.getString(speakersIdx) : "",
                c.getLong(c.getColumnIndexOrThrow("created_at")),
                c.getLong(c.getColumnIndexOrThrow("updated_at")),
                revIdx >= 0 ? c.getInt(revIdx) : 1,
                explicitIdx < 0 || c.getInt(explicitIdx) != 0,
                delAtIdx >= 0 ? c.getLong(delAtIdx) : 0L,
                delDeadlineIdx >= 0 ? c.getLong(delDeadlineIdx) : 0L,
                tasksIdx >= 0 ? c.getString(tasksIdx) : "",
                peaksIdx >= 0 ? c.getString(peaksIdx) : "");
    }
}
