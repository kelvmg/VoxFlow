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

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import org.json.JSONArray;
import org.json.JSONObject;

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
    private static final String KEY_OWNED_URIS = "owned_uris_json";
    private static final int HEADER_PROBE_BYTES = 32 * 1024;
    private static final int MAX_ROLLBACK_BYTES = 4 * 1024 * 1024;

    enum OwnershipStatus {
        OWNED,
        NOT_OWNED,
        UNVERIFIED_READ_ERROR
    }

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
    /** Monotonic epoch bumped whenever the mirrored folder changes or is disabled. */
    private static final AtomicLong FOLDER_EPOCH = new AtomicLong(0L);
    /**
     * Serializes folder transitions ({@link #setFolder}, {@link #disable}) against
     * every mutating SAF operation so a concurrent folder switch during read/probe
     * can never allow a subsequent overwrite or delete in the old folder.
     */
    private static final Object FOLDER_LOCK = new Object();
    private static final class MainHandlerHolder {
        static final Handler INSTANCE = new Handler(Looper.getMainLooper());
    }

    private static Handler mainHandler() {
        return MainHandlerHolder.INSTANCE;
    }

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
        synchronized (FOLDER_LOCK) {
            String nextTree = treeUri.toString();
            String prevTree = prefs(app).getString(KEY_TREE_URI, "");
            SharedPreferences.Editor editor = prefs(app).edit()
                    .putString(KEY_TREE_URI, nextTree)
                    .putString(KEY_FOLDER_LABEL, label)
                    .putString(KEY_LAST_ERROR, "")
                    .putBoolean(KEY_ACCESS_LOST, false);
            if (!nextTree.equals(prevTree)) {
                // Never carry document URIs from a previous folder into a newly selected tree.
                editor.remove(KEY_OWNED_URIS);
            }
            editor.commit();
            FOLDER_EPOCH.incrementAndGet();
        }
        return label;
    }

    static void disable(Context context) {
        Context app = context.getApplicationContext();
        Uri existing;
        synchronized (FOLDER_LOCK) {
            existing = getTreeUri(app);
            prefs(app).edit()
                    .remove(KEY_TREE_URI)
                    .remove(KEY_FOLDER_LABEL)
                    .remove(KEY_LAST_ERROR)
                    .remove(KEY_LAST_SYNC_AT)
                    .remove(KEY_OWNED_URIS)
                    .putBoolean(KEY_ACCESS_LOST, false)
                    .commit();
            FOLDER_EPOCH.incrementAndGet();
        }
        if (existing != null) {
            try {
                int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                app.getContentResolver().releasePersistableUriPermission(existing, flags);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Pure-Java synchronized gate used to eliminate TOCTOU races between a
     * non-blocking read/probe and a subsequent file mutation when the active
     * mirror folder changes concurrently.
     */
    static boolean executeUnderFolderLock(Object lock, java.util.function.BooleanSupplier stillActive,
                                          Runnable mutation) {
        synchronized (lock) {
            if (!stillActive.getAsBoolean()) return false;
            mutation.run();
            return true;
        }
    }

    /**
     * Confirms that a queued async mirror operation still targets the currently
     * selected folder and epoch, cancelling stale tasks after folder change/disable.
     */
    static boolean isTreeStillActive(long capturedEpoch, long currentEpoch,
                                     @Nullable String capturedTreeUri,
                                     @Nullable String currentTreeUri) {
        return capturedEpoch == currentEpoch
                && capturedTreeUri != null && !capturedTreeUri.isEmpty()
                && capturedTreeUri.equals(currentTreeUri);
    }

    /**
     * AndroidX DocumentFile 1.0.1 returns {@code false} for both {@code delete()}
     * and {@code exists()} when a provider throws; deletion is confirmed only when
     * {@code delete()} succeeded AND {@code exists()} is false.
     */
    static boolean isDeleteConfirmed(boolean deleteReturnedTrue, boolean stillExists) {
        return deleteReturnedTrue && !stillExists;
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
        long epoch = FOLDER_EPOCH.get();
        Uri treeUri = getTreeUri(app);
        if (treeUri == null) return;
        String capturedTree = treeUri.toString();
        IO_EXECUTOR.execute(() -> {
            if (!isCurrentTree(app, epoch, capturedTree)) return;
            try {
                writeEntryBlocking(app, treeUri, entry, epoch);
                if (isCurrentTree(app, epoch, capturedTree)) {
                    markSyncSuccess(app);
                }
            } catch (StaleFolderException ignored) {
                Log.d(TAG, "Skipped stale mirror sync for entry " + entry.id);
            } catch (AccessLostException e) {
                if (isCurrentTree(app, epoch, capturedTree)) {
                    Log.w(TAG, "Access lost while mirroring entry " + entry.id, e);
                    recordAccessLost(app, e.getMessage());
                }
            } catch (Exception e) {
                if (isCurrentTree(app, epoch, capturedTree)) {
                    Log.w(TAG, "Failed to mirror entry " + entry.id, e);
                    recordLastError(app, e.getMessage());
                }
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
        long epoch = FOLDER_EPOCH.get();
        Uri treeUri = getTreeUri(app);
        if (treeUri == null) {
            postDeleteResult(callback, DeleteResult.NOT_ENABLED);
            return;
        }
        String capturedTree = treeUri.toString();
        IO_EXECUTOR.execute(() -> {
            if (!isCurrentTree(app, epoch, capturedTree)) {
                postDeleteResult(callback, DeleteResult.NOT_ENABLED);
                return;
            }
            DeleteResult result = deleteEntryBlocking(app, treeUri, kind, id, epoch);
            postDeleteResult(callback, result);
        });
    }

    private static void postDeleteResult(@Nullable DeleteCallback callback, DeleteResult result) {
        if (callback != null) {
            mainHandler().post(() -> callback.onComplete(result));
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
        long epoch = FOLDER_EPOCH.get();
        Uri treeUri = getTreeUri(app);
        if (treeUri == null) {
            if (callback != null) {
                mainHandler().post(() -> callback.onComplete(0, 0, "folder_not_set"));
            }
            return;
        }
        String capturedTree = treeUri.toString();
        IO_EXECUTOR.execute(() -> {
            int written = 0;
            int failed = 0;
            String firstErr = null;
            try {
                if (!isCurrentTree(app, epoch, capturedTree)) {
                    throw new StaleFolderException();
                }
                // Verify root access up front before iterating entries.
                DocumentFile root = DocumentFile.fromTreeUri(app, treeUri);
                if (root == null || !root.exists() || !root.canWrite()) {
                    throw new AccessLostException("No write access to mirrored folder");
                }
                List<JournalEntry> all = store.list("", "");
                for (JournalEntry e : all) {
                    if (e.isDeleted()) continue;
                    if (!isCurrentTree(app, epoch, capturedTree)) {
                        throw new StaleFolderException();
                    }
                    try {
                        writeEntryBlocking(app, treeUri, e, epoch);
                        written++;
                    } catch (StaleFolderException sfe) {
                        throw sfe;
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
                if (isCurrentTree(app, epoch, capturedTree)) {
                    if (failed == 0) {
                        markSyncSuccess(app);
                    } else {
                        recordLastError(app, firstErr);
                    }
                }
            } catch (StaleFolderException sfe) {
                firstErr = "folder_changed";
            } catch (AccessLostException ae) {
                if (isCurrentTree(app, epoch, capturedTree)) {
                    Log.w(TAG, "Full Markdown mirror sync access lost", ae);
                    firstErr = "access_lost";
                    recordAccessLost(app, ae.getMessage());
                }
            } catch (Exception e) {
                if (isCurrentTree(app, epoch, capturedTree)) {
                    Log.w(TAG, "Full Markdown mirror sync failed", e);
                    firstErr = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    recordLastError(app, firstErr);
                }
            }
            final int finalWritten = written;
            final int finalFailed = failed;
            final String finalErr = firstErr;
            if (callback != null) {
                mainHandler().post(() -> callback.onComplete(finalWritten, finalFailed, finalErr));
            }
        });
    }

    private static boolean isCurrentTree(Context app, long expectedEpoch, String expectedTreeUri) {
        Uri current = getTreeUri(app);
        return isTreeStillActive(expectedEpoch, FOLDER_EPOCH.get(), expectedTreeUri,
                current == null ? null : current.toString());
    }

    private static void writeEntryBlocking(Context app, Uri treeUri, JournalEntry entry,
                                           long expectedEpoch) throws IOException {
        String treeUriStr = treeUri.toString();
        if (!isCurrentTree(app, expectedEpoch, treeUriStr)) {
            throw new StaleFolderException();
        }
        DocumentFile root = DocumentFile.fromTreeUri(app, treeUri);
        if (root == null || !root.exists() || !root.canWrite()) {
            throw new AccessLostException("No write access to mirrored folder");
        }
        String subfolderName = JournalMarkdownFormatter.subfolderForKind(entry.kind);
        DocumentFile sub = findOrCreateSubdir(app, root, subfolderName, expectedEpoch, treeUriStr);
        if (sub == null) {
            throw new IOException("Could not create subfolder " + subfolderName);
        }

        String targetName = JournalMarkdownFormatter.buildFileName(entry);
        String idSuffix = JournalMarkdownFormatter.fileSuffixForId(entry.id);
        Set<String> ownedUris = getOwnedUris(app, treeUriStr, entry.kind, entry.id);
        DocumentFile target = null;
        List<DocumentFile> staleToRemoveAfterWrite = new ArrayList<>();
        Set<String> preservedRegisteredUris = new HashSet<>();
        Set<String> inspectedUris = new HashSet<>();

        for (DocumentFile f : sub.listFiles()) {
            String uriStr = f.getUri().toString();
            String name = f.getName();
            if (name != null && name.equals(targetName)) {
                target = f;
                inspectedUris.add(uriStr);
            } else if ((name != null && name.endsWith(idSuffix)) || ownedUris.contains(uriStr)) {
                inspectedUris.add(uriStr);
                OwnershipStatus status = probeOwnership(app, f, entry.kind, entry.id);
                if (status == OwnershipStatus.OWNED) {
                    // Never rename or truncate an old-title copy in place: write and verify the new
                    // target file first, then re-verify and remove old copies after success.
                    staleToRemoveAfterWrite.add(f);
                } else if (status == OwnershipStatus.UNVERIFIED_READ_ERROR
                        && ownedUris.contains(uriStr)) {
                    preservedRegisteredUris.add(uriStr);
                }
            }
        }
        // Any registered URI in this tree that was not returned by listFiles() must be probed
        // directly instead of being dropped silently from the registry.
        List<String> staleDirectUrisToRemoveAfterWrite = new ArrayList<>();
        for (String uriStr : ownedUris) {
            if (inspectedUris.contains(uriStr)) continue;
            if (!isUriInsideTree(treeUriStr, uriStr)) continue;
            OwnershipStatus status = probeOwnershipByUri(app, Uri.parse(uriStr), entry.kind, entry.id);
            if (status == OwnershipStatus.OWNED) {
                staleDirectUrisToRemoveAfterWrite.add(uriStr);
            } else if (status == OwnershipStatus.UNVERIFIED_READ_ERROR) {
                preservedRegisteredUris.add(uriStr);
            }
        }

        boolean createdNewTarget = false;
        byte[] previousBackup = null;
        if (target != null) {
            BackupReadResult backupResult = readFullBackupChecked(
                    app, target.getUri(), target.length(), MAX_ROLLBACK_BYTES);
            if (!backupResult.ok) {
                throw new IOException("Refusing destructive overwrite without verified full backup for "
                        + targetName + " (" + backupResult.reason + ")");
            }
            // Verify ownership directly against the exact backup bytes that will be overwritten.
            String backupText = new String(backupResult.bytes, StandardCharsets.UTF_8);
            if (!JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(backupText, entry.kind, entry.id)) {
                throw new IOException("Refusing to overwrite unrelated user file " + targetName);
            }
            previousBackup = backupResult.bytes;
        }

        byte[] payload = JournalMarkdownFormatter.formatEntry(entry).getBytes(StandardCharsets.UTF_8);
        // Perform creation, write, verification, and rollback atomically under FOLDER_LOCK
        // so a concurrent setFolder()/disable() during the backup read above can never
        // allow openOutputStream("wt") or createFile() to touch the previous folder.
        synchronized (FOLDER_LOCK) {
            if (!isCurrentTree(app, expectedEpoch, treeUriStr)) {
                throw new StaleFolderException();
            }
            if (target == null) {
                target = sub.createFile(SAFE_CREATE_MIME, targetName);
                if (target == null) {
                    throw new IOException("Could not create " + targetName);
                }
                createdNewTarget = true;
            }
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
                } else if (previousBackup != null) {
                    IOException rollbackErr = restoreBackupVerified(app, target, previousBackup);
                    if (rollbackErr != null) {
                        writeErr.addSuppressed(rollbackErr);
                        throw new IOException("Write failed and rollback failed for " + targetName
                                + ": " + rollbackErr.getMessage(), writeErr);
                    }
                }
                throw writeErr;
            }

            // Verify the newly written target exists and matches exact payload byte length
            // before removing any superseded old-title copy.
            if (!target.exists() || (payload.length > 0 && target.length() != payload.length)) {
                IOException verifyErr = new IOException("Verification failed for " + targetName
                        + " (expected " + payload.length + " bytes, got " + target.length() + ")");
                if (createdNewTarget) {
                    try {
                        target.delete();
                    } catch (Exception ignored) {
                    }
                } else if (previousBackup != null) {
                    IOException rollbackErr = restoreBackupVerified(app, target, previousBackup);
                    if (rollbackErr != null) {
                        verifyErr.addSuppressed(rollbackErr);
                        throw new IOException("Verification failed and rollback failed for " + targetName
                                + ": " + rollbackErr.getMessage(), verifyErr);
                    }
                }
                throw verifyErr;
            }
        }
        Set<String> remainingOwned = new HashSet<>(preservedRegisteredUris);
        String targetUriStr = target.getUri().toString();
        remainingOwned.add(targetUriStr);
        // Re-verify ownership and active tree atomically right before deleting each superseded copy.
        for (DocumentFile stale : staleToRemoveAfterWrite) {
            try {
                if (!stale.getUri().equals(target.getUri())) {
                    OwnershipStatus status = probeOwnership(app, stale, entry.kind, entry.id);
                    if (status == OwnershipStatus.OWNED) {
                        boolean[] deletedConfirmed = {false};
                        boolean ran = executeUnderFolderLock(FOLDER_LOCK,
                                () -> isCurrentTree(app, expectedEpoch, treeUriStr),
                                () -> deletedConfirmed[0] = isDeleteConfirmed(stale.delete(), stale.exists()));
                        if (!ran) throw new StaleFolderException();
                        if (!deletedConfirmed[0]) {
                            remainingOwned.add(stale.getUri().toString());
                        }
                    } else if (status == OwnershipStatus.UNVERIFIED_READ_ERROR) {
                        remainingOwned.add(stale.getUri().toString());
                    }
                }
            } catch (StaleFolderException sfe) {
                throw sfe;
            } catch (Exception ignored) {
                remainingOwned.add(stale.getUri().toString());
            }
        }
        for (String staleUriStr : staleDirectUrisToRemoveAfterWrite) {
            if (staleUriStr.equals(targetUriStr)) continue;
            try {
                Uri staleUri = Uri.parse(staleUriStr);
                OwnershipStatus status = probeOwnershipByUri(app, staleUri, entry.kind, entry.id);
                if (status == OwnershipStatus.OWNED) {
                    boolean[] deletedConfirmed = {false};
                    boolean ran = executeUnderFolderLock(FOLDER_LOCK,
                            () -> isCurrentTree(app, expectedEpoch, treeUriStr),
                            () -> {
                                DocumentFile doc = DocumentFile.fromSingleUri(app, staleUri);
                                deletedConfirmed[0] = doc != null && isDeleteConfirmed(doc.delete(), doc.exists());
                            });
                    if (!ran) throw new StaleFolderException();
                    if (!deletedConfirmed[0]) {
                        remainingOwned.add(staleUriStr);
                    }
                } else if (status == OwnershipStatus.UNVERIFIED_READ_ERROR) {
                    remainingOwned.add(staleUriStr);
                }
            } catch (StaleFolderException sfe) {
                throw sfe;
            } catch (Exception ignored) {
                remainingOwned.add(staleUriStr);
            }
        }
        synchronized (FOLDER_LOCK) {
            if (isCurrentTree(app, expectedEpoch, treeUriStr)) {
                setOwnedUris(app, treeUriStr, entry.kind, entry.id, remainingOwned);
            }
        }
    }

    static DeleteResult deleteEntryBlocking(Context app, Uri treeUri, String kind, long id) {
        return deleteEntryBlocking(app, treeUri, kind, id, FOLDER_EPOCH.get());
    }

    static DeleteResult deleteEntryBlocking(Context app, Uri treeUri, String kind, long id,
                                            long expectedEpoch) {
        String treeUriStr = treeUri.toString();
        if (!isCurrentTree(app, expectedEpoch, treeUriStr)) {
            return DeleteResult.NOT_ENABLED;
        }
        try {
            DocumentFile root = DocumentFile.fromTreeUri(app, treeUri);
            if (root == null || !root.exists() || !root.canWrite()) {
                synchronized (FOLDER_LOCK) {
                    if (isCurrentTree(app, expectedEpoch, treeUriStr)) {
                        recordAccessLost(app, "No write access to mirrored folder");
                    }
                }
                return DeleteResult.UNVERIFIED_NO_ACCESS;
            }
            DocumentFile sub = root.findFile(JournalMarkdownFormatter.subfolderForKind(kind));
            Set<String> ownedUris = getOwnedUris(app, treeUriStr, kind, id);
            Set<String> remainingOwned = new HashSet<>();
            Set<String> inspectedUris = new HashSet<>();
            boolean anyStillExists = false;
            boolean anyUnverified = false;
            if (sub != null && sub.isDirectory()) {
                String idSuffix = JournalMarkdownFormatter.fileSuffixForId(id);
                for (DocumentFile f : sub.listFiles()) {
                    if (!isCurrentTree(app, expectedEpoch, treeUriStr)) {
                        return DeleteResult.NOT_ENABLED;
                    }
                    String name = f.getName();
                    String uriStr = f.getUri().toString();
                    boolean candidate = (name != null && name.endsWith(idSuffix))
                            || ownedUris.contains(uriStr);
                    if (!candidate) continue;
                    inspectedUris.add(uriStr);
                    OwnershipStatus status = probeOwnership(app, f, kind, id);
                    if (status == OwnershipStatus.OWNED) {
                        boolean[] deletedConfirmed = {false};
                        boolean ran = executeUnderFolderLock(FOLDER_LOCK,
                                () -> isCurrentTree(app, expectedEpoch, treeUriStr),
                                () -> deletedConfirmed[0] = isDeleteConfirmed(f.delete(), f.exists()));
                        if (!ran) {
                            return DeleteResult.NOT_ENABLED;
                        }
                        if (!deletedConfirmed[0]) {
                            anyStillExists = true;
                            remainingOwned.add(uriStr);
                        }
                    } else if (status == OwnershipStatus.UNVERIFIED_READ_ERROR) {
                        anyUnverified = true;
                        if (ownedUris.contains(uriStr)) {
                            remainingOwned.add(uriStr);
                        }
                    }
                }
            }
            // Also verify any registered URIs inside THIS tree not returned by listFiles()
            // (DocumentFile.listFiles() can silently return an empty array on provider query errors).
            for (String uriStr : ownedUris) {
                if (!isCurrentTree(app, expectedEpoch, treeUriStr)) {
                    return DeleteResult.NOT_ENABLED;
                }
                if (inspectedUris.contains(uriStr)) continue;
                if (!isUriInsideTree(treeUriStr, uriStr)) continue;
                Uri docUri = Uri.parse(uriStr);
                OwnershipStatus directStatus = probeOwnershipByUri(app, docUri, kind, id);
                if (directStatus == OwnershipStatus.OWNED) {
                    boolean[] deletedConfirmed = {false};
                    boolean ran = executeUnderFolderLock(FOLDER_LOCK,
                            () -> isCurrentTree(app, expectedEpoch, treeUriStr),
                            () -> {
                                DocumentFile doc = DocumentFile.fromSingleUri(app, docUri);
                                deletedConfirmed[0] = doc != null && isDeleteConfirmed(doc.delete(), doc.exists());
                            });
                    if (!ran) {
                        return DeleteResult.NOT_ENABLED;
                    }
                    if (!deletedConfirmed[0]) {
                        anyStillExists = true;
                        remainingOwned.add(uriStr);
                    }
                } else if (directStatus == OwnershipStatus.UNVERIFIED_READ_ERROR) {
                    anyUnverified = true;
                    remainingOwned.add(uriStr);
                }
            }
            synchronized (FOLDER_LOCK) {
                if (!isCurrentTree(app, expectedEpoch, treeUriStr)) {
                    return DeleteResult.NOT_ENABLED;
                }
                if (anyUnverified) {
                    setOwnedUris(app, treeUriStr, kind, id, remainingOwned);
                    recordLastError(app, "ownership_unverified");
                    return DeleteResult.UNVERIFIED_NO_ACCESS;
                }
                if (anyStillExists) {
                    setOwnedUris(app, treeUriStr, kind, id, remainingOwned);
                    recordLastError(app, "file_still_exists");
                    return DeleteResult.STILL_EXISTS;
                }
                clearOwnedUris(app, treeUriStr, kind, id);
                clearLastError(app);
                return DeleteResult.DELETED;
            }
        } catch (SecurityException se) {
            recordAccessLost(app, se.getMessage());
            return DeleteResult.UNVERIFIED_NO_ACCESS;
        } catch (Exception e) {
            Log.w(TAG, "Delete mirror check failed for entry " + id, e);
            recordLastError(app, e.getMessage());
            return DeleteResult.UNVERIFIED_NO_ACCESS;
        }
    }

    /**
     * Evaluates live document ownership from its leading bytes, distinguishing
     * a confirmed foreign file ({@link OwnershipStatus#NOT_OWNED}) from a read
     * failure or truncated header ({@link OwnershipStatus#UNVERIFIED_READ_ERROR}).
     */
    static OwnershipStatus classifyOwnershipFromStream(@Nullable InputStream in,
                                                       String kind, long id, int probeLimitBytes) {
        if (in == null) return OwnershipStatus.UNVERIFIED_READ_ERROR;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int total = 0;
            boolean truncated = false;
            int read;
            while ((read = in.read(buf)) != -1) {
                int toCopy = Math.min(read, probeLimitBytes - total);
                if (toCopy > 0) {
                    out.write(buf, 0, toCopy);
                    total += toCopy;
                }
                if (total >= probeLimitBytes && (read > toCopy || in.read() != -1)) {
                    truncated = true;
                    break;
                }
            }
            String header = new String(out.toByteArray(), StandardCharsets.UTF_8);
            if (JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(header, kind, id, truncated)) {
                return OwnershipStatus.OWNED;
            }
            String normalized = header.replace("\r\n", "\n");
            if (normalized.startsWith("\uFEFF")) normalized = normalized.substring(1);
            if (truncated && normalized.startsWith("---\n")
                    && !JournalMarkdownFormatter.hasCompleteFrontmatter(header, true)) {
                return OwnershipStatus.UNVERIFIED_READ_ERROR;
            }
            return OwnershipStatus.NOT_OWNED;
        } catch (IOException | SecurityException e) {
            return OwnershipStatus.UNVERIFIED_READ_ERROR;
        }
    }

    /**
     * Always verifies the live YAML frontmatter of {@code file} before any
     * overwrite or delete. The URI registry is used only to locate candidates,
     * never to bypass content ownership verification.
     */
    private static OwnershipStatus probeOwnership(Context app, DocumentFile file, String kind, long id) {
        if (file == null) return OwnershipStatus.UNVERIFIED_READ_ERROR;
        return probeOwnershipByUri(app, file.getUri(), kind, id);
    }

    private static OwnershipStatus probeOwnershipByUri(Context app, Uri uri, String kind, long id) {
        if (uri == null) return OwnershipStatus.UNVERIFIED_READ_ERROR;
        try (InputStream in = app.getContentResolver().openInputStream(uri)) {
            return classifyOwnershipFromStream(in, kind, id, HEADER_PROBE_BYTES);
        } catch (FileNotFoundException gone) {
            return OwnershipStatus.NOT_OWNED;
        } catch (IOException | SecurityException e) {
            return OwnershipStatus.UNVERIFIED_READ_ERROR;
        }
    }

    static final class BackupReadResult {
        final boolean ok;
        final byte[] bytes;
        final String reason;

        private BackupReadResult(boolean ok, @Nullable byte[] bytes, String reason) {
            this.ok = ok;
            this.bytes = bytes;
            this.reason = reason;
        }

        static BackupReadResult ok(byte[] bytes) {
            return new BackupReadResult(true, bytes, "");
        }

        static BackupReadResult fail(String reason) {
            return new BackupReadResult(false, null, reason);
        }
    }

    /**
     * Reads the complete stream up to {@code maxBytes}, failing closed if
     * {@code expectedLength} is unknown/non-positive, exceeds {@code maxBytes},
     * does not match the exact byte count read, or throws while reading.
     */
    static BackupReadResult readFullStreamChecked(@Nullable InputStream in, long expectedLength,
                                                  int maxBytes) {
        if (in == null) return BackupReadResult.fail("null_stream");
        if (expectedLength <= 0L) return BackupReadResult.fail("unknown_length");
        if (expectedLength > maxBytes) return BackupReadResult.fail("exceeds_backup_limit");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    return BackupReadResult.fail("exceeds_backup_limit");
                }
                out.write(buf, 0, read);
            }
            byte[] data = out.toByteArray();
            if (data.length != expectedLength) {
                return BackupReadResult.fail("incomplete_read");
            }
            return BackupReadResult.ok(data);
        } catch (IOException | SecurityException e) {
            return BackupReadResult.fail("read_error:" + e.getClass().getSimpleName());
        }
    }

    private static BackupReadResult readFullBackupChecked(Context app, Uri uri,
                                                          long expectedLength, int maxBytes) {
        if (expectedLength <= 0L) return BackupReadResult.fail("unknown_length");
        try (InputStream in = app.getContentResolver().openInputStream(uri)) {
            return readFullStreamChecked(in, expectedLength, maxBytes);
        } catch (IOException | SecurityException e) {
            return BackupReadResult.fail("open_error:" + e.getClass().getSimpleName());
        }
    }

    @Nullable
    private static IOException restoreBackupVerified(Context app, DocumentFile target, byte[] backup) {
        if (backup == null || backup.length == 0) {
            return new IOException("Cannot restore empty backup");
        }
        try (OutputStream out = app.getContentResolver().openOutputStream(target.getUri(), "wt")) {
            if (out == null) {
                return new IOException("Null output stream during rollback");
            }
            out.write(backup);
            out.flush();
        } catch (IOException | RuntimeException e) {
            return new IOException("Rollback write threw " + e.getClass().getSimpleName(), e);
        }
        if (!target.exists() || target.length() != backup.length) {
            return new IOException("Rollback verification mismatch (expected "
                    + backup.length + " bytes, got " + target.length() + ")");
        }
        return null;
    }

    /**
     * Scopes owned-document registry entries to the exact selected SAF {@code treeUri}
     * so switching folders can never reference or delete files from a previously selected folder.
     */
    static String ownerKey(@Nullable String treeUriString, @Nullable String kind, long id) {
        return (treeUriString == null ? "" : treeUriString)
                + "|" + (kind == null ? "" : kind) + ":" + id;
    }

    /**
     * Verifies that a SAF document URI was derived from the exact {@code treeUriString}
     * ({@code <treeUri>/document/...}), preventing any operation outside the active tree.
     */
    static boolean isUriInsideTree(@Nullable String treeUriString, @Nullable String docUriString) {
        if (treeUriString == null || treeUriString.isEmpty()
                || docUriString == null || docUriString.isEmpty()) {
            return false;
        }
        String base = treeUriString.endsWith("/")
                ? treeUriString.substring(0, treeUriString.length() - 1)
                : treeUriString;
        return docUriString.startsWith(base + "/document/");
    }

    private static synchronized Set<String> getOwnedUris(Context app, String treeUriString,
                                                         String kind, long id) {
        Map<String, Set<String>> map = decodeOwnedUriRegistry(prefs(app).getString(KEY_OWNED_URIS, ""));
        Set<String> set = map.get(ownerKey(treeUriString, kind, id));
        if (set == null) return new HashSet<>();
        Set<String> scoped = new HashSet<>();
        for (String u : set) {
            if (isUriInsideTree(treeUriString, u)) {
                scoped.add(u);
            }
        }
        return scoped;
    }

    private static synchronized void setOwnedUris(Context app, String treeUriString,
                                                  String kind, long id, Set<String> uris) {
        Map<String, Set<String>> map = decodeOwnedUriRegistry(prefs(app).getString(KEY_OWNED_URIS, ""));
        String key = ownerKey(treeUriString, kind, id);
        if (uris == null || uris.isEmpty()) {
            map.remove(key);
        } else {
            Set<String> scoped = new HashSet<>();
            for (String u : uris) {
                if (isUriInsideTree(treeUriString, u)) {
                    scoped.add(u);
                }
            }
            if (scoped.isEmpty()) {
                map.remove(key);
            } else {
                map.put(key, scoped);
            }
        }
        prefs(app).edit().putString(KEY_OWNED_URIS, encodeOwnedUriRegistry(map)).apply();
    }

    private static synchronized void clearOwnedUris(Context app, String treeUriString,
                                                    String kind, long id) {
        setOwnedUris(app, treeUriString, kind, id, null);
    }

    static Map<String, Set<String>> decodeOwnedUriRegistry(@Nullable String json) {
        Map<String, Set<String>> out = new HashMap<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONObject obj = new JSONObject(json);
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONArray arr = obj.optJSONArray(k);
                if (arr == null) continue;
                Set<String> set = new HashSet<>();
                for (int i = 0; i < arr.length(); i++) {
                    String u = arr.optString(i, "");
                    if (!u.isEmpty()) set.add(u);
                }
                if (!set.isEmpty()) out.put(k, set);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static String encodeOwnedUriRegistry(Map<String, Set<String>> registry) {
        JSONObject obj = new JSONObject();
        if (registry != null) {
            for (Map.Entry<String, Set<String>> e : registry.entrySet()) {
                if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) continue;
                JSONArray arr = new JSONArray();
                for (String u : e.getValue()) {
                    if (u != null && !u.isEmpty()) arr.put(u);
                }
                if (arr.length() > 0) {
                    try {
                        obj.put(e.getKey(), arr);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return obj.toString();
    }

    @Nullable
    private static DocumentFile findOrCreateSubdir(Context app, DocumentFile root, String name,
                                                   long expectedEpoch, String expectedTreeUri)
            throws StaleFolderException {
        DocumentFile existing = root.findFile(name);
        if (existing != null && existing.isDirectory()) return existing;
        synchronized (FOLDER_LOCK) {
            if (!isCurrentTree(app, expectedEpoch, expectedTreeUri)) {
                throw new StaleFolderException();
            }
            DocumentFile recheck = root.findFile(name);
            if (recheck != null && recheck.isDirectory()) return recheck;
            return root.createDirectory(name);
        }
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

    private static final class StaleFolderException extends IOException {
        StaleFolderException() {
            super("Mirrored folder changed while task was queued");
        }
    }
}
