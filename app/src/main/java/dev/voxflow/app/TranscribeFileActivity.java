package dev.voxflow.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.Locale;

/**
 * One audio file in, text out.
 *
 * <p>The screen never copies on its own: a finished transcript waits until the
 * user taps "Copy text". A file that produced nothing leaves the exact reason
 * in a card and a way to pick another file, so a silent or unreadable file is
 * not mistaken for a broken model.
 */
public class TranscribeFileActivity extends AppCompatActivity {

    private static final String TAG = "VoxFlow";

    static {
        try {
            System.loadLibrary("c++_shared");
            System.loadLibrary("voxflow");
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to load native libraries", e);
        }
    }

    private View privacyLine;
    private View fileCard;
    private View loadingCard;
    private View errorCard;
    private View resultCard;
    private View copyButton;
    private View chooseButton;
    private View settingsButton;
    private TextView fileNameView;
    private TextView fileStateView;
    private TextView loadingText;
    private TextView errorText;
    private TextView errorDesc;
    private TextView resultText;

    private Uri audioUri;
    private long durationUs = 0;
    private boolean decodeStarted = false;
    private boolean finished = false;
    private boolean failed = false;
    private volatile boolean cancelled = false;
    private volatile long decodedSamples = 0;
    private Thread decodeThread;

    private final ActivityResultLauncher<String[]> pickFile =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                try {
                    getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException ignored) {
                    // Some providers hand out a one-shot grant; reading still works now.
                }
                audioUri = uri;
                startOver();
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.transcribe_file_activity);

        privacyLine = findViewById(R.id.privacy_line);
        fileCard = findViewById(R.id.card_file);
        loadingCard = findViewById(R.id.card_loading);
        errorCard = findViewById(R.id.card_error);
        resultCard = findViewById(R.id.result_card);
        copyButton = findViewById(R.id.btn_copy);
        chooseButton = findViewById(R.id.btn_choose);
        settingsButton = findViewById(R.id.btn_open_settings);
        fileNameView = findViewById(R.id.text_file_name);
        fileStateView = findViewById(R.id.text_file_state);
        loadingText = findViewById(R.id.text_loading);
        errorText = findViewById(R.id.text_error);
        errorDesc = findViewById(R.id.text_error_desc);
        resultText = findViewById(R.id.txt_result);

        findViewById(R.id.btn_back).setOnClickListener(v -> confirmExit());
        findViewById(R.id.btn_cancel_work).setOnClickListener(v -> finish());
        chooseButton.setOnClickListener(v -> pickFile.launch(new String[]{"audio/*"}));
        settingsButton.setOnClickListener(v ->
                startActivity(new Intent(this, ModelsActivity.class)));
        copyButton.setOnClickListener(v -> copyResult());

        applyIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Another file was shared while this screen is open (singleTask): start
        // over with it instead of silently keeping the previous result.
        setIntent(intent);
        recreate();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // Stops the decoder thread at the next block and the native side before
        // its next model run.
        cancelled = true;
        try {
            cleanupNative(this);
        } catch (Throwable t) {
            // Native may not have been initialised yet.
        }
    }

    @Override
    public void onBackPressed() {
        confirmExit();
    }

    /** Picks the shared file, or shows the empty state when there is none. */
    private void applyIntent(Intent intent) {
        audioUri = extractUri(intent);
        startOver();
    }

    private Uri extractUri(Intent intent) {
        if (intent == null) return null;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            return intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        if (Intent.ACTION_VIEW.equals(action)) {
            return intent.getData();
        }
        return null;
    }

    private void startOver() {
        decodeStarted = false;
        finished = false;
        failed = false;
        cancelled = false;
        decodedSamples = 0;
        durationUs = 0;

        privacyLine.setVisibility(View.GONE);
        loadingCard.setVisibility(View.GONE);
        errorCard.setVisibility(View.GONE);
        resultCard.setVisibility(View.GONE);
        copyButton.setVisibility(View.GONE);
        chooseButton.setVisibility(View.GONE);
        settingsButton.setVisibility(View.GONE);

        if (audioUri == null) {
            fileCard.setVisibility(View.GONE);
            showFailure(getString(R.string.file_error_no_file),
                    getString(R.string.file_error_no_file_desc), true);
            return;
        }

        fileCard.setVisibility(View.VISIBLE);
        fileNameView.setText(displayName(audioUri));
        durationUs = readDuration(audioUri);
        setFileState(R.string.file_state_preparing);

        if (!ModelStore.hasAnyModel(this)) {
            showFailure(getString(R.string.file_error_no_model),
                    getString(R.string.file_error_no_model_desc), true);
            return;
        }

        privacyLine.setVisibility(View.VISIBLE);
        loadingCard.setVisibility(View.VISIBLE);
        loadingText.setText(R.string.file_loading_model);
        initNative(this);
    }

    /** Called from Rust when the engine reports its state. */
    public void onStatusUpdate(String status) {
        runOnUiThread(() -> {
            if (status != null && status.startsWith("Ready")) {
                // A later "Ready" after a settings reload must not start a
                // second decode of the same file.
                if (!decodeStarted) {
                    decodeStarted = true;
                    loadingText.setText(R.string.file_transcribing);
                    startDecodeAndTranscribe();
                }
            } else if (status != null && status.startsWith("Error")) {
                showFailure(getString(R.string.file_error_no_model),
                        ModelStore.displayStatus(this, status), true);
            } else if (!decodeStarted && status != null) {
                loadingText.setText(R.string.file_loading_model);
            }
        });
    }

    /** Called from Rust (decoder thread) with the text transcribed so far. */
    public void onPartialText(String text) {
        runOnUiThread(() -> {
            if (finished || failed) return;
            resultCard.setVisibility(View.VISIBLE);
            resultText.setText(text);
        });
    }

    /** Called from Rust with the final transcript. */
    public void onTextTranscribed(String text) {
        runOnUiThread(() -> {
            if (finished) return;
            if (text == null || text.trim().isEmpty()) {
                showFailure(getString(R.string.file_error_no_speech), null, true);
                return;
            }
            finished = true;
            privacyLine.setVisibility(View.GONE);
            loadingCard.setVisibility(View.GONE);
            resultCard.setVisibility(View.VISIBLE);
            resultText.setText(text);
            copyButton.setVisibility(View.VISIBLE);
            setFileState(R.string.file_state_ready);
        });
    }

    private void startDecodeAndTranscribe() {
        final Uri uri = audioUri;
        if (uri == null) return;
        decodeThread = new Thread(() -> {
            AudioFileDecoder decoder = new AudioFileDecoder(this, uri);
            try {
                long produced = decoder.decode((samples, length) -> {
                    if (cancelled) return false;
                    postProgress(decoder.durationUs());
                    boolean keepGoing = pushSamples(this, samples, length);
                    decodedSamples += length;
                    return keepGoing && !cancelled;
                }, () -> cancelled);
                if (cancelled) return;
                if (produced == 0) {
                    runOnUiThread(() -> showFailure(
                            getString(R.string.file_error_read), null, true));
                    return;
                }
                runOnUiThread(() -> loadingText.setText(R.string.file_transcribing));
                finishSamples(this);
            } catch (Exception e) {
                Log.e(TAG, "Error decoding audio", e);
                if (!cancelled) {
                    runOnUiThread(() -> showFailure(
                            getString(R.string.file_error_read), null, true));
                }
            }
        }, "transcribe-file");
        decodeThread.start();
    }

    /** Shows how far transcription got, against the file duration when known. */
    private void postProgress(long durationUs) {
        long doneSec = decodedSamples / AudioFileDecoder.TARGET_RATE;
        String msg = durationUs > 0
                ? getString(R.string.file_transcribing_progress,
                        formatTime(doneSec), formatTime(durationUs / 1_000_000))
                : getString(R.string.file_transcribing_at, formatTime(doneSec));
        runOnUiThread(() -> {
            if (!finished && !failed) loadingText.setText(msg);
        });
    }

    private void showFailure(String title, String description, boolean offerWayOut) {
        failed = true;
        privacyLine.setVisibility(View.GONE);
        loadingCard.setVisibility(View.GONE);
        resultCard.setVisibility(View.GONE);
        copyButton.setVisibility(View.GONE);
        errorText.setText(title);
        if (description == null || description.isEmpty()) {
            errorDesc.setVisibility(View.GONE);
        } else {
            errorDesc.setVisibility(View.VISIBLE);
            errorDesc.setText(description);
        }
        errorCard.setVisibility(View.VISIBLE);
        setFileState(R.string.file_state_failed);
        chooseButton.setVisibility(offerWayOut ? View.VISIBLE : View.GONE);
        settingsButton.setVisibility(offerWayOut ? View.VISIBLE : View.GONE);
    }

    private void setFileState(int stateRes) {
        String duration = durationUs > 0 ? formatTime(durationUs / 1_000_000) : "";
        String state = getString(stateRes);
        fileStateView.setText(duration.isEmpty()
                ? state
                : getString(R.string.file_state_line, duration, state));
    }

    private void copyResult() {
        String text = resultText.getText().toString();
        if (text.isEmpty()) return;
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("Transcription", text));
        Toast.makeText(this, R.string.file_copied_text, Toast.LENGTH_SHORT).show();
    }

    private void confirmExit() {
        boolean working = !finished && !failed && audioUri != null;
        if (!working) {
            finish();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.file_stop_title)
                .setMessage(R.string.file_stop_body)
                .setPositiveButton(R.string.file_stop_confirm, (d, w) -> finish())
                .setNegativeButton(R.string.file_cancel, null)
                .show();
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) name = cursor.getString(column);
            }
        } catch (RuntimeException ignored) {
            // Fall back to the last path segment.
        }
        if (name == null || name.isEmpty()) {
            name = uri.getLastPathSegment();
        }
        return name == null || name.isEmpty()
                ? getString(R.string.file_error_no_file) : name;
    }

    private long readDuration(Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(this, uri);
            String value = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION);
            return value == null ? 0 : Long.parseLong(value) * 1000L;
        } catch (RuntimeException e) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Nothing to release.
            }
        }
    }

    private static String formatTime(long seconds) {
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    // Native methods
    private native void initNative(TranscribeFileActivity activity);
    private native void cleanupNative(TranscribeFileActivity self);
    private native boolean pushSamples(TranscribeFileActivity self, float[] samples, int length);
    private native void finishSamples(TranscribeFileActivity self);
}
