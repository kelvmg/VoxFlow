package dev.voxflow.app;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Ordinary speech models live in {@code files/models/}. The
 * {@code active_model} marker is shared with the Rust engine loader.
 */
public final class ModelStore {
    private static final String TAG = "ModelStore";
    private static final String ACTIVE_MODEL_FILE = "active_model";
    private static final String LEGACY_MODEL_DIR = "builtin-model";

    /** Engine status when there is nothing to load (NO_MODEL_STATUS in src/engine.rs). */
    public static final String NO_MODEL_STATUS = "Error: no speech model installed";

    /** Marks files that the in-app download verified against the catalog. */
    private static final String VERIFIED_DIR = "model_checksums";
    /** Temporary files of downloads and imports running in this process. */
    private static final Set<String> ACTIVE_PARTS =
            Collections.synchronizedSet(new HashSet<>());
    /** Final paths a download or import is about to publish to. */
    private static final Set<String> ACTIVE_TARGETS =
            Collections.synchronizedSet(new HashSet<>());
    /** Serializes legacy model migration and active_model updates against background startup. */
    private static final Object SELECTION_LOCK = new Object();

    private ModelStore() {}

    /** Fast path for callers about to initialize the native engine on cold start. */
    static void migrateLegacyModelIfPresent(Context ctx) {
        File marker = new File(new File(ctx.getFilesDir(), LEGACY_MODEL_DIR), ".extraction_complete");
        if (!marker.isFile()) return;
        migrateLegacyModel(ctx);
    }

    /** Reuses an already extracted GigaAM v3 from 0.7.0 without a download. */
    static void migrateLegacyModel(Context ctx) {
        synchronized (SELECTION_LOCK) {
            File filesDir = ctx.getFilesDir();
            try {
                deleteDirectory(new File(filesDir, ".builtin-model.tmp"));
                Files.deleteIfExists(new File(filesDir, ".builtin-model.lock").toPath());
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Failed to clean up old extraction files", e);
            }
            File legacy = new File(filesDir, LEGACY_MODEL_DIR);
            File marker = new File(legacy, ".extraction_complete");
            if (!marker.isFile()) return;
            try {
                for (ModelCatalog.Entry entry : ModelCatalog.load(ctx)) {
                    if (!entry.id.equals("gigaam-v3-e2e-rnnt")) continue;
                    File source = new File(legacy, entry.file);
                    File target = new File(modelsDir(ctx), entry.file);
                    if (source.isFile() && source.length() == entry.bytes) {
                        if (target.isFile()) {
                            // Keep the user's existing download or import.
                            Files.delete(source.toPath());
                        } else {
                            Files.move(source.toPath(), target.toPath());
                        }
                    } else {
                        Files.deleteIfExists(source.toPath());
                    }
                    if (target.isFile() && activeModel(ctx).isEmpty()) {
                        setActiveModelLocked(ctx, entry.file);
                        if (!entry.file.equals(activeModel(ctx))) return;
                    }
                    Files.deleteIfExists(marker.toPath());
                    legacy.delete();
                    return;
                }
            } catch (IOException | org.json.JSONException e) {
                Log.w(TAG, "Failed to move the prepared GigaAM v3 model", e);
            }
        }
    }

    static void deleteDirectory(File directory) throws IOException {
        if (!directory.exists()) return;
        try (Stream<Path> paths = Files.walk(directory.toPath())) {
            Iterator<Path> deepestFirst = paths.sorted(Comparator.reverseOrder()).iterator();
            while (deepestFirst.hasNext()) Files.deleteIfExists(deepestFirst.next());
        }
    }

    public static boolean hasAnyModel(Context ctx) {
        return !importedModels(ctx).isEmpty();
    }

    public static File modelsDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "models");
        dir.mkdirs();
        return dir;
    }

    /** File names of the imported models, sorted for display. */
    public static List<String> importedModels(Context ctx) {
        List<String> names = new ArrayList<>();
        boolean onnx = StreamingSettings.runtimePath(ctx) != null;
        File[] files = modelsDir(ctx).listFiles((dir, name) ->
                isGguf(name) || onnx && ModelCatalog.ORDINARY_GIGAAM_V4.equals(name));
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) names.add(f.getName());
            }
        }
        if (onnx) {
            try {
                for (ModelCatalog.Entry entry : ModelCatalog.load(ctx)) {
                    if (entry.isBundle() && isInstalled(ctx, entry)) names.add(entry.file);
                }
            } catch (IOException | org.json.JSONException e) {
                Log.w(TAG, "Failed to read model bundles", e);
            }
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    static boolean isInstalled(Context context, ModelCatalog.Entry entry) {
        if (entry.isStreaming()) return StreamingSettings.hasModel(context);
        File path = new File(modelsDir(context), entry.file);
        if (!entry.isBundle()) return path.isFile();
        for (ModelCatalog.DownloadFile part : entry.bundleFiles) {
            File file = new File(path, part.name);
            if (!file.isFile() || !file.canRead() || file.length() != part.bytes) return false;
        }
        return true;
    }

    static boolean isGguf(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".gguf");
    }

    /**
     * A temporary path unique to one download or import. A shared
     * {@code <file>.part} let two operations overwrite each other and let one
     * rename bytes the other wrote.
     */
    public static File newPartFile(File dest) {
        File dir = dest.getParentFile();
        File part = new File(dir, dest.getName() + "."
                + UUID.randomUUID().toString().replace("-", "") + ".part");
        ACTIVE_PARTS.add(part.getAbsolutePath());
        return part;
    }

    /** Stops treating a temporary path as in use. */
    public static void releasePart(File part) {
        if (part != null) ACTIVE_PARTS.remove(part.getAbsolutePath());
    }

    /**
     * Claims the final path for one download or import. Two operations must
     * never publish to the same file: the later rename would replace the bytes
     * the other one verified, and the checksum marker would describe neither.
     * Returns false when another operation already holds the path.
     *
     * <p>The key is the absolute normalized path, so two spellings of one
     * file, for example {@code dir/model.gguf} and {@code dir/./model.gguf},
     * cannot get separate locks. Normalization is lexical and does no I/O, so
     * claim and release always compute the same key; a failed filesystem call
     * cannot make them disagree. Import additionally rejects path components
     * in the file name, see {@link ModelCatalog#safeFileName(String)}.
     */
    public static boolean claimTarget(File dest) {
        if (dest == null) return false;
        try {
            return ACTIVE_TARGETS.add(targetKey(dest));
        } catch (InvalidPathException e) {
            // A name Java cannot turn into a path, for example one with a NUL
            // byte, must fail the operation instead of escaping as a crash.
            return false;
        }
    }

    /** Releases the final path after the file and its marker are in place. */
    public static void releaseTarget(File dest) {
        if (dest == null) return;
        try {
            ACTIVE_TARGETS.remove(targetKey(dest));
        } catch (InvalidPathException e) {
            // Nothing was claimed under an invalid path, so nothing to free.
        }
    }

    /** One stable key per file, computed without touching the filesystem. */
    private static String targetKey(File dest) {
        return dest.toPath().toAbsolutePath().normalize().toString();
    }

    /**
     * Removes inactive temporary files of downloads and imports: ones left by
     * a process killed mid-operation and ones left by an earlier refused
     * delete. Files of operations still running in this process are kept, so
     * opening a second screen does not delete an active download. A refused
     * delete is logged and does not stop the screen from opening.
     */
    public static void cleanupPartialDownloads(Context ctx) {
        File[] parts = modelsDir(ctx).listFiles((dir, name) -> name.endsWith(".part"));
        if (parts == null) return;
        synchronized (ACTIVE_PARTS) {
            for (File part : parts) {
                if (ACTIVE_PARTS.contains(part.getAbsolutePath())) continue;
                try {
                    deleteDirectory(part);
                } catch (IOException | RuntimeException e) {
                    // A refused delete must not stop the screen from opening.
                    Log.w(TAG, "Failed to delete " + part.getName(), e);
                }
            }
        }
    }

    /** The selected ordinary model, or an empty string. */
    public static String activeModel(Context ctx) {
        File f = new File(ctx.getFilesDir(), ACTIVE_MODEL_FILE);
        if (!f.exists()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    /** The ordinary model for the next recording, or null if none is ready. */
    static String ordinaryModelName(Context ctx) {
        String selection = ensureValidSelection(ctx);
        if (selection.isEmpty()) return null;
        try {
            return ModelCatalog.nameForFile(ModelCatalog.load(ctx), selection);
        } catch (IOException | org.json.JSONException e) {
            Log.w(TAG, "Failed to read model name", e);
            return selection;
        }
    }

    /** Selects an ordinary model; null or "" clears the selection. */
    public static void setActiveModel(Context ctx, String fileName) {
        synchronized (SELECTION_LOCK) {
            setActiveModelLocked(ctx, fileName);
        }
    }

    private static void setActiveModelLocked(Context ctx, String fileName) {
        File filesDir = ctx.getFilesDir();
        File f = new File(filesDir, ACTIVE_MODEL_FILE);
        if (fileName == null || fileName.isEmpty()) {
            f.delete();
            return;
        }
        File tmp = new File(filesDir, ACTIVE_MODEL_FILE + "." + UUID.randomUUID().toString() + ".tmp");
        try {
            Files.write(tmp.toPath(), fileName.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), f.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Log.e(TAG, "Failed to write " + ACTIVE_MODEL_FILE, e);
            tmp.delete();
        }
    }

    /**
     * Remembers that the file was downloaded by the app and matched the
     * catalog checksum. Files imported by the user get no marker, so the UI
     * can say that their checksum was not verified.
     */
    public static void markVerified(Context ctx, String fileName, String sha256) {
        File dir = verifiedDir(ctx);
        try {
            Files.write(new File(dir, fileName + ".sha256").toPath(),
                    sha256.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "Failed to write checksum marker for " + fileName, e);
        }
    }

    public static boolean isVerified(Context ctx, String fileName, String sha256) {
        File f = new File(verifiedDir(ctx), fileName + ".sha256");
        if (!f.exists()) return false;
        try {
            String stored = new String(Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8).trim();
            return stored.equalsIgnoreCase(sha256);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Drops the marker. Returns false when an existing marker could not be
     * deleted: the caller must then stop, because keeping the old marker is
     * worse than refusing to replace the file.
     */
    public static boolean forgetVerified(Context ctx, String fileName) {
        File marker = new File(verifiedDir(ctx), fileName + ".sha256");
        if (!marker.exists()) return true;
        if (marker.delete()) return true;
        Log.w(TAG, "Failed to delete checksum marker for " + fileName);
        return false;
    }

    private static File verifiedDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), VERIFIED_DIR);
        dir.mkdirs();
        return dir;
    }

    /**
     * Keeps the selection pointing at a model that exists. A deleted model
     * falls back to the first available ordinary model. Serialized with
     * {@link #setActiveModel(Context, String)} so background startup never
     * overwrites a newer user selection.
     */
    public static String ensureValidSelection(Context ctx) {
        synchronized (SELECTION_LOCK) {
            String active = activeModel(ctx);
            List<String> names = importedModels(ctx);
            if (!active.isEmpty() && names.contains(active)) return active;
            String fallback = names.isEmpty() ? "" : names.get(0);
            if (!fallback.equals(active)) setActiveModelLocked(ctx, fallback);
            return fallback;
        }
    }
}
