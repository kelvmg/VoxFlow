package dev.voxflow.app;

import android.content.Context;
import android.content.pm.ApplicationInfo;

import java.io.File;

import dalvik.system.BaseDexClassLoader;

final class StreamingSettings {
    private static final String DIRECTORY = "stream-320-int8";
    private static final String[] MODEL_FILES = {
            "rnnt_320ms_stream_frontend.onnx",
            "rnnt_320ms_stream_step.onnx",
            "rnnt_320ms_e2e_decoder.onnx",
            "rnnt_320ms_e2e_joint.onnx",
            "rnnt_320ms_e2e_tokenizer.model"
    };

    private StreamingSettings() {}

    static boolean available(Context context) {
        return (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    static boolean enabled(Context context) {
        return available(context) && MarkerPrefs.isEnabled(context, MarkerPrefs.STREAMING_MODE, false);
    }

    static File modelDirectory(Context context) {
        File parent = context.getExternalFilesDir(null);
        return parent == null ? null : new File(parent, DIRECTORY);
    }

    static boolean hasModel(File directory) {
        if (directory == null) return false;
        for (String name : MODEL_FILES) {
            File file = new File(directory, name);
            if (!file.isFile() || !file.canRead() || file.length() == 0) return false;
        }
        return true;
    }

    static String expectedPath(Context context, File directory) {
        return directory != null ? directory.getAbsolutePath()
                : "Android/data/" + context.getPackageName() + "/files/" + DIRECTORY;
    }

    static String runtimePath(Context context) {
        ClassLoader loader = context.getClassLoader();
        return loader instanceof BaseDexClassLoader
                ? ((BaseDexClassLoader) loader).findLibrary("onnxruntime") : null;
    }
}
