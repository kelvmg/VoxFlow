package dev.voxflow.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Foreground microphone service that records compact M4A (AAC-LC 48 kbps,
 * 16 kHz mono, ~0.36 MB/min) audio even while the screen is locked or the user
 * switches to another app.
 *
 * <p>Holds live recording state (elapsed duration, pause state, amplitude level,
 * and user bookmarks) so {@link RecorderActivity} can detach and re-attach
 * seamlessly at any time.
 */
public class RecorderService extends Service {
    private static final String TAG = "VoxFlowRecorder";
    private static final String CHANNEL_ID = "voxflow_recorder";
    private static final int NOTIFICATION_ID = 4102;
    static final int NOTIFICATION_ID_SAVE_ERROR = 4104;
    private static final String NOTIFICATION_TAG_SAVE_ERROR = "voxflow_recorder_save_error";

    static final String ACTION_START = "dev.voxflow.app.recorder.START";
    static final String ACTION_PAUSE_RESUME = "dev.voxflow.app.recorder.PAUSE_RESUME";
    static final String ACTION_STOP = "dev.voxflow.app.recorder.STOP";
    static final String ACTION_CANCEL = "dev.voxflow.app.recorder.CANCEL";

    interface Listener {
        void onRecorderStateChanged(boolean active, boolean paused, long elapsedMs);
        void onRecorderLevel(float normalizedLevel);
        void onRecorderMarksChanged(List<RecorderMark> marks);
        void onRecorderSaved(long entryId, boolean autoTranscribe);
        void onRecorderError(String message);
    }

    private static volatile RecorderService runningInstance;
    private static volatile String inFlightFileName;
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<RecorderMark> marks = new ArrayList<>();

    private MediaRecorder mediaRecorder;
    private AudioFocusPauser audioFocusPauser;
    private AudioManager audioManager;
    private Object audioModeListener;
    private File currentFile;
    private boolean recordingActive = false;
    private boolean paused = false;
    private boolean pausedByCall = false;
    private boolean pausedAfterCall = false;
    private boolean pausedByFocusLoss = false;
    private long accumulatedMs = 0L;
    private long segmentStartedAt = 0L;
    private long lastNotificationSec = -1L;
    private boolean stopShouldAutoTranscribe = true;
    private String preferredModelName = "";
    private String preferredModelKey = "";
    private final List<Float> recordedPeakSamples = new ArrayList<>();

    private final Runnable meterTick = new Runnable() {
        @Override
        public void run() {
            if (!recordingActive) return;
            float level = 0f;
            if (!paused && mediaRecorder != null) {
                try {
                    int amp = mediaRecorder.getMaxAmplitude();
                    // Soft log-like curve so quiet speech still moves the bars nicely.
                    float linear = Math.min(1f, amp / 18000f);
                    level = (float) Math.sqrt(linear);
                    if (recordedPeakSamples.size() < 3600) {
                        recordedPeakSamples.add(level);
                    }
                } catch (RuntimeException ignored) {
                }
            }
            long elapsed = currentElapsedMs();
            for (Listener l : listeners) {
                l.onRecorderLevel(level);
                l.onRecorderStateChanged(true, paused, elapsed);
            }
            long sec = elapsed / 1000L;
            if (sec != lastNotificationSec) {
                lastNotificationSec = sec;
                updateNotification();
            }
            mainHandler.postDelayed(this, 60L);
        }
    };

    static void addListener(Listener l) {
        if (l != null) listeners.addIfAbsent(l);
    }

    static void removeListener(Listener l) {
        if (l != null) listeners.remove(l);
    }

    static boolean isActive() {
        RecorderService inst = runningInstance;
        return inst != null && inst.recordingActive;
    }

    static boolean isPaused() {
        RecorderService inst = runningInstance;
        return inst != null && inst.recordingActive && inst.paused;
    }

    static boolean isPausedAfterCall() {
        RecorderService inst = runningInstance;
        return inst != null && inst.recordingActive && inst.paused && (inst.pausedByCall || inst.pausedAfterCall);
    }

    static long getElapsedMs() {
        RecorderService inst = runningInstance;
        return inst == null ? 0L : inst.currentElapsedMs();
    }

    static List<RecorderMark> getMarksSnapshot() {
        RecorderService inst = runningInstance;
        if (inst == null) return Collections.emptyList();
        synchronized (inst.marks) {
            return new ArrayList<>(inst.marks);
        }
    }

    static void startNewRecording(Context context, String modelName) {
        Intent intent = new Intent(context, RecorderService.class);
        intent.setAction(ACTION_START);
        intent.putExtra("model_name", modelName == null ? "" : modelName);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    static void togglePause(Context context) {
        Intent intent = new Intent(context, RecorderService.class);
        intent.setAction(ACTION_PAUSE_RESUME);
        context.startService(intent);
    }

    static void stopAndSave(Context context, boolean autoTranscribe, String modelName) {
        stopAndSave(context, autoTranscribe, modelName, "");
    }

    static void stopAndSave(Context context, boolean autoTranscribe, String modelName, String modelKey) {
        RecorderService inst = runningInstance;
        if (inst != null) {
            inst.stopShouldAutoTranscribe = autoTranscribe;
            if (modelName != null) inst.preferredModelName = modelName;
            if (modelKey != null) inst.preferredModelKey = modelKey;
        }
        Intent intent = new Intent(context, RecorderService.class);
        intent.setAction(ACTION_STOP);
        context.startService(intent);
    }

    static void cancelRecording(Context context) {
        Intent intent = new Intent(context, RecorderService.class);
        intent.setAction(ACTION_CANCEL);
        context.startService(intent);
    }

    static RecorderMark addMark(String label) {
        RecorderService inst = runningInstance;
        if (inst == null || !inst.recordingActive) return null;
        RecorderMark mark = new RecorderMark(inst.currentElapsedMs(), label);
        List<RecorderMark> snapshot;
        synchronized (inst.marks) {
            inst.marks.add(mark);
            snapshot = new ArrayList<>(inst.marks);
        }
        for (Listener l : listeners) {
            l.onRecorderMarksChanged(snapshot);
        }
        return mark;
    }

    static void updateMarkLabel(int index, String label) {
        RecorderService inst = runningInstance;
        if (inst == null) return;
        List<RecorderMark> snapshot;
        synchronized (inst.marks) {
            if (index < 0 || index >= inst.marks.size()) return;
            inst.marks.get(index).label = label == null ? "" : label.trim();
            snapshot = new ArrayList<>(inst.marks);
        }
        for (Listener l : listeners) {
            l.onRecorderMarksChanged(snapshot);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        runningInstance = this;
        audioFocusPauser = new AudioFocusPauser();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(action)) {
            if (!recordingActive) {
                preferredModelName = intent.getStringExtra("model_name");
                if (preferredModelName == null) preferredModelName = "";
                beginCapture();
            }
        } else if (ACTION_PAUSE_RESUME.equals(action)) {
            pausedByCall = false;
            pausedAfterCall = false;
            pausedByFocusLoss = false;
            handleTogglePause();
        } else if (ACTION_STOP.equals(action)) {
            finishCapture(true);
        } else if (ACTION_CANCEL.equals(action)) {
            finishCapture(false);
        }
        return START_NOT_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (recordingActive) {
            finishCapture(true);
        }
        if (runningInstance == this) {
            runningInstance = null;
        }
        super.onDestroy();
    }

    private void beginCapture() {
        if (!MicrophoneArbiter.tryAcquireMic(MicrophoneArbiter.Owner.RECORDER)) {
            MicrophoneArbiter.Conflict conflict =
                    MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.RECORDER);
            String msg = MicrophoneArbiter.conflictMessage(this, conflict);
            if (msg == null) msg = getString(R.string.audio_conflict_busy);
            for (Listener l : listeners) l.onRecorderError(msg);
            stopSelf();
            return;
        }
        File dir = JournalStore.get(this).recordingsDir();
        String fileName = "rec_" + System.currentTimeMillis() + ".m4a";
        currentFile = new File(dir, fileName);
        inFlightFileName = fileName;
        synchronized (marks) {
            marks.clear();
        }
        recordedPeakSamples.clear();
        accumulatedMs = 0L;
        paused = false;
        pausedByCall = false;
        pausedAfterCall = false;
        pausedByFocusLoss = false;
        lastNotificationSec = -1L;

        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        boolean focusGranted = audioFocusPauser.requestForCapture(this, headsetDisconnected -> mainHandler.post(() -> {
            if (recordingActive && !paused) {
                pausedByFocusLoss = true;
                handleTogglePause();
            }
        }), true);
        if (!focusGranted) {
            audioFocusPauser.abandon(this);
            MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.RECORDER);
            stopForeground(STOP_FOREGROUND_REMOVE);
            for (Listener l : listeners) l.onRecorderError(getString(R.string.audio_conflict_busy));
            stopSelf();
            return;
        }

        try {
            mediaRecorder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? new MediaRecorder(this)
                    : new MediaRecorder();
            mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            mediaRecorder.setAudioChannels(1);
            mediaRecorder.setAudioSamplingRate(AudioChunker.SAMPLE_RATE);
            mediaRecorder.setAudioEncodingBitRate(48_000);
            mediaRecorder.setOutputFile(currentFile.getAbsolutePath());
            mediaRecorder.prepare();
            mediaRecorder.start();
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Cannot start MediaRecorder", e);
            cleanupRecorder();
            deleteCurrentFile();
            audioFocusPauser.abandon(this);
            MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.RECORDER);
            stopForeground(STOP_FOREGROUND_REMOVE);
            String msg = getString(R.string.recorder_error_start);
            for (Listener l : listeners) l.onRecorderError(msg);
            stopSelf();
            return;
        }

        recordingActive = true;
        pausedByCall = false;
        segmentStartedAt = SystemClock.elapsedRealtime();
        registerCallModeListener();
        for (Listener l : listeners) {
            l.onRecorderMarksChanged(Collections.emptyList());
            l.onRecorderStateChanged(true, false, 0L);
        }
        mainHandler.post(meterTick);
    }

    private void registerCallModeListener() {
        if (audioManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        unregisterCallModeListener();
        AudioManager.OnModeChangedListener listener = mode -> mainHandler.post(() -> handleAudioModeChanged(mode));
        audioModeListener = listener;
        try {
            audioManager.addOnModeChangedListener(getMainExecutor(), listener);
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot register audio mode listener", e);
        }
    }

    private void unregisterCallModeListener() {
        if (audioManager != null && audioModeListener != null
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.removeOnModeChangedListener((AudioManager.OnModeChangedListener) audioModeListener);
            } catch (RuntimeException ignored) {
            }
            audioModeListener = null;
        }
    }

    private void handleAudioModeChanged(int mode) {
        if (!recordingActive || mediaRecorder == null) return;
        boolean inCall = mode == AudioManager.MODE_IN_CALL
                || mode == AudioManager.MODE_IN_COMMUNICATION
                || mode == AudioManager.MODE_RINGTONE;
        if (inCall && !paused) {
            pausedByCall = true;
            pausedAfterCall = false;
            handleTogglePause();
        } else if (!inCall && paused && pausedByCall) {
            // Handoff.md §1.1 & owner decision: keep microphone off after a phone call
            // ends until the user explicitly taps "Resume".
            pausedByCall = false;
            pausedAfterCall = true;
            updateNotification();
            long elapsed = currentElapsedMs();
            for (Listener l : listeners) {
                l.onRecorderStateChanged(true, true, elapsed);
            }
        }
    }

    private void handleTogglePause() {
        if (!recordingActive || mediaRecorder == null) return;
        try {
            if (!paused) {
                mediaRecorder.pause();
                accumulatedMs += Math.max(0L, SystemClock.elapsedRealtime() - segmentStartedAt);
                paused = true;
            } else {
                mediaRecorder.resume();
                segmentStartedAt = SystemClock.elapsedRealtime();
                paused = false;
            }
            updateNotification();
            long elapsed = currentElapsedMs();
            for (Listener l : listeners) {
                l.onRecorderStateChanged(true, paused, elapsed);
                if (paused) l.onRecorderLevel(0f);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Pause/resume failed", e);
        }
    }

    private void finishCapture(boolean save) {
        if (!recordingActive) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        mainHandler.removeCallbacks(meterTick);
        unregisterCallModeListener();
        long finalDurationMs = currentElapsedMs();
        recordingActive = false;
        paused = false;
        pausedByCall = false;
        pausedAfterCall = false;
        pausedByFocusLoss = false;

        boolean stopOk = true;
        if (mediaRecorder != null) {
            try {
                mediaRecorder.stop();
            } catch (RuntimeException e) {
                Log.w(TAG, "MediaRecorder.stop failed (likely very short recording)", e);
                stopOk = false;
            }
            cleanupRecorder();
        }
        audioFocusPauser.abandon(this);
        MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.RECORDER);
        stopForeground(STOP_FOREGROUND_REMOVE);

        for (Listener l : listeners) {
            l.onRecorderLevel(0f);
            l.onRecorderStateChanged(false, false, 0L);
        }

        if (!save || !stopOk || currentFile == null || !currentFile.exists() || currentFile.length() == 0L) {
            synchronized (marks) {
                marks.clear();
            }
            recordedPeakSamples.clear();
            for (Listener l : listeners) {
                l.onRecorderMarksChanged(java.util.Collections.emptyList());
            }
            deleteCurrentFile();
            if (save && !stopOk) {
                String msg = getString(R.string.recorder_error_too_short);
                for (Listener l : listeners) l.onRecorderError(msg);
            }
            stopSelf();
            return;
        }

        List<RecorderMark> snapshot;
        synchronized (marks) {
            snapshot = new ArrayList<>(marks);
            marks.clear();
        }
        String defaultTitle = getString(R.string.recorder_default_title,
                RecorderMark.formatTime(finalDurationMs));
        String peaksJson = JournalEntry.encodePeaks(downsamplePeaks(recordedPeakSamples, 72));
        recordedPeakSamples.clear();
        File savedFile = currentFile;
        String encodedMarks = RecorderMark.encodeList(snapshot);
        long fileSize = savedFile.length();
        long entryId = -1L;
        boolean recoveryPersisted = false;
        try {
            entryId = JournalStore.get(this).insertRecording(
                    defaultTitle,
                    "",
                    savedFile.getName(),
                    fileSize,
                    finalDurationMs,
                    preferredModelName,
                    encodedMarks,
                    peaksJson);
            if (entryId <= 0) {
                // Retry once in case of a transient SQLite lock (insertRecording is idempotent by audio_path).
                entryId = JournalStore.get(this).insertRecording(
                        defaultTitle,
                        "",
                        savedFile.getName(),
                        fileSize,
                        finalDurationMs,
                        preferredModelName,
                        encodedMarks,
                        peaksJson);
            }
            if (entryId <= 0) {
                recoveryPersisted = JournalStore.enqueuePendingRecordingRecovery(this,
                        new JournalStore.PendingRecording(
                                savedFile.getName(), defaultTitle, fileSize,
                                finalDurationMs, preferredModelName, encodedMarks, peaksJson));
            }
        } finally {
            currentFile = null;
            inFlightFileName = null;
        }
        boolean autoTranscribe = stopShouldAutoTranscribe;
        stopShouldAutoTranscribe = true;

        if (entryId <= 0) {
            if (recoveryPersisted) {
                Log.e(TAG, "SQLite insertRecording failed; queued pending recovery for " + savedFile.getName());
            } else {
                Log.e(TAG, "SQLite insertRecording AND pending recovery persistence failed for "
                        + savedFile.getName() + " (kept in memory and on disk)");
            }
            String msg = getString(recoveryPersisted
                    ? R.string.recorder_error_save_failed
                    : R.string.recorder_error_save_failed_storage);
            for (Listener l : listeners) {
                l.onRecorderError(msg);
            }
            if (listeners.isEmpty() || !recoveryPersisted) {
                notifySaveError(msg);
            }
            stopSelf();
            return;
        }

        if (autoTranscribe) {
            try {
                java.util.List<DialogueSettings.InstalledModel> installed =
                        DialogueSettings.listInstalledModels(this, ModelCatalog.load(this));
                DialogueSettings.InstalledModel model = resolvePreferredRecorderModel(
                        installed, preferredModelKey, preferredModelName);
                if (model != null) {
                    VoxFlowJobQueue.enqueueTranscription(this, entryId, model, "");
                }
            } catch (Exception e) {
                Log.w(TAG, "Cannot enqueue auto-transcription", e);
            }
        }

        for (Listener l : listeners) {
            l.onRecorderSaved(entryId, autoTranscribe);
        }
        stopSelf();
    }

    @Nullable
    static String getActiveRecordingFileName() {
        String inFlight = inFlightFileName;
        if (inFlight != null && !inFlight.isEmpty()) return inFlight;
        RecorderService inst = runningInstance;
        if (inst == null || !inst.recordingActive || inst.currentFile == null) return null;
        return inst.currentFile.getName();
    }

    static DialogueSettings.InstalledModel resolvePreferredRecorderModel(
            List<DialogueSettings.InstalledModel> installed,
            String preferredKey,
            String preferredName) {
        if (installed == null || installed.isEmpty()) return null;
        if (preferredKey != null && !preferredKey.isEmpty()) {
            for (DialogueSettings.InstalledModel m : installed) {
                if (preferredKey.equals(m.key)) return m;
            }
        }
        if (preferredName != null && !preferredName.isEmpty()) {
            for (DialogueSettings.InstalledModel m : installed) {
                if (preferredName.equals(m.name)) return m;
            }
        }
        return RecorderActivity.defaultActiveModel(installed);
    }

    private static float[] downsamplePeaks(List<Float> raw, int buckets) {
        if (raw == null || raw.isEmpty() || buckets <= 0) return new float[0];
        int n = raw.size();
        int outLen = Math.min(buckets, n);
        float[] out = new float[outLen];
        for (int i = 0; i < outLen; i++) {
            int start = (i * n) / outLen;
            int end = Math.max(start + 1, ((i + 1) * n) / outLen);
            float max = 0f;
            for (int j = start; j < end && j < n; j++) {
                float v = raw.get(j);
                if (v > max) max = v;
            }
            out[i] = max;
        }
        return out;
    }

    private void cleanupRecorder() {
        if (mediaRecorder != null) {
            try {
                mediaRecorder.reset();
            } catch (RuntimeException ignored) {
            }
            try {
                mediaRecorder.release();
            } catch (RuntimeException ignored) {
            }
            mediaRecorder = null;
        }
    }

    private void deleteCurrentFile() {
        if (currentFile != null && currentFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            currentFile.delete();
        }
        currentFile = null;
        inFlightFileName = null;
    }

    private long currentElapsedMs() {
        if (!recordingActive) return 0L;
        if (paused) return accumulatedMs;
        return accumulatedMs + Math.max(0L, SystemClock.elapsedRealtime() - segmentStartedAt);
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.recorder_notif_channel),
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && recordingActive) {
            nm.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    private void notifySaveError(String message) {
        try {
            ensureChannel();
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            Intent openIntent = new Intent(this, HomeActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(
                    this, 13, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification notif = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_mic)
                    .setContentTitle(getString(R.string.recorder_title))
                    .setContentText(message)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(message))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build();
            nm.notify(NOTIFICATION_TAG_SAVE_ERROR, NOTIFICATION_ID_SAVE_ERROR, notif);
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot post save-error notification", e);
        }
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, RecorderActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 10, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent pauseIntent = new Intent(this, RecorderService.class);
        pauseIntent.setAction(ACTION_PAUSE_RESUME);
        PendingIntent pausePi = PendingIntent.getService(
                this, 11, pauseIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, RecorderService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 12, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String elapsed = RecorderMark.formatTime(currentElapsedMs());
        String title = paused
                ? getString(R.string.recorder_notif_paused, elapsed)
                : getString(R.string.recorder_notif_recording, elapsed);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(title)
                .setContentText(getString(R.string.recorder_notif_tap_return))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPi)
                .addAction(0, getString(paused ? R.string.recorder_resume : R.string.recorder_pause), pausePi)
                .addAction(0, getString(R.string.recorder_stop), stopPi)
                .build();
    }
}
