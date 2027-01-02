package dev.voxflow.app;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import java.util.List;
import java.util.concurrent.ExecutorService;

/**
 * Handles SAF audio file import for {@link HomeActivity}: background probing,
 * confirmation dialog (save only vs save and transcribe), SQLite insertion, and
 * background transcription enqueueing.
 */
final class HomeAudioImportCoordinator {

    interface Host {
        boolean isAlive();
        boolean hasSpeechModel();
        void onImportCommitted(long entryId);
    }

    private final Context context;
    private final JournalStore store;
    private final ExecutorService bgExecutor;
    private final Handler mainHandler;
    private final Host host;

    HomeAudioImportCoordinator(Context context,
                               JournalStore store,
                               ExecutorService bgExecutor,
                               Handler mainHandler,
                               Host host) {
        this.context = context;
        this.store = store;
        this.bgExecutor = bgExecutor;
        this.mainHandler = mainHandler;
        this.host = host;
    }

    void handleUri(Uri uri) {
        if (uri == null) return;
        Toast.makeText(context, R.string.transcribe_notif_starting, Toast.LENGTH_SHORT).show();
        bgExecutor.execute(() -> {
            AudioImporter.ProbeResult result = AudioImporter.copyAndProbe(context, uri);
            mainHandler.post(() -> {
                if (!host.isAlive()) {
                    if (result.ok) AudioImporter.safeDelete(result.copiedFile);
                    return;
                }
                if (!result.ok) {
                    Toast.makeText(context, importErrorRes(result.errorCode), Toast.LENGTH_LONG).show();
                    return;
                }
                showImportConfirmationDialog(result);
            });
        });
    }

    private void showImportConfirmationDialog(AudioImporter.ProbeResult probe) {
        String title = AudioImporter.stripExtension(probe.displayName);
        if (title.isEmpty()) {
            title = context.getString(R.string.recorder_default_title, RecorderMark.formatTime(probe.durationMs));
        }
        final String finalTitle = title;
        boolean hasModel = host.hasSpeechModel();
        StringBuilder msg = new StringBuilder();
        msg.append(probe.displayName).append("\n")
                .append(RecorderMark.formatTime(probe.durationMs))
                .append(" · ")
                .append(RecorderMark.formatBytes(probe.sizeBytes));
        if (probe.exceedsTranscribeLimit) {
            msg.append("\n\n").append(context.getString(R.string.recorder_import_limit_note));
        }

        AlertDialog.Builder b = new AlertDialog.Builder(context)
                .setTitle(R.string.recorder_import_title)
                .setMessage(msg.toString())
                .setNegativeButton(android.R.string.cancel, (d, w) -> AudioImporter.safeDelete(probe.copiedFile))
                .setOnCancelListener(d -> AudioImporter.safeDelete(probe.copiedFile));

        if (hasModel && !probe.exceedsTranscribeLimit) {
            b.setPositiveButton(R.string.recorder_import_save_and_transcribe, (d, w) ->
                    commitImportedRecording(probe, finalTitle, true));
            b.setNeutralButton(R.string.recorder_import_save_only, (d, w) ->
                    commitImportedRecording(probe, finalTitle, false));
        } else {
            b.setPositiveButton(R.string.recorder_import_save_only, (d, w) ->
                    commitImportedRecording(probe, finalTitle, false));
        }
        b.show();
    }

    private void commitImportedRecording(AudioImporter.ProbeResult probe, String title, boolean transcribe) {
        long entryId = store.insertRecording(
                title,
                "",
                probe.copiedFile.getName(),
                probe.sizeBytes,
                probe.durationMs,
                "",
                "",
                probe.peaksJson);
        if (entryId <= 0) {
            AudioImporter.safeDelete(probe.copiedFile);
            Toast.makeText(context, R.string.recorder_import_err_read, Toast.LENGTH_LONG).show();
            return;
        }
        if (transcribe) {
            try {
                List<DialogueSettings.InstalledModel> installed =
                        DialogueSettings.listInstalledModels(context, ModelCatalog.load(context));
                String lang = DialogueSettings.getLangA(context);
                DialogueSettings.InstalledModel model = DialogueSettings.resolveModel(installed, lang, "");
                if (model != null) {
                    VoxFlowJobQueue.enqueueTranscription(context, entryId, model, lang);
                }
            } catch (Exception ignored) {
            }
        }
        host.onImportCommitted(entryId);
    }

    static int importErrorRes(AudioImporter.ErrorCode code) {
        switch (code) {
            case EMPTY_FILE: return R.string.recorder_import_err_empty;
            case NO_AUDIO_TRACK: return R.string.recorder_import_err_no_track;
            case UNSUPPORTED_FORMAT: return R.string.recorder_import_err_unsupported;
            case CORRUPT_FILE: return R.string.recorder_import_err_corrupt;
            case LOW_STORAGE: return R.string.recorder_import_err_storage;
            default: return R.string.recorder_import_err_read;
        }
    }
}
