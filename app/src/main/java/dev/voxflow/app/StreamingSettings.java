package dev.voxflow.app;

import android.content.Context;
import android.util.Log;
import dalvik.system.BaseDexClassLoader;

import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class StreamingSettings {
    private static final String TAG = "StreamingSettings";
    private static final String MODEL_DIR = "stream-320-int8";

    private StreamingSettings() {}

    static ModelCatalog.Entry catalogModel(Context context) {
        try {
            for (ModelCatalog.Entry entry : ModelCatalog.load(context)) {
                if (entry.isStreaming()) return entry;
            }
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Could not read the streaming model catalog entry", e);
        }
        return null;
    }

    static boolean available(Context context) {
        return runtimePath(context) != null && catalogModel(context) != null;
    }

    static boolean enabled(Context context) {
        return MarkerPrefs.isEnabled(context, MarkerPrefs.STREAMING_MODE, false)
                && available(context) && hasModel(context);
    }

    static File modelDirectory(Context context) {
        ModelCatalog.Entry model = catalogModel(context);
        return model == null ? null : modelDirectory(context, model);
    }

    private static File modelDirectory(Context context, ModelCatalog.Entry model) {
        // Keep the 0.7.0 directory name so previously prepared models survive upgrades.
        return new File(context.getNoBackupFilesDir(), MODEL_DIR + "-" + model.sha256);
    }

    static boolean hasModel(Context context) {
        ModelCatalog.Entry model = catalogModel(context);
        return model != null && hasFiles(modelDirectory(context, model), model);
    }

    private static boolean hasFiles(File directory, ModelCatalog.Entry model) {
        for (Map.Entry<String, Long> part : model.streamingFiles.entrySet()) {
            File file = new File(directory, part.getKey());
            if (!file.isFile() || !file.canRead() || file.length() != part.getValue()) return false;
        }
        return true;
    }

    static long installedBytes(ModelCatalog.Entry model) {
        long bytes = 0;
        for (long size : model.streamingFiles.values()) bytes += size;
        return bytes;
    }

    static synchronized void cleanupIncompleteInstall(Context context) {
        ModelCatalog.Entry model = catalogModel(context);
        if (model == null) return;
        File archive = new File(context.getCacheDir(), model.file);
        // Never remove files belonging to a streaming model download already started
        // in this process (important now that App startup maintenance runs async).
        if (!ModelStore.claimTarget(archive)) return;
        try {
            File directory = modelDirectory(context, model);
            try {
                if (!hasFiles(directory, model)) {
                    MarkerPrefs.setEnabled(context, MarkerPrefs.STREAMING_MODE, false, false);
                    ModelStore.deleteDirectory(directory);
                }
                ModelStore.deleteDirectory(new File(directory.getPath() + ".part"));
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Failed to clean up an incomplete streaming model", e);
            }
            ModelDownloader.deleteQuietly(archive);
            ModelDownloader.deleteQuietly(new File(archive.getPath() + ".part"));
        } finally {
            ModelStore.releaseTarget(archive);
        }
    }

    /** Publishes the complete model atomically after ModelDownloader verified the archive. */
    static synchronized void installVerifiedArchive(Context context, ModelCatalog.Entry model,
                                                    File archive, ModelDownloader downloader)
            throws IOException {
        File directory = modelDirectory(context, model);
        if (hasFiles(directory, model)) return;
        File staging = new File(directory.getPath() + ".part");
        ModelStore.deleteDirectory(staging);
        Files.createDirectory(staging.toPath());
        try (ZipFile zip = new ZipFile(archive)) {
            byte[] buffer = new byte[64 * 1024];
            for (Map.Entry<String, Long> part : model.streamingFiles.entrySet()) {
                String name = part.getKey();
                long expected = part.getValue();
                ZipEntry entry = zip.getEntry(name);
                if (entry == null || entry.isDirectory() || entry.getSize() != expected) {
                    throw new IOException("Unexpected model file: " + name);
                }
                // The exact output paths come from the app's catalog, never from ZIP paths.
                try (InputStream source = zip.getInputStream(entry);
                     OutputStream output = Files.newOutputStream(new File(staging, name).toPath())) {
                    long remaining = expected;
                    int count;
                    while ((count = source.read(buffer)) != -1) {
                        if (downloader.isCancelled()) throw new InterruptedIOException();
                        if (count > remaining) throw new IOException("Too much model data: " + name);
                        output.write(buffer, 0, count);
                        remaining -= count;
                    }
                    if (remaining != 0) throw new IOException("Incomplete model file: " + name);
                }
            }
            ModelStore.deleteDirectory(directory);
            downloader.publishInstallation(staging.toPath(), directory.toPath());
        } finally {
            ModelStore.deleteDirectory(staging);
        }
    }

    static synchronized void remove(Context context) throws IOException {
        File directory = modelDirectory(context);
        if (directory == null) return;
        MarkerPrefs.setEnabled(context, MarkerPrefs.STREAMING_MODE, false, false);
        ModelStore.deleteDirectory(directory);
        ModelStore.deleteDirectory(new File(directory.getPath() + ".part"));
    }

    static String runtimePath(Context context) {
        ClassLoader loader = context.getClassLoader();
        return loader instanceof BaseDexClassLoader
                ? ((BaseDexClassLoader) loader).findLibrary("onnxruntime") : null;
    }
}
