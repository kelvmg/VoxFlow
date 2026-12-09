package dev.voxflow.app;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;

/**
 * Recording options stored as marker files in {@code filesDir}.
 *
 * <p>The keyboard service and the native code read the same files, so the
 * switches cannot drift from what a running capture does. A missing file means
 * "off" unless the option is inverted and therefore on by default.
 */
final class MarkerPrefs {

    static final String AUTO_RECORD = "auto_record";
    static final String SELECT_TRANSCRIPTION = "select_transcription";
    static final String PAUSE_AUDIO = "pause_audio";
    static final String STOP_ON_HIDE = "stop_on_hide";
    static final String HAPTICS_OFF = "haptics_off";
    static final String STREAMING_MODE = "streaming_mode";

    private static final String TAG = "VoxFlow";

    private MarkerPrefs() {
    }

    static boolean isEnabled(Context context, String fileName, boolean inverted) {
        return marker(context, fileName).exists() != inverted;
    }

    static void setEnabled(Context context, String fileName, boolean inverted, boolean enabled) {
        File marker = marker(context, fileName);
        boolean shouldExist = enabled != inverted;
        if (shouldExist) {
            try {
                marker.createNewFile();
            } catch (IOException e) {
                Log.e(TAG, "Failed to create " + fileName + " file", e);
            }
        } else {
            marker.delete();
        }
    }

    private static File marker(Context context, String fileName) {
        return new File(context.getFilesDir(), fileName);
    }
}
