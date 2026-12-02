package dev.voxflow.app;

import android.content.Context;
import android.util.Log;

import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import dalvik.system.BaseDexClassLoader;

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

    static void cleanupIncompleteInstall(Context context) {
        ModelCatalog.Entry model = catalogModel(context);
        if (model == null) return;
        File directory = modelDirectory(context, model);
        try {
            if (!hasFiles(directory, model)) {
                MarkerPrefs.setEnabled(context, MarkerPrefs.STREAMING_MODE, false, false);
                deleteDirectory(directory);
            }
            deleteDirectory(new File(directory.getPath() + ".part"));
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Failed to clean up an incomplete streaming model", e);
        }
        File archive = new File(context.getCacheDir(), model.file);
        ModelDownloader.deleteQuietly(archive);
        ModelDownloader.deleteQuietly(new File(archive.getPath() + ".part"));
    }

    /** Publishes the complete model atomically after ModelDownloader verified the archive. */
    static synchronized void installVerifiedArchive(Context context, ModelCatalog.Entry model,
                                                    File archive, BooleanSupplier cancelled)
            throws IOException {
        File directory = modelDirectory(context, model);
        if (hasFiles(directory, model)) return;
        File staging = new File(directory.getPath() + ".part");
        deleteDirectory(staging);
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
                        if (cancelled.getAsBoolean()) throw new InterruptedIOException();
                        if (count > remaining) throw new IOException("Too much model data: " + name);
                        output.write(buffer, 0, count);
                        remaining -= count;
                    }
                    if (remaining != 0) throw new IOException("Incomplete model file: " + name);
                }
            }
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            deleteDirectory(directory);
            Files.move(staging.toPath(), directory.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            deleteDirectory(staging);
        }
    }

    static synchronized void remove(Context context) throws IOException {
        File directory = modelDirectory(context);
        if (directory == null) return;
        MarkerPrefs.setEnabled(context, MarkerPrefs.STREAMING_MODE, false, false);
        deleteDirectory(directory);
        deleteDirectory(new File(directory.getPath() + ".part"));
    }

    private static void deleteDirectory(File directory) throws IOException {
        if (!directory.exists()) return;
        try (Stream<Path> paths = Files.walk(directory.toPath())) {
            Iterator<Path> deepestFirst = paths.sorted(Comparator.reverseOrder()).iterator();
            while (deepestFirst.hasNext()) Files.deleteIfExists(deepestFirst.next());
        }
    }

    static String runtimePath(Context context) {
        ClassLoader loader = context.getClassLoader();
        return loader instanceof BaseDexClassLoader
                ? ((BaseDexClassLoader) loader).findLibrary("onnxruntime") : null;
    }
}
