package dev.voxflow.app;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Package-private DAO extracted from {@link JournalStore} for {@code note_drafts} persistence.
 */
final class JournalDraftDao {
    private JournalDraftDao() {}

    static boolean upsert(SQLiteOpenHelper dbHelper, JournalStore.NoteDraft draft) {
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
            return dbHelper.getWritableDatabase().insertWithOnConflict(
                    JournalStore.TABLE_DRAFTS, null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    @Nullable
    static JournalStore.NoteDraft getByUuid(SQLiteOpenHelper dbHelper, String draftUuid) {
        if (draftUuid == null || draftUuid.isEmpty()) return null;
        try (Cursor c = dbHelper.getReadableDatabase().query(
                JournalStore.TABLE_DRAFTS, null, "draft_uuid = ?", new String[]{draftUuid},
                null, null, null, "1")) {
            if (c.moveToFirst()) return readRow(c);
        }
        return null;
    }

    @Nullable
    static JournalStore.NoteDraft getByEntryId(SQLiteOpenHelper dbHelper, long entryId) {
        if (entryId <= 0) return null;
        try (Cursor c = dbHelper.getReadableDatabase().query(
                JournalStore.TABLE_DRAFTS, null, "entry_id = ?", new String[]{String.valueOf(entryId)},
                null, null, "updated_at DESC", "1")) {
            if (c.moveToFirst()) return readRow(c);
        }
        return null;
    }

    static List<JournalStore.NoteDraft> listUnsavedNew(SQLiteOpenHelper dbHelper) {
        List<JournalStore.NoteDraft> out = new ArrayList<>();
        try (Cursor c = dbHelper.getReadableDatabase().query(
                JournalStore.TABLE_DRAFTS, null, "entry_id = 0", null, null, null, "updated_at DESC")) {
            while (c.moveToNext()) {
                out.add(readRow(c));
            }
        }
        return out;
    }

    static boolean delete(SQLiteOpenHelper dbHelper, String draftUuid) {
        if (draftUuid == null || draftUuid.isEmpty()) return false;
        try {
            return dbHelper.getWritableDatabase().delete(
                    JournalStore.TABLE_DRAFTS, "draft_uuid = ?", new String[]{draftUuid}) > 0;
        } catch (SQLiteException e) {
            return false;
        }
    }

    static void deleteForEntry(SQLiteOpenHelper dbHelper, long entryId) {
        if (entryId <= 0) return;
        try {
            dbHelper.getWritableDatabase().delete(
                    JournalStore.TABLE_DRAFTS, "entry_id = ?", new String[]{String.valueOf(entryId)});
        } catch (SQLiteException ignored) {
        }
    }

    private static JournalStore.NoteDraft readRow(Cursor c) {
        return new JournalStore.NoteDraft(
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
}
