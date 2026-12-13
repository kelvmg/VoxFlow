package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.documentfile.provider.DocumentFile;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Optional one-way mirror of {@link JournalStore} items into a user-selected
 * on-device folder via Android Storage Access Framework ({@code ACTION_OPEN_DOCUMENT_TREE}).
 *
 * <p>Files are written as UTF-8 {@code .md} documents with YAML frontmatter into
 * {@code Notes/}, {@code Recordings/}, and {@code Dialogues/} subfolders so they
 * work out of the box with Obsidian, Logseq, Syncthing, and any Markdown editor.
 * SQLite remains the fast source of truth; mirror errors never block or lose local saves.
 */
final class MarkdownMirror {
    private static final String TAG = "VoxFlowMarkdownMirror";
    private static final String PREFS = "voxflow_markdown_mirror";
    private static final String KEY_TREE_URI = "tree_uri";
    private static final String KEY_FOLDER_LABEL = "folder_label";
    private static final String KEY_LAST_ERROR = "last_error";
    private static final String KEY_LAST_SYNC_AT = "last_sync_at";
    private static final String KEY_ACCESS_LOST = "access_lost";

    // Using application/octet-stream prevents ExternalStorageProvider from
    // appending a duplicate ".md" suffix when displayName already ends with ".md".
    private static final String SAFE_CREATE_MIME = "application/octet-stream";

    /** Verified outcome when removing a mirrored {@code .md} file. */
    enum DeleteResult {
        NOT_ENABLED,
        DELETED,
        STILL_EXISTS,
        UNVERIFIED_NO_ACCESS
    }

    interface SyncCallback {
        void onComplete(int writtenCount, @Nullable String errorMessage);
    }

    interface DetailedSyncCallback {
        void onComplete(int writtenCount, int failedCount, @Nullable String errorMessage);
    }

    interface DeleteCallback {
        void onComplete(DeleteResult result);
    }

    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-md-mirror");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private MarkdownMirror() {}

    static boolean isEnabled(Context context) {
        String raw = prefs(context).getString(KEY_TREE_URI, "");
        return raw != null && !raw.isEmpty();
    }

    @Nullable
    static Uri getTreeUri(Context context) {
        String raw = prefs(context).getString(KEY_TREE_URI, "");
        if (raw == null || raw.isEmpty()) return null;
        return Uri.parse(raw);
    }

    static boolean hasPersistedWritePermission(Context context) {
        Uri uri = getTreeUri(context);
        if (uri == null) return false;
        try {
            List<UriPermission> perms = context.getContentResolver().getPersistedUriPermissions();
            for (UriPermission p : perms) {
                if (uri.equals(p.getUri()) && p.isWritePermission()) {
                    return true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query persisted URI permissions", e);
        }
        return false;
    }

    /** True when mirroring is enabled, but write access was revoked or failed. */
    static boolean hasAccessLost(Context context) {
        if (!isEnabled(context)) return false;
        if (!hasPersistedWritePermission(context)) return true;
        return prefs(context).getBoolean(KEY_ACCESS_LOST, false);
    }

    static String getFolderLabel(Context context) {
        String label = prefs(context).getString(KEY_FOLDER_LABEL, "");
        return label == null ? "" : label;
    }

    static String getLastError(Context context) {
        String err = prefs(context).getString(KEY_LAST_ERROR, "");
        return err == null ? "" : err;
    }

    static long getLastSyncAt(Context context) {
        return prefs(context).getLong(KEY_LAST_SYNC_AT, 0L);
    }

    static String setFolder(Context context, Uri treeUri) {
        Context app = context.getApplicationContext();
        try {
            int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            app.getContentResolver().takePersistableUriPermission(treeUri, flags);
        } catch (SecurityException e) {
            Log.w(TAG, "Could not persist URI permission for " + treeUri, e);
        }
        DocumentFile root = DocumentFile.fromTreeUri(app, treeUri);
        String fallbackName = root != null && root.getName() != null ? root.getName() : "";
        String label = formatDisplayPath(treeUri.toString(), fallbackName);
        prefs(app).edit()
                .putString(KEY_TREE_URI, treeUri.toString())
                .putString(KEY_FOLDER_LABEL, label)
                .putString(KEY_LAST_ERROR, "")
                .putBoolean(KEY_ACCESS_LOST, false)
                .apply();
        return label;
    }

    static void disable(Context context) {
        Context app = context.getApplicationContext();
        Uri existing = getTreeUri(app);
        if (existing != null) {
            try {
                int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                app.getContentResolver().releasePersistableUriPermission(existing, flags);
            } catch (Exception ignored) {
            }
        }
        prefs(app).edit()
                .remove(KEY_TREE_URI)
                .remove(KEY_FOLDER_LABEL)
                .remove(KEY_LAST_ERROR)
                .remove(KEY_LAST_SYNC_AT)
                .putBoolean(KEY_ACCESS_LOST, false)
                .apply();
    }

    /** Formats a SAF tree URI into a readable folder path like {@code Documents/VoxFlow}. */
    static String formatDisplayPath(@Nullable String treeUriString, @Nullable String fallbackName) {
        if (treeUriString != null && !treeUriString.isEmpty()) {
            String decoded = Uri.decode(treeUriString);
            int idx = decoded.lastIndexOf("/tree/");
            if (idx >= 0) {
                String tail = decoded.substring(idx + "/tree/".length());
                int colon = tail.indexOf(':');
                if (colon >= 0) {
                    String rel = tail.substring(colon + 1);
                    if (!rel.isEmpty()) {
                        return rel;
                    }
                    String vol = tail.substring(0, colon);
                    if ("primary".equalsIgnoreCase(vol)) {
                        return fallbackName != null && !fallbackName.isEmpty() ? fallbackName : "Internal Storage";
                    }
                    return vol;
                }
            }
        }
        return fallbackName != null ? fallbackName : "";
    }

    /** Schedules an asynchronous upsert of {@code entry} into the mirrored folder if enabled. */
    static void syncEntryAsync(Context context, @Nullable JournalEntry entry) {
        if (entry == null || entry.id <= 0 || entry.isDeleted()) return;
        Context app = context.getApplicationContext();
        Uri treeUri = getTreeUri(app);
        if (treeUri == null) return;
        IO_EXECUTOR.execute(() -> {
            try {
                writeEntryBlocking(app, treeUri, entry);
                markSyncSuccess(app);
            } catch (AccessLostException e) {
                Log.w(TAG, "Access lost while mirroring entry " + entry.id, e);
                recordAccessLost(app, e.getMessage());
            } catch (Exception e) {
                Log.w(TAG, "Failed to mirror entry " + entry.id, e);
                recordLastError(app, e.getMessage());
            }
        });
    }

    /** Schedules asynchronous removal of the mirrored {@code .md} file for a deleted entry. */
    static void deleteEntryAsync(Context context, @Nullable String kind, long id) {
        deleteEntryAsync(context, kind, id, null);
    }

    /**
     * Schedules asynchronous removal of the mirrored {@code .md} file and reports
     * the verified 3-state outcome ({@link DeleteResult}).
     */
    static void deleteEntryAsync(Context context, @Nullable String kind, long id,
                                 @Nullable DeleteCallback callback) {
        if (id <= 0 || kind == null) {
            postDeleteResult(callback, DeleteResult.NOT_ENABLED);
            return;
        }
        Context app = context.getApplicationContext();
        Uri treeUri = getTreeUri(app);
        if (treeUri == null) {
            postDeleteResult(callback, DeleteResult.NOT_ENABLED);
            return;
        }
        IO_EXECUTOR.execute(() -> {
            DeleteResult result = deleteEntryBlocking(app, treeUri, kind, id);
            postDeleteResult(callback, result);
        });
    }

    private static void postDeleteResult(@Nullable DeleteCallback callback, DeleteResult result) {
        if (callback != null) {
            MAIN_HANDLER.post(() -> callback.onComplete(result));
        }
    }

    /** Exports every current active (non-deleted) entry in {@code store} into the configured folder. */
    static void syncAllAsync(Context context, JournalStore store, @Nullable SyncCallback callback) {
        syncAllDetailedAsync(context, store, callback == null ? null :
                (written, failed, err) -> callback.onComplete(written, err));
    }

    /**
     * Exports every active entry in {@code store}, continuing past single-file
     * errors so partial progress is preserved and reported clearly.
     */
    static void syncAllDetailedAsync(Context context, JournalStore store,
                                     @Nullable DetailedSyncCallback callback) {
        Context app = context.getApplicationContext();
        Uri treeUri = getTreeUri(app);
        if (treeUri == null) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(0, 0, "folder_not_set"));
            }
            return;
        }
        IO_EXECUTOR.execute(() -> {
            int written = 0;
            int failed = 0;
            String firstErr = null;
            try {
                // Verify root access up front before iterating entries.
                DocumentFile root = DocumentFile.fromTreeUri(app, treeUri);
                if (root == null || !root.exists() || !root.canWrite()) {
                    throw new AccessLostException("No write access to mirrored folder");
                }
                List<JournalEntry> all = store.list("", "");
                for (JournalEntry e : all) {
                    if (e.isDeleted()) continue;
                    try {
                        writeEntryBlocking(app, treeUri, e);
                        written++;
                    } catch (AccessLostException ae) {
                        throw ae;
                    } catch (Exception itemEx) {
                        failed++;
                        if (firstErr == null) {
                            firstErr = itemEx.getMessage() != null
                                    ? itemEx.getMessage() : itemEx.getClass().getSimpleName();
                        }
                        Log.w(TAG, "Partial sync failure on entry " + e.id, itemEx);
                    }
                }
                if (failed == 0) {
                    markSyncSuccess(app);
                } else {
                    recordLastError(app, firstErr);
                }
            } catch (AccessLostException ae) {
                Log.w(TAG, "Full Markdown mirror sync access lost", ae);
                firstErr = "access_lost";
                recordAccessLost(app, ae.getMessage());
            } catch (Exception e) {
                Log.w(TAG, "Full Markdown mirror sync failed", e);
                firstErr = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                recordLastError(app, firstErr);
            }
            final int finalWritten = written;
            final int finalFailed = failed;
            final String finalErr = firstErr;
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(finalWritten, finalFailed, finalErr));
            }
        });
    }

    private static void writeEntryBlocking(Context app, Uri treeUri, JournalEntry entry) throws IOException {
        DocumentFile root = DocumentFile.fromTreeUri(app, treeUri);
        if (root == null || !root.exists() || !root.canWrite()) {
            throw new AccessLostException("No write access to mirrored folder");
        }
        String subfolderName = JournalMarkdownFormatter.subfolderForKind(entry.kind);
        DocumentFile sub = findOrCreateSubdir(root, subfolderName);
        if (sub == null) {
            throw new IOException("Could not create subfolder " + subfolderName);
        }

        String targetName = JournalMarkdownFormatter.buildFileName(entry);
        String idSuffix = JournalMarkdownFormatter.fileSuffixForId(entry.id);
        DocumentFile target = null;
        List<DocumentFile> staleToRemoveAfterWrite = new ArrayList<>();

        for (DocumentFile f : sub.listFiles()) {
            String name = f.getName();
            if (name == null) continue;
            if (name.equals(targetName)) {
                target = f;
            } else if (name.endsWith(idSuffix)) {
                // Never rename or truncate an old-title copy in place: write and verify the new
                // target file first, then remove old copies only after verified success.
                staleToRemoveAfterWrite.add(f);
            }
        }

        boolean createdNewTarget = false;
        if (target == null) {
            target = sub.createFile(SAFE_CREATE_MIME, targetName);
            if (target == null) {
                throw new IOException("Could not create " + targetName);
            }
            createdNewTarget = true;
        }

        byte[] payload = JournalMarkdownFormatter.formatEntry(entry).getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = app.getContentResolver().openOutputStream(target.getUri(), "wt")) {
            if (out == null) {
                throw new IOException("Null output stream for " + targetName);
            }
            out.write(payload);
            out.flush();
        } catch (IOException | RuntimeException writeErr) {
            if (createdNewTarget) {
                try {
                    target.delete();
                } catch (Exception ignored) {
                }
            }
            throw writeErr;
        }

        // Verify the newly written target exists and matches exact payload byte length
        // before removing any superseded old-title copy.
        if (!target.exists() || (payload.length > 0 && target.length() != payload.length)) {
            if (createdNewTarget) {
                try {
                    target.delete();
                } catch (Exception ignored) {
                }
            }
            throw new IOException("Verification failed for " + targetName
                    + " (expected " + payload.length + " bytes, got " + target.length() + ")");
        }
        // Only remove superseded old-title copies after new file write is verified.
        for (DocumentFile stale : staleToRemoveAfterWrite) {
            try {
                if (!stale.getUri().equals(target.getUri())) {
                    stale.delete();
                }
            } catch (Exception ignored) {
            }
        }
    }

    static DeleteResult deleteEntryBlocking(Context app, Uri treeUri, String kind, long id) {
        try {
            DocumentFile root = DocumentFile.fromTreeUri(app, treeUri);
            if (root == null || !root.exists() || !root.canWrite()) {
                recordAccessLost(app, "No write access to mirrored folder");
                return DeleteResult.UNVERIFIED_NO_ACCESS;
            }
            DocumentFile sub = root.findFile(JournalMarkdownFormatter.subfolderForKind(kind));
            if (sub == null || !sub.isDirectory()) {
                return DeleteResult.DELETED;
            }
            String idSuffix = JournalMarkdownFormatter.fileSuffixForId(id);
            boolean anyStillExists = false;
            for (DocumentFile f : sub.listFiles()) {
                String name = f.getName();
                if (name != null && name.endsWith(idSuffix)) {
                    boolean deleted = f.delete();
                    if (!deleted || f.exists()) {
                        anyStillExists = true;
                    }
                }
            }
            if (anyStillExists) {
                recordLastError(app, "file_still_exists");
                return DeleteResult.STILL_EXISTS;
            }
            clearLastError(app);
            return DeleteResult.DELETED;
        } catch (SecurityException se) {
            recordAccessLost(app, se.getMessage());
            return DeleteResult.UNVERIFIED_NO_ACCESS;
        } catch (Exception e) {
            Log.w(TAG, "Delete mirror check failed for entry " + id, e);
            recordLastError(app, e.getMessage());
            return DeleteResult.UNVERIFIED_NO_ACCESS;
        }
    }

    @Nullable
    private static DocumentFile findOrCreateSubdir(DocumentFile root, String name) {
        DocumentFile existing = root.findFile(name);
        if (existing != null && existing.isDirectory()) return existing;
        return root.createDirectory(name);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void markSyncSuccess(Context app) {
        prefs(app).edit()
                .putString(KEY_LAST_ERROR, "")
                .putBoolean(KEY_ACCESS_LOST, false)
                .putLong(KEY_LAST_SYNC_AT, System.currentTimeMillis())
                .apply();
    }

    private static void recordAccessLost(Context app, @Nullable String msg) {
        prefs(app).edit()
                .putString(KEY_LAST_ERROR, msg == null ? "access_lost" : msg)
                .putBoolean(KEY_ACCESS_LOST, true)
                .apply();
    }

    private static void recordLastError(Context app, @Nullable String msg) {
        prefs(app).edit().putString(KEY_LAST_ERROR, msg == null ? "sync_error" : msg).apply();
    }

    private static void clearLastError(Context app) {
        prefs(app).edit()
                .putString(KEY_LAST_ERROR, "")
                .putBoolean(KEY_ACCESS_LOST, false)
                .apply();
    }

    private static final class AccessLostException extends IOException {
        AccessLostException(String message) {
            super(message);
        }
    }
}
