package dev.voxflow.app;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import dalvik.system.BaseDexClassLoader;

final class StreamingSettings {
    private static final String TAG = "StreamingSettings";
    private static final String ASSET_DIR = "stream-320-int8";
    private static volatile ModelAssets cachedAssets;

    private StreamingSettings() {}

    private static final class ModelAssets {
        final String revision;
        final Map<String, Long> sizes;

        ModelAssets(String revision, Map<String, Long> sizes) {
            this.revision = revision;
            this.sizes = sizes;
        }
    }

    private static ModelAssets assets(Context context) {
        ModelAssets existing = cachedAssets;
        if (existing != null) return existing;
        try (InputStream source = context.getAssets().open(ASSET_DIR + "/manifest.properties")) {
            Properties properties = new Properties();
            properties.load(source);
            String revision = (String) properties.remove("revision");
            if (revision == null || !revision.matches("[0-9a-f]{64}")) return null;
            Map<String, Long> sizes = new TreeMap<>();
            for (String name : properties.stringPropertyNames()) {
                long size = Long.parseLong(properties.getProperty(name));
                if (size <= 0 || !name.matches("rnnt_320ms_[a-z0-9_]+\\.(onnx|model)")) return null;
                sizes.put(name, size);
            }
            if (sizes.size() != 5) return null;
            ModelAssets model = new ModelAssets(revision, sizes);
            cachedAssets = model;
            return model;
        } catch (IOException | IllegalArgumentException e) {
            Log.w(TAG, "Could not read built-in streaming model metadata", e);
            return null;
        }
    }

    static boolean available(Context context) {
        return runtimePath(context) != null && assets(context) != null;
    }

    static boolean enabled(Context context) {
        return MarkerPrefs.isEnabled(context, MarkerPrefs.STREAMING_MODE, false)
                && available(context) && hasModel(context);
    }

    static File modelDirectory(Context context) {
        ModelAssets model = assets(context);
        return model == null ? null : modelDirectory(context, model);
    }

    private static File modelDirectory(Context context, ModelAssets model) {
        return new File(context.getNoBackupFilesDir(), ASSET_DIR + "-" + model.revision);
    }

    static boolean hasModel(Context context) {
        ModelAssets model = assets(context);
        if (model == null) return false;
        File directory = modelDirectory(context, model);
        for (Map.Entry<String, Long> entry : model.sizes.entrySet()) {
            if (!isComplete(new File(directory, entry.getKey()), entry.getValue())) return false;
        }
        return true;
    }

    // Each build-verified file becomes visible only after a complete local copy.
    static synchronized void prepare(Context context) throws IOException {
        ModelAssets model = assets(context);
        if (model == null) throw new IOException("Missing built-in streaming model");
        File directory = modelDirectory(context, model);
        Files.createDirectories(directory.toPath());
        for (Map.Entry<String, Long> entry : model.sizes.entrySet()) {
            String name = entry.getKey();
            long size = entry.getValue();
            File dest = new File(directory, name);
            File part = new File(directory, name + ".part");
            Files.deleteIfExists(part.toPath());
            if (isComplete(dest, size)) continue;
            try {
                try (InputStream source = context.getAssets().open(ASSET_DIR + "/" + name)) {
                    long copied = Files.copy(source, part.toPath());
                    if (copied != size) throw new IOException("Wrong asset size: " + name);
                }
                Files.move(part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(part.toPath());
            }
        }
    }

    private static boolean isComplete(File file, long bytes) {
        return file.isFile() && file.canRead() && file.length() == bytes;
    }

    static String runtimePath(Context context) {
        ClassLoader loader = context.getClassLoader();
        return loader instanceof BaseDexClassLoader
                ? ((BaseDexClassLoader) loader).findLibrary("onnxruntime") : null;
    }
}
