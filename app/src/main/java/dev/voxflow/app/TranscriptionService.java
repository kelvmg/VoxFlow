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

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.io.File;
import java.util.concurrent.CountDownLatch;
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
                    runSingleJob(req);
                    VoxFlowJobQueue.finishRunningRequest(req);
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
            VoxFlowJobQueue.updateProgress(this, req, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
            return;
        }
        File audioFile = store.audioFileFor(entry);
        if (audioFile == null || !audioFile.exists() || audioFile.length() == 0L) {
            VoxFlowJobQueue.updateProgress(this, req, JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                    getString(R.string.recorder_error_no_audio));
            return;
        }

        // Wait cleanly if interactive keyboard/dialogue dictation currently holds the engine.
        while (MicrophoneArbiter.isInteractiveDictationActive() && !req.cancelled) {
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        if (req.cancelled) {
            VoxFlowJobQueue.updateProgress(this, req, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
            return;
        }

        updateNotification(req, getString(R.string.transcribe_notif_starting), -1, -1);
        CountDownLatch latch = new CountDownLatch(1);
        AudioTranscriber.Handle handle = AudioTranscriber.transcribeFile(
                this,
                audioFile,
                req.model,
                req.languageTag,
                req.enableDiarization,
                req.speakerCountHint,
                new AudioTranscriber.Callback() {
                    @Override
                    public void onDiarizing() {
                        if (req.cancelled) return;
                        VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                JournalStore.BackgroundJob.STATUS_DIARIZING, 0, 0, "", "");
                        updateNotification(req, getString(R.string.diar_status_diarizing), -1, -1);
                    }

                    @Override
                    public void onProgress(int doneChunks, int totalChunks, String partialTranscript) {
                        if (req.cancelled) return;
                        VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                JournalStore.BackgroundJob.STATUS_RUNNING, doneChunks, totalChunks,
                                partialTranscript, "");
                        int pct = totalChunks > 0 ? Math.min(100, (doneChunks * 100) / totalChunks) : 0;
                        updateNotification(req,
                                getString(R.string.transcribe_notif_progress, pct),
                                doneChunks, totalChunks);
                    }

                    @Override
                    public void onCompleted(String transcript, String modelName, String speakersJson) {
                        try {
                            if (req.cancelled) {
                                VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
                                return;
                            }
                            JournalStore.TranscriptionApplyResult res =
                                    store.applyTranscriptionIfRevisionMatches(
                                            req.entryId, req.expectedRevision,
                                            transcript, modelName, speakersJson);
                            if (res == JournalStore.TranscriptionApplyResult.APPLIED) {
                                VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_COMPLETED, 1, 1, transcript, "");
                            } else if (res == JournalStore.TranscriptionApplyResult.MISSING_OR_DELETED) {
                                VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
                            } else if (res == JournalStore.TranscriptionApplyResult.REVISION_CONFLICT) {
                                VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                                        getString(R.string.job_failed_revision_conflict));
                            } else {
                                VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                        JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                                        getString(R.string.note_save_failed_sqlite));
                            }
                        } finally {
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onCancelled() {
                        VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
                        latch.countDown();
                    }

                    @Override
                    public void onError(String message) {
                        VoxFlowJobQueue.updateProgress(TranscriptionService.this, req,
                                JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "",
                                message == null ? getString(R.string.recorder_error_transcribe) : message);
                        latch.countDown();
                    }
                });
        req.activeHandle = handle;
        if (req.cancelled) {
            handle.cancel();
        }
        try {
            latch.await();
        } catch (InterruptedException ignored) {
            handle.cancel();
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
