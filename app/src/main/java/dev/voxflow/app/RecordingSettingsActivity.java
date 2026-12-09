package dev.voxflow.app;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.CompoundButton;

import androidx.appcompat.app.AppCompatActivity;

/**
 * Recording options that used to live only on the legacy all-in-one screen.
 *
 * <p>Every switch is a marker file read by the keyboard service and the native
 * capture code, so this screen and a running dictation always agree.
 */
public class RecordingSettingsActivity extends AppCompatActivity {

    private static final int REQUEST_MIC = 42;

    private View micBanner;
    private boolean askedMic;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_recording_settings);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        micBanner = findViewById(R.id.banner_mic_permission);
        findViewById(R.id.btn_grant_mic).setOnClickListener(v -> requestMicPermission());

        bind(R.id.row_auto_record, R.id.switch_auto_record, MarkerPrefs.AUTO_RECORD, false);
        bind(R.id.row_record_background, R.id.switch_record_background, MarkerPrefs.STOP_ON_HIDE, true);
        bind(R.id.row_pause_audio, R.id.switch_pause_audio, MarkerPrefs.PAUSE_AUDIO, false);
        bind(R.id.row_select_transcription, R.id.switch_select_transcription,
                MarkerPrefs.SELECT_TRANSCRIPTION, false);

        CompoundButton hapticsSwitch = findViewById(R.id.switch_haptics);
        hapticsSwitch.setChecked(Haptics.isEnabled(this));
        hapticsSwitch.setOnCheckedChangeListener((button, checked) -> {
            Haptics.setEnabled(this, checked);
            if (checked) Haptics.keyTap(button);
        });
        findViewById(R.id.row_haptics).setOnClickListener(v -> hapticsSwitch.toggle());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshMicBanner();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MIC) {
            refreshMicBanner();
        }
    }

    private void refreshMicBanner() {
        boolean granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        micBanner.setVisibility(granted ? View.GONE : View.VISIBLE);
    }

    private void requestMicPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            refreshMicBanner();
            return;
        }
        if (askedMic && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null));
            startActivity(intent);
            return;
        }
        askedMic = true;
        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_MIC);
    }

    private void bind(int rowId, int switchId, String fileName, boolean inverted) {
        CompoundButton sw = findViewById(switchId);
        sw.setChecked(MarkerPrefs.isEnabled(this, fileName, inverted));
        sw.setOnCheckedChangeListener((button, checked) ->
                MarkerPrefs.setEnabled(this, fileName, inverted, checked));
        findViewById(rowId).setOnClickListener(v -> sw.toggle());
    }
}
