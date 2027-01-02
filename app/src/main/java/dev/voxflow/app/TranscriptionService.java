package dev.voxflow.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

/**
 * Thin Android foreground-service and notification adapter for
 * {@link TranscriptionEngine}.
 *
 * <p>Owns only Android foreground-service lifecycle, notification channel,
 * progress notification updates, and notification cancel intents; all job
 * state transitions and sequential execution live inside
 * {@link TranscriptionEngine}.
 */
public class TranscriptionService extends Service {
    private static final String CHANNEL_ID = "voxflow_transcription";
    private static final int NOTIFICATION_ID = 4103;
    private static final String ACTION_PROCESS = "dev.voxflow.app.transcribe.PROCESS";
    private static final String ACTION_CANCEL_JOB = "dev.voxflow.app.transcribe.CANCEL_JOB";
    private static final String EXTRA_JOB_ID = "job_id";

    private final Object notifLock = new Object();
    @Nullable private Handler mainHandler;
    private boolean foregroundActive = false;
    private int lastStartId = -1;

    private final TranscriptionEngine.NotificationSink notificationSink =
            new TranscriptionEngine.NotificationSink() {
                @Override
                public void onJobStarting(String jobId, long entryId) {
                    updateNotification(jobId, entryId, getString(R.string.transcribe_notif_starting), -1, -1);
                }

                @Override
                public void onJobDiarizing(String jobId, long entryId) {
                    updateNotification(jobId, entryId, getString(R.string.diar_status_diarizing), -1, -1);
                }

                @Override
                public void onJobProgress(String jobId, long entryId, int done, int total) {
                    int pct = total > 0 ? Math.min(100, (done * 100) / total) : 0;
                    updateNotification(jobId, entryId,
                            getString(R.string.transcribe_notif_progress, pct), done, total);
                }

                @Override
                public void onPumpIdle(long idleGeneration) {
                    getMainHandler().post(() -> {
                        if (VoxFlowJobQueue.isIdleAtGeneration(idleGeneration)) {
                            stopForegroundAndSelf(lastStartId);
                        }
                    });
                }
            };

    private Handler getMainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    static void ensureStarted(Context context) {
        Intent intent = new Intent(context.getApplicationContext(), TranscriptionService.class);
        intent.setAction(ACTION_PROCESS);
        context.getApplicationContext().startForegroundService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        String action = intent == null ? null : intent.getAction();
        if (ACTION_CANCEL_JOB.equals(action)) {
            String jobId = intent.getStringExtra(EXTRA_JOB_ID);
            VoxFlowJobQueue.cancelJob(this, jobId);
            if (!VoxFlowJobQueue.hasRunningOrPendingJobs()) {
                stopForegroundAndSelf(startId);
            }
            return START_NOT_STICKY;
        }

        synchronized (notifLock) {
            foregroundActive = true;
            startForegroundSafe(buildNotification(
                    null, -1L, getString(R.string.transcribe_notif_queued), -1, -1));
        }
        TranscriptionEngine engine = VoxFlowJobQueue.engine(this);
        engine.attachNotificationSink(notificationSink);
        engine.kickPump();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        synchronized (notifLock) {
            foregroundActive = false;
        }
        Handler h = mainHandler;
        if (h != null) {
            h.removeCallbacksAndMessages(null);
        }
        VoxFlowJobQueue.detachNotificationSinkIfCreated(notificationSink);
        super.onDestroy();
    }

    private void stopForegroundAndSelf(int startId) {
        if (startId < 0) return;
        synchronized (notifLock) {
            if (stopSelfResult(startId)) {
                boolean wasForeground = foregroundActive;
                foregroundActive = false;
                if (wasForeground) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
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

    private void updateNotification(@Nullable String jobId, long entryId,
                                    String text, int done, int total) {
        synchronized (notifLock) {
            if (!foregroundActive) return;
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification(jobId, entryId, text, done, total));
            }
        }
    }

    private Notification buildNotification(@Nullable String jobId, long entryId,
                                           String statusText, int done, int total) {
        Intent openIntent;
        if (entryId > 0) {
            openIntent = new Intent(this, RecordingDetailActivity.class);
            openIntent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, entryId);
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

        if (jobId != null && !jobId.isEmpty()) {
            Intent cancelIntent = new Intent(this, TranscriptionService.class);
            cancelIntent.setAction(ACTION_CANCEL_JOB);
            cancelIntent.setData(Uri.parse("voxflow://transcribe/cancel/" + Uri.encode(jobId)));
            cancelIntent.putExtra(EXTRA_JOB_ID, jobId);
            PendingIntent cancelPi = PendingIntent.getService(
                    this, 11, cancelIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(0, getString(android.R.string.cancel), cancelPi);
        }
        return builder.build();
    }

    private void ensureChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.transcribe_notif_channel),
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
