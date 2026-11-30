package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * Start screen for live subtitles.
 *
 * <p>Every blocking reason is a named state with the one action that clears it:
 * no model goes to the model screen, no overlay permission goes to the system
 * switch, and a refused screen capture offers a retry. The app never grabs the
 * screen: Android hands over the sound through its own confirmation dialog.
 */
public class SubtitlesActivity extends AppCompatActivity {

    private static final int PERMISSION_CODE = 1;

    private TextView statusTitle;
    private TextView statusDesc;
    private TextView lengthValue;
    private ImageView statusIcon;
    private Button primaryButton;
    private View settingsButton;

    private MediaProjectionManager projectionManager;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    /** Re-checks the service after a stop, which happens off this screen. */
    private final Runnable stopWatch = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            refresh();
            if (LiveSubtitleService.isRunning()) ui.postDelayed(this, 400);
        }
    };
    /** True between asking for overlay access and coming back from settings. */
    private boolean waitingForOverlay = false;
    private boolean captureDenied = false;
    /** True after a stop request until the service has actually stopped. */
    private boolean stopping = false;

    /**
     * The service can stop while this screen is open: the notification action
     * and the system projection dialog both bypass the button here. Without
     * this the label would stay on "Stop" and the next tap would open a new
     * capture instead of doing nothing.
     */
    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_subtitles);

        statusTitle = findViewById(R.id.text_status_title);
        statusDesc = findViewById(R.id.text_status_desc);
        lengthValue = findViewById(R.id.text_length_value);
        statusIcon = findViewById(R.id.img_status);
        primaryButton = findViewById(R.id.btn_primary);
        settingsButton = findViewById(R.id.btn_settings);
        projectionManager =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.row_length).setOnClickListener(v -> chooseLength());
        settingsButton.setOnClickListener(v -> openBlockingSetting());
        primaryButton.setOnClickListener(v -> onPrimaryAction());

        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (waitingForOverlay) {
            waitingForOverlay = false;
            if (Settings.canDrawOverlays(this)) captureDenied = false;
        }
        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ContextCompat.registerReceiver(this, stateReceiver,
                new IntentFilter(LiveSubtitleService.ACTION_STATE),
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onStop() {
        unregisterReceiver(stateReceiver);
        super.onStop();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(stopWatch);
        super.onPause();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PERMISSION_CODE) return;
        if (resultCode != RESULT_OK || data == null) {
            captureDenied = true;
            refresh();
            return;
        }
        Intent serviceIntent = new Intent(this, LiveSubtitleService.class);
        serviceIntent.setAction(LiveSubtitleService.ACTION_START);
        serviceIntent.putExtra("code", resultCode);
        serviceIntent.putExtra("data", data);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }
        finish();
    }

    private void refresh() {
        if (!LiveSubtitleService.isRunning()) stopping = false;
        int lines = SubtitlePrefs.getMaxLines(this);
        lengthValue.setText(lines == 0
                ? getString(R.string.home_subtitles_all)
                : getString(R.string.home_subtitles_lines, lines));

        if (!LiveSubtitleService.isSupported()) {
            showState(R.drawable.ic_error, R.color.status_warn,
                    getString(R.string.subs_state_unsupported),
                    getString(R.string.subs_unsupported),
                    false, false, 0);
            return;
        }
        if (!ModelStore.hasAnyModel(this)) {
            showState(R.drawable.ic_error, R.color.status_warn,
                    getString(R.string.subs_state_no_model),
                    getString(R.string.subs_state_no_model_desc),
                    false, true, R.string.subs_open_settings);
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            showState(R.drawable.ic_error, R.color.status_warn,
                    getString(R.string.subs_state_overlay),
                    getString(R.string.subs_state_overlay_desc),
                    false, true, R.string.subs_open_settings);
            return;
        }
        if (LiveSubtitleService.isRunning()) {
            showState(R.drawable.ic_check_circle, R.color.status_ok,
                    getString(R.string.subs_state_running),
                    getString(R.string.subs_state_running_desc),
                    true, false, 0);
            // While the service is stopping, a second tap must not fall into
            // the start branch and open a new capture request.
            primaryButton.setText(stopping ? R.string.subs_stopping : R.string.subs_stop);
            primaryButton.setEnabled(!stopping);
            return;
        }
        if (captureDenied) {
            showState(R.drawable.ic_error, R.color.status_warn,
                    getString(R.string.subs_state_denied),
                    getString(R.string.subs_state_denied_desc),
                    true, false, 0);
            primaryButton.setText(R.string.subs_retry);
            return;
        }
        showState(R.drawable.ic_check_circle, R.color.status_ok,
                getString(R.string.subs_state_ready),
                getString(R.string.subs_state_ready_desc),
                true, false, 0);
        primaryButton.setText(R.string.subs_start);
    }

    private void showState(int icon, int tint, String title, String desc,
                           boolean showPrimary, boolean showSettings, int settingsLabel) {
        // A stop request disables the button until the service has actually
        // stopped. Every other state must bring it back, otherwise the screen
        // stays locked on "Start" after the service ends.
        primaryButton.setEnabled(true);
        statusIcon.setImageResource(icon);
        statusIcon.setImageTintList(android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, tint)));
        statusTitle.setText(title);
        statusDesc.setText(desc);
        primaryButton.setVisibility(showPrimary ? View.VISIBLE : View.GONE);
        settingsButton.setVisibility(showSettings ? View.VISIBLE : View.GONE);
        if (showSettings && settingsLabel != 0) {
            ((Button) settingsButton).setText(settingsLabel);
        }
    }

    private void onPrimaryAction() {
        if (LiveSubtitleService.isRunning()) {
            if (stopping) return;
            stopping = true;
            Intent stop = new Intent(this, LiveSubtitleService.class);
            stop.setAction(LiveSubtitleService.ACTION_STOP);
            startService(stop);
            refresh();
            // The service finishes the capture in its own thread; refresh once
            // it has stopped so the button cannot stay on "Stop".
            ui.removeCallbacks(stopWatch);
            ui.postDelayed(stopWatch, 300);
            return;
        }
        if (!ModelStore.hasAnyModel(this)) {
            startActivity(new Intent(this, ModelsActivity.class));
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            openOverlaySettings();
            return;
        }
        if (projectionManager == null) return;
        startActivityForResult(projectionManager.createScreenCaptureIntent(), PERMISSION_CODE);
    }

    private void openBlockingSetting() {
        if (!ModelStore.hasAnyModel(this)) {
            startActivity(new Intent(this, ModelsActivity.class));
        } else {
            openOverlaySettings();
        }
    }

    private void openOverlaySettings() {
        waitingForOverlay = true;
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        }
    }

    private void chooseLength() {
        String[] options = {
                getString(R.string.home_subtitles_lines, 2),
                getString(R.string.home_subtitles_lines, 4),
                getString(R.string.home_subtitles_all)
        };
        int current = SubtitlePrefs.getMaxLines(this);
        int checked = current == 4 ? 1 : current == 0 ? 2 : 0;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.home_subtitles_title)
                .setSingleChoiceItems(options, checked, (d, which) -> {
                    SubtitlePrefs.setMaxLines(this, which == 0 ? 2 : which == 1 ? 4 : 0);
                    d.dismiss();
                    refresh();
                })
                .setNegativeButton(R.string.file_cancel, null)
                .show();
    }
}
