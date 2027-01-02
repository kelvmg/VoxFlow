package dev.voxflow.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.snackbar.Snackbar;

import java.util.ArrayList;
import java.util.List;

/**
 * Shared microphone permission flow: tracks prior requests across activity restarts,
 * opens system app settings directly when the user has permanently denied access,
 * and shows a recovery Snackbar with a 1-tap Settings action on denial.
 */
final class MicPermissionHelper {
    private static final String PREFS = "voxflow_permission_prefs";
    private static final String KEY_MIC_ASKED = "mic_permission_asked";

    private MicPermissionHelper() {}

    static boolean hasMicPermission(@NonNull Context context) {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean wasMicAsked(@NonNull Context context) {
        return prefs(context).getBoolean(KEY_MIC_ASKED, false);
    }

    static void markMicAsked(@NonNull Context context) {
        prefs(context).edit().putBoolean(KEY_MIC_ASKED, true).apply();
    }

    /**
     * Requests RECORD_AUDIO (plus any optional extra permissions), or opens system app settings
     * directly if the user previously denied permission with "Don't ask again".
     *
     * @return true if a system permission dialog was launched, false if already granted or routed to Settings.
     */
    static boolean requestMicOrOpenSettings(@NonNull Activity activity, int requestCode,
                                            @Nullable String... extraPermissions) {
        if (hasMicPermission(activity)) {
            return false;
        }
        if (wasMicAsked(activity)
                && !activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            openAppSettings(activity);
            return false;
        }
        markMicAsked(activity);
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.RECORD_AUDIO);
        if (extraPermissions != null) {
            for (String extra : extraPermissions) {
                if (extra != null && !extra.isEmpty() && !perms.contains(extra)) {
                    perms.add(extra);
                }
            }
        }
        activity.requestPermissions(perms.toArray(new String[0]), requestCode);
        return true;
    }

    /**
     * Shows a denial Snackbar with a Settings action so permanently denied users are never dead-ended.
     */
    static void showDeniedSnackbar(@NonNull Activity activity, @Nullable View anchor) {
        if (anchor == null || activity.isFinishing() || activity.isDestroyed()) return;
        Snackbar.make(anchor, R.string.recorder_mic_needed, Snackbar.LENGTH_LONG)
                .setAction(R.string.nav_settings, v -> openAppSettings(activity))
                .show();
    }

    static void openAppSettings(@NonNull Context context) {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.getPackageName(), null));
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        context.startActivity(intent);
    }

    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
