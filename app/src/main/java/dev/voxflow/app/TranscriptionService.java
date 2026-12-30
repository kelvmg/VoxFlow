package dev.voxflow.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Foreground service driving {@link VoxFlowJobQueue} outside Activity lifecycles
 * so recording transcription continues reliably when the user leaves the screen.
 *
 * <p>Provides per-job notification cancel action and never runs two local ASR
 * jobs concurrently.
 */
public class TranscriptionService extends Service {
    private static final String TAG = "VoxFlowTranscribeSvc";
    private static final String CHANNEL_ID = "voxflow_transcription";
    private static final int NOTIFICATION_ID = 4103;
    private static final String ACTION_PROCESS = "dev.voxflow.app.transcribe.PROCESS";
    private static final String ACTION_CANCEL_JOB = "dev.voxflow.app.transcribe.CANCEL_JOB";
    private static final String EXTRA_JOB_ID = "job_id";

    private static final ExecutorService PUMP_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-job-pump");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean pumping = new AtomicBoolean(false);

    static void ensureStarted(Context context) {
        Intent intent = new Intent(context.getApplicationContext(), TranscriptionService.class);
        intent.setAction(ACTION_PROCESS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getApplicationContext().startForegroundService(intent);
        } else {
            context.getApplicationContext().startService(intent);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_CANCEL_JOB.equals(action)) {
            String jobId = intent.getStringExtra(EXTRA_JOB_ID);
            VoxFlowJobQueue.cancelJob(this, jobId);
            if (VoxFlowJobQueue.getRunningRequest() == null && VoxFlowJobQueue.pendingCount() == 0) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        startForegroundSafe(buildNotification(null, getString(R.string.transcribe_notif_queued), -1, -1));
        kickPump();
        return START_NOT_STICKY;
    }

    private void kickPump() {
        if (!pumping.compareAndSet(false, true)) return;
        PUMP_EXECUTOR.execute(() -> {
            try {
                while (true) {
                    VoxFlowJobQueue.QueuedRequest req = VoxFlowJobQueue.pollNextRequest();
                    if (req == null) break;
                    try {
                        VoxFlowJobQueue.flushUnpersistedCancellations(this);
                        runSingleJob(req);
                    } catch (Throwable t) {
                        Log.e(TAG, "Unhandled error while running transcription job " + req.jobId, t);
                        try {
                            if (VoxFlowJobQueue.tryTransitionError(req)) {
                                VoxFlowJobQueue.updateProgress(this, req,
                                        JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                                        getString(R.string.recorder_error_transcribe));
                            } else {
                                VoxFlowJobQueue.RequestLifecycle state = VoxFlowJobQueue.getLifecycle(req);
                                if (state == VoxFlowJobQueue.RequestLifecycle.CANCELLED) {
                                    VoxFlowJobQueue.ensureTerminalPersisted(this, req,
                                            JournalStore.BackgroundJob.STATUS_CANCELLED, "");
                                } else if (state == VoxFlowJobQueue.RequestLifecycle.FAILED) {
                                    VoxFlowJobQueue.ensureTerminalPersisted(this, req,
                                            JournalStore.BackgroundJob.STATUS_FAILED,
                                            getString(R.string.recorder_error_transcribe));
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    } finally {
                        VoxFlowJobQueue.finishRunningRequest(req);
                        try {
                            VoxFlowJobQueue.flushUnpersistedCancellations(this);
                        } catch (Throwable ignored) {
                        }
                    }
                    // If this pump cycle was interrupted, clear the flag and exit
                    // so the finally block schedules a fresh pump task instead of
                    // carrying the interrupt onto the next queued job.
                    if (Thread.interrupted()) {
                        break;
                    }
                }
            } finally {
                pumping.set(false);
                if (VoxFlowJobQueue.pendingCount() > 0) {
                    kickPump();
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                }
            }
        });
    }

    private void runSingleJob(VoxFlowJobQueue.QueuedRequest req) {
        JournalStore store = JournalStore.get(this);
        JournalEntry entry = store.getById(req.entryId);
        if (entry == null || entry.isDeleted()) {
            if (VoxFlowJobQueue.tryTransitionCancel(req)) {
                VoxFlowJobQueue.updateProgress(this, req, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
            } else {
                VoxFlowJobQueue.ensureTerminalPersisted(this, req, JournalStore.BackgroundJob.STATUS_CANCELLED, "");
            }
            return;
        }
        File audioFile = store.audioFileFor(entry);
        if (audioFile == null || !audioFile.exists() || audioFile.length() == 0L) {
            if (VoxFlowJobQueue.tryTransitionError(req)) {
                VoxFlowJobQueue.updateProgress(this, req, JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                        getString(R.string.recorder_error_no_audio));
            } else {
                VoxFlowJobQueue.ensureTerminalPersisted(this, req, JournalStore.BackgroundJob.STATUS_CANCELLED, "");
            }
            return;
        }

        // Wait cleanly if interactive keyboard/dialogue dictation currently holds the engine.
        while (MicrophoneArbiter.isInteractiveDictationActive() && !req.cancelled) {
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (req.cancelled) {
            if (VoxFlowJobQueue.tryTransitionCancel(req)) {
                VoxFlowJobQueue.updateProgress(this, req, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
            } else {
                VoxFlowJobQueue.ensureTerminalPersisted(this, req, JournalStore.BackgroundJob.STATUS_CANCELLED, "");
            }
            return;
        }

        updateNotification(req, getString(R.string.transcribe_notif_starting), -1, -1);
        AudioTranscriber.Handle handle = AudioTranscriber.transcribeFile(
                this,
                audioFile,
                req.model,
                req.languageTag,
                req.enableDiarization,
                req.speakerCountHint,
                /* dispatchOnMainThread= */ false,
                new AudioTranscriber.Callback() {
                    @Override
                    public void onDiarizing() {
                        try {
                            if (!VoxFlowJobQueue.updateNonTerminalProgress(
                                    TranscriptionService.this, req,
                                    JournalStore.BackgroundJob.STATUS_DIARIZING, 0, 0, "")) {
                                return;
                            }
                            updateNotification(req, getString(R.string.diar_status_diarizing), -1, -1);
                        } catch (Throwable t) {
                            Log.w(TAG, "onDiarizing callback failed", t);
                        }
                    }

                    @Override
                    public void onProgress(int doneChunks, int totalChunks, String partialTranscript) {
                        try {
                            if (!VoxFlowJobQueue.updateNonTerminalProgress(
                                    TranscriptionService.this, req,
                                    JournalStore.BackgroundJob.STATUS_RUNNING, doneChunks, totalChunks,
                                    partialTranscript)) {
                                return;
                            }
                            int pct = totalChunks > 0 ? Math.min(100, (doneChunks * 100) / totalChunks) : 0;
                            updateNotification(req,
                                    getString(R.string.transcribe_notif_progress, pct),
                                    doneChunks, totalChunks);
                        } catch (Throwable t) {
                            Log.w(TAG, "onProgress callback failed", t);
                        }
                    }

                    @Override
                    public void onCompleted(String transcript, String modelName, String speakersJson) {
                        try {
                            // Atomically claim commit rights; if cancellation already won,
                            // never overwrite the entry in JournalStore.
                            if (!VoxFlowJobQueue.tryBeginCommit(req)) {
                                VoxFlowJobQueue.ensureTerminalPersisted(
                                        TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_CANCELLED, "");
                                return;
                            }
                            JournalStore.TranscriptionApplyResult res =
                                    store.applyTranscriptionAndCompleteJobIfRevisionMatches(
                                            req.entryId, req.expectedRevision,
                                            transcript, modelName, speakersJson, req.jobId);
                            if (res == JournalStore.TranscriptionApplyResult.APPLIED) {
                                VoxFlowJobQueue.finishCommitState(req, VoxFlowJobQueue.RequestLifecycle.COMPLETED);
                                VoxFlowJobQueue.publishCompletedSnapshot(req, transcript);
                            } else if (res == JournalStore.TranscriptionApplyResult.MISSING_OR_DELETED) {
                                VoxFlowJobQueue.finishCommitState(req, VoxFlowJobQueue.RequestLifecycle.CANCELLED);
                                VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
                            } else if (res == JournalStore.TranscriptionApplyResult.REVISION_CONFLICT) {
                                VoxFlowJobQueue.finishCommitState(req, VoxFlowJobQueue.RequestLifecycle.FAILED);
                                VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                                        getString(R.string.job_failed_revision_conflict));
                            } else {
                                VoxFlowJobQueue.finishCommitState(req, VoxFlowJobQueue.RequestLifecycle.FAILED);
                                VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                                        getString(R.string.note_save_failed_sqlite));
                            }
                        } catch (Throwable t) {
                            Log.e(TAG, "onCompleted callback failed", t);
                            VoxFlowJobQueue.finishCommitState(req, VoxFlowJobQueue.RequestLifecycle.FAILED);
                        }
                    }

                    @Override
                    public void onCancelled() {
                        try {
                            if (VoxFlowJobQueue.tryTransitionCancel(req)) {
                                VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
                            } else {
                                VoxFlowJobQueue.ensureTerminalPersisted(
                                        TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_CANCELLED, "");
                            }
                        } catch (Throwable t) {
                            Log.e(TAG, "onCancelled callback failed", t);
                        }
                    }

                    @Override
                    public void onError(String message) {
                        try {
                            if (!VoxFlowJobQueue.tryTransitionError(req)) {
                                boolean cancelled = req.cancelled
                                        || req.lifecycle == VoxFlowJobQueue.RequestLifecycle.CANCELLED;
                                if (cancelled) {
                                    VoxFlowJobQueue.ensureTerminalPersisted(
                                            TranscriptionService.this, req,
                                            JournalStore.BackgroundJob.STATUS_CANCELLED, "");
                                }
                                return;
                            }
                            VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                    JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                                    message == null ? getString(R.string.recorder_error_transcribe) : message);
                        } catch (Throwable t) {
                            Log.e(TAG, "onError callback failed", t);
                        }
                    }
                });
        VoxFlowJobQueue.attachActiveHandle(req, handle);
        boolean interrupted = false;
        try {
            // Wait unconditionally until WORKER finishes its finally block so late
            // callbacks can never collide with fallback status or the next job.
            while (true) {
                try {
                    handle.awaitWorkerDone();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                    handle.cancel();
                }
            }
        } finally {
            VoxFlowJobQueue.detachActiveHandle(req, handle);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (!req.terminalPersisted) {
            if (VoxFlowJobQueue.tryTransitionError(req)) {
                if (!VoxFlowJobQueue.updateProgress(this, req,
                        JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                        getString(R.string.recorder_error_transcribe))) {
                    Log.w(TAG, "Could not persist fallback FAILED status for job " + req.jobId);
                }
            } else {
                // Determine the authoritative terminal status AFTER the synchronized
                // transition check so a concurrent cancelJob() can never be overwritten
                // with FAILED.
                VoxFlowJobQueue.RequestLifecycle state = VoxFlowJobQueue.getLifecycle(req);
                if (state == VoxFlowJobQueue.RequestLifecycle.CANCELLED) {
                    if (!VoxFlowJobQueue.ensureTerminalPersisted(
                            this, req, JournalStore.BackgroundJob.STATUS_CANCELLED, "")) {
                        Log.w(TAG, "Could not persist fallback CANCELLED status for job " + req.jobId);
                    }
                } else if (state == VoxFlowJobQueue.RequestLifecycle.FAILED) {
                    if (!VoxFlowJobQueue.ensureTerminalPersisted(
                            this, req, JournalStore.BackgroundJob.STATUS_FAILED,
                            getString(R.string.recorder_error_transcribe))) {
                        Log.w(TAG, "Could not persist fallback FAILED status for job " + req.jobId);
                    }
                }
            }
        }
    }

    private void startForegroundSafe(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification(VoxFlowJobQueue.QueuedRequest req, String text, int done, int total) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification(req, text, done, total));
        }
    }

    private Notification buildNotification(@Nullable VoxFlowJobQueue.QueuedRequest req,
                                           String statusText, int done, int total) {
        Intent openIntent;
        if (req != null && req.entryId > 0) {
            openIntent = new Intent(this, RecordingDetailActivity.class);
            openIntent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, req.entryId);
        } else {
            openIntent = new Intent(this, HomeActivity.class);
        }
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 10, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(statusText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPi);

        if (total > 0 && done >= 0) {
            builder.setProgress(total, done, false);
        } else {
            builder.setProgress(0, 0, true);
        }

        if (req != null) {
            Intent cancelIntent = new Intent(this, TranscriptionService.class);
            cancelIntent.setAction(ACTION_CANCEL_JOB);
            cancelIntent.putExtra(EXTRA_JOB_ID, req.jobId);
            PendingIntent cancelPi = PendingIntent.getService(
                    this, 11, cancelIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(0, getString(android.R.string.cancel), cancelPi);
        }
        return builder.build();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.transcribe_notif_channel),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
