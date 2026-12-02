package dev.voxflow.app;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;

import dalvik.system.BaseDexClassLoader;

final class StreamingSettings {
    private static final String TAG = "StreamingSettings";
    private static final String ASSET_DIR = "stream-320-int8";
    // Separate installations of model revisions, including packages with equal file sizes.
    private static final String MODEL_DIR = ASSET_DIR + "-93212c7b";
    private static final String[] MODEL_FILES = {
            "rnnt_320ms_stream_frontend.onnx",
            "rnnt_320ms_stream_step.onnx",
            "rnnt_320ms_e2e_decoder.onnx",
            "rnnt_320ms_e2e_joint.onnx",
            "rnnt_320ms_e2e_tokenizer.model"
    };
    private static final long[] MODEL_SIZES = {979466, 240405989, 1159270, 687998, 14686};

    private StreamingSettings() {}

    static boolean available(Context context) {
        if (runtimePath(context) == null) return false;
        try {
            String[] entries = context.getAssets().list(ASSET_DIR);
            if (entries == null) return false;
            List<String> names = Arrays.asList(entries);
            return names.containsAll(Arrays.asList(MODEL_FILES));
        } catch (IOException e) {
            Log.w(TAG, "Could not list bundled streaming assets", e);
            return false;
        }
    }

    static boolean enabled(Context context) {
        return MarkerPrefs.isEnabled(context, MarkerPrefs.STREAMING_MODE, false)
                && available(context);
    }

    static File modelDirectory(Context context) {
        return new File(context.getNoBackupFilesDir(), MODEL_DIR);
    }

    static boolean hasModel(File directory) {
        for (int i = 0; i < MODEL_FILES.length; i++) {
            if (!isComplete(new File(directory, MODEL_FILES[i]), MODEL_SIZES[i])) return false;
        }
        return true;
    }

    // Called on a worker. The APK dispatcher provides signed, build-verified
    // assets. Each file becomes visible only after it has been copied in full.
    static synchronized void prepare(Context context) throws IOException {
        File directory = modelDirectory(context);
        Files.createDirectories(directory.toPath());
        for (int i = 0; i < MODEL_FILES.length; i++) {
            String name = MODEL_FILES[i];
            File dest = new File(directory, name);
            File part = new File(directory, name + ".part");
            Files.deleteIfExists(part.toPath());
            if (isComplete(dest, MODEL_SIZES[i])) continue;
            try {
                try (InputStream source = context.getAssets().open(ASSET_DIR + "/" + name)) {
                    long copied = Files.copy(source, part.toPath());
                    if (copied != MODEL_SIZES[i]) throw new IOException("Wrong asset size: " + name);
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
