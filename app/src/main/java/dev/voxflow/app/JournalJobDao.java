package dev.voxflow.app;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Package-private DAO extracted from {@link JournalStore} for {@code background_jobs}
 * persistence and startup interrupted-job reconciliation.
 */
final class JournalJobDao {
    private JournalJobDao() {}

    static boolean upsert(JournalStore store, JournalStore.BackgroundJob job) {
        if (job == null || job.jobId.isEmpty()) return false;
        if (!store.reconcileInterruptedJobsOnce()) return false;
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
            return store.getWritableDatabase().insertWithOnConflict(
                    JournalStore.TABLE_JOBS, null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    static boolean updateState(SQLiteOpenHelper dbHelper,
                               String jobId,
                               String status,
                               int done,
                               int total,
                               @Nullable String errorMessage) {
        if (jobId == null || jobId.isEmpty()) return false;
        try {
            ContentValues cv = new ContentValues();
            cv.put("status", status);
            cv.put("progress_done", Math.max(0, done));
            cv.put("progress_total", Math.max(0, total));
            if (errorMessage != null) cv.put("error_message", errorMessage);
            cv.put("updated_at", System.currentTimeMillis());
            return dbHelper.getWritableDatabase().update(
                    JournalStore.TABLE_JOBS, cv, "job_id = ?", new String[]{jobId}) > 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    static boolean updateActiveProgress(SQLiteOpenHelper dbHelper,
                                        String jobId,
                                        String status,
                                        int done,
                                        int total) {
        if (jobId == null || jobId.isEmpty()) return false;
        try {
            ContentValues cv = new ContentValues();
            cv.put("status", status);
            cv.put("progress_done", Math.max(0, done));
            cv.put("progress_total", Math.max(0, total));
            cv.put("updated_at", System.currentTimeMillis());
            return dbHelper.getWritableDatabase().update(
                    JournalStore.TABLE_JOBS,
                    cv,
                    "job_id = ? AND status IN (?, ?, ?)",
                    new String[]{
                            jobId,
                            JournalStore.BackgroundJob.STATUS_QUEUED,
                            JournalStore.BackgroundJob.STATUS_DIARIZING,
                            JournalStore.BackgroundJob.STATUS_RUNNING
                    }) > 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    @Nullable
    static JournalStore.BackgroundJob getJob(JournalStore store, String jobId) {
        if (jobId == null || jobId.isEmpty()) return null;
        boolean reconciled = store.reconcileInterruptedJobsOnce();
        try (Cursor c = store.getReadableDatabase().query(
                JournalStore.TABLE_JOBS, null, "job_id = ?", new String[]{jobId},
                null, null, null, "1")) {
            if (c.moveToFirst()) {
                return JournalStore.sanitizeUnreconciledJob(readRow(c), reconciled);
            }
        } catch (SQLiteException e) {
            return null;
        }
        return null;
    }

    @Nullable
    static JournalStore.BackgroundJob getLatestForEntry(JournalStore store, long entryId, String kind) {
        if (entryId <= 0) return null;
        boolean reconciled = store.reconcileInterruptedJobsOnce();
        String sel = kind == null ? "entry_id = ?" : "entry_id = ? AND kind = ?";
        String[] args = kind == null
                ? new String[]{String.valueOf(entryId)}
                : new String[]{String.valueOf(entryId), kind};
        try (Cursor c = store.getReadableDatabase().query(
                JournalStore.TABLE_JOBS, null, sel, args, null, null, "created_at DESC, rowid DESC", "1")) {
            if (c.moveToFirst()) {
                return JournalStore.sanitizeUnreconciledJob(readRow(c), reconciled);
            }
        } catch (SQLiteException e) {
            return null;
        }
        return null;
    }

    static List<JournalStore.BackgroundJob> listByStatus(JournalStore store, String... statuses) {
        List<JournalStore.BackgroundJob> out = new ArrayList<>();
        if (statuses == null || statuses.length == 0) return out;
        boolean reconciled = store.reconcileInterruptedJobsOnce();
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < statuses.length; i++) {
            if (i > 0) placeholders.append(',');
            placeholders.append('?');
        }
        try (Cursor c = store.getReadableDatabase().query(
                JournalStore.TABLE_JOBS, null, "status IN (" + placeholders + ")", statuses,
                null, null, "created_at ASC")) {
            while (c.moveToNext()) {
                JournalStore.BackgroundJob row = readRow(c);
                // If startup reconciliation failed (transient SQLite write error), never
                // expose stale queued/diarizing/running rows from a prior process as active.
                if (!reconciled && JournalStore.isActiveJobStatus(row.status)) {
                    continue;
                }
                out.add(row);
            }
        } catch (SQLiteException e) {
            return out;
        }
        return out;
    }

    /** Returns updated row count (>= 0) on success, or -1 on SQLiteException. */
    static int markActiveInterruptedBySystemInternal(SQLiteOpenHelper dbHelper,
                                                     AtomicBoolean interruptedJobsReconciled,
                                                     boolean markReconciledOnSuccess) {
        try {
            ContentValues cv = new ContentValues();
            cv.put("status", JournalStore.BackgroundJob.STATUS_INTERRUPTED);
            cv.put("updated_at", System.currentTimeMillis());
            int rows = dbHelper.getWritableDatabase().update(
                    JournalStore.TABLE_JOBS, cv, "status IN (?, ?, ?)",
                    new String[]{
                            JournalStore.BackgroundJob.STATUS_QUEUED,
                            JournalStore.BackgroundJob.STATUS_DIARIZING,
                            JournalStore.BackgroundJob.STATUS_RUNNING
                    });
            if (markReconciledOnSuccess) {
                interruptedJobsReconciled.set(true);
            }
            return rows;
        } catch (SQLiteException e) {
            return -1;
        }
    }

    private static JournalStore.BackgroundJob readRow(Cursor c) {
        return new JournalStore.BackgroundJob(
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
}
