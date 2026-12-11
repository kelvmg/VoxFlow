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

    // Using application/octet-stream prevents ExternalStorageProvider from
    // appending a duplicate ".md" suffix when displayName already ends with ".md".
    private static final String SAFE_CREATE_MIME = "application/octet-stream";

    interface SyncCallback {
        void onComplete(int writtenCount, @Nullable String errorMessage);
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

    static String getFolderLabel(Context context) {
        String label = prefs(context).getString(KEY_FOLDER_LABEL, "");
        return label == null ? "" : label;
    }

    static String getLastError(Context context) {
        String err = prefs(context).getString(KEY_LAST_ERROR, "");
        return err == null ? "" : err;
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
        if (entry == null || entry.id <= 0) return;
        Context app = context.getApplicationContext();
        Uri treeUri = getTreeUri(app);
        if (treeUri == null) return;
        IO_EXECUTOR.execute(() -> {
            try {
                writeEntryBlocking(app, treeUri, entry);
                clearLastError(app);
            } catch (Exception e) {
                Log.w(TAG, "Failed to mirror entry " + entry.id, e);
                recordLastError(app, e.getMessage());
            }
        });
    }

    /** Schedules asynchronous removal of the mirrored {@code .md} file for a deleted entry. */
    static void deleteEntryAsync(Context context, @Nullable String kind, long id) {
        if (id <= 0 || kind == null) return;
        Context app = context.getApplicationContext();
        Uri treeUri = getTreeUri(app);
        if (treeUri == null) return;
        IO_EXECUTOR.execute(() -> {
            try {
                deleteEntryBlocking(app, treeUri, kind, id);
                clearLastError(app);
            } catch (Exception e) {
                Log.w(TAG, "Failed to remove mirrored entry " + id, e);
                recordLastError(app, e.getMessage());
            }
        });
    }

    /** Exports every current entry in {@code store} into the configured folder. */
    static void syncAllAsync(Context context, JournalStore store, @Nullable SyncCallback callback) {
        Context app = context.getApplicationContext();
        Uri treeUri = getTreeUri(app);
        if (treeUri == null) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(0, "folder_not_set"));
            }
            return;
        }
        IO_EXECUTOR.execute(() -> {
            int written = 0;
            String err = null;
            try {
                List<JournalEntry> all = store.list("", "");
                for (JournalEntry e : all) {
                    writeEntryBlocking(app, treeUri, e);
                    written++;
                }
                clearLastError(app);
            } catch (Exception e) {
                Log.w(TAG, "Full Markdown mirror sync failed", e);
                err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                recordLastError(app, err);
            }
            final int finalWritten = written;
            final String finalErr = err;
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(finalWritten, finalErr));
            }
        });
    }

    private static void writeEntryBlocking(Context app, Uri treeUri, JournalEntry entry) throws IOException {
        DocumentFile root = DocumentFile.fromTreeUri(app, treeUri);
        if (root == null || !root.exists() || !root.canWrite()) {
            throw new IOException("No write access to mirrored folder");
        }
        String subfolderName = JournalMarkdownFormatter.subfolderForKind(entry.kind);
        DocumentFile sub = findOrCreateSubdir(root, subfolderName);
        if (sub == null) {
            throw new IOException("Could not create subfolder " + subfolderName);
        }

        String targetName = JournalMarkdownFormatter.buildFileName(entry);
        String idSuffix = JournalMarkdownFormatter.fileSuffixForId(entry.id);
        DocumentFile target = null;

        for (DocumentFile f : sub.listFiles()) {
            String name = f.getName();
            if (name == null) continue;
            if (name.equals(targetName)) {
                target = f;
                break;
            }
            if (name.endsWith(idSuffix)) {
                if (f.renameTo(targetName)) {
                    target = f;
                } else {
                    f.delete();
                }
                break;
            }
        }

        if (target == null) {
            target = sub.createFile(SAFE_CREATE_MIME, targetName);
            if (target == null) {
                throw new IOException("Could not create " + targetName);
            }
        }

        String markdown = JournalMarkdownFormatter.formatEntry(entry);
        try (OutputStream out = app.getContentResolver().openOutputStream(target.getUri(), "wt")) {
            if (out == null) {
                throw new IOException("Null output stream for " + targetName);
            }
            out.write(markdown.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private static void deleteEntryBlocking(Context app, Uri treeUri, String kind, long id) {
        DocumentFile root = DocumentFile.fromTreeUri(app, treeUri);
        if (root == null || !root.exists() || !root.canWrite()) return;
        DocumentFile sub = root.findFile(JournalMarkdownFormatter.subfolderForKind(kind));
        if (sub == null || !sub.isDirectory()) return;
        String idSuffix = JournalMarkdownFormatter.fileSuffixForId(id);
        for (DocumentFile f : sub.listFiles()) {
            String name = f.getName();
            if (name != null && name.endsWith(idSuffix)) {
                f.delete();
            }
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

    private static void recordLastError(Context app, @Nullable String msg) {
        prefs(app).edit().putString(KEY_LAST_ERROR, msg == null ? "sync_error" : msg).apply();
    }

    private static void clearLastError(Context app) {
        if (!getLastError(app).isEmpty()) {
            prefs(app).edit().putString(KEY_LAST_ERROR, "").apply();
        }
    }
}
