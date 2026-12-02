package dev.voxflow.app;

import android.content.Context;

import dalvik.system.BaseDexClassLoader;

final class OnnxRuntimeLibrary {
    private OnnxRuntimeLibrary() {}

    static String path(Context context) {
        ClassLoader loader = context.getClassLoader();
        return loader instanceof BaseDexClassLoader
                ? ((BaseDexClassLoader) loader).findLibrary("onnxruntime") : null;
    }
}
