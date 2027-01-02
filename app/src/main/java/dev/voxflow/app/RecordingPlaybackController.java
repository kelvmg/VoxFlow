package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;

/**
 * Encapsulates {@link MediaPlayer}, playback speed persistence, audio focus /
 * {@link MicrophoneArbiter} coordination, scrub/seek state, and turn preview
 * auto-stop extracted from {@link RecordingDetailActivity}.
 */
final class RecordingPlaybackController {
    private static final String TAG = "VoxFlowRecordingDetail";
    private static final String PREF_PLAYER = "voxflow_recording_player";
    private static final String KEY_PLAYBACK_SPEED = "playback_speed";
    private static final float[] PLAYBACK_SPEEDS = {1.0f, 1.25f, 1.5f, 2.0f};

    interface Callbacks {
        long getFallbackDurationMs();
        void onDurationChanged(long durationMs);
        void onTimeDisplayChanged(long positionMs, long durationMs, boolean updateTimeline);
        void onPlayingStateChanged(boolean playing);
        void onPositionHighlightChanged(long positionMs, boolean playing,
                                        boolean allowAutoScroll, boolean updateSpeakerPill);
        void onTimelinePrepared();
        void onSpeedLabelChanged(String label);
        void onPlaybackConflict(String message);
        void onAudioFocusDenied();
    }

    private final Context context;
    private final Handler mainHandler;
    private final Callbacks callbacks;
    private final AudioFocusPauser playbackFocus = new AudioFocusPauser();

    private MediaPlayer player;
    private boolean playerPrepared = false;
    private boolean userSeeking = false;
    private float playbackSpeed = 1.0f;
    private long currentPositionMs = 0L;
    private long previewStopAtMs = -1L;
    @Nullable
    private Runnable previewStopCallback;

    private final Runnable playerTick = new Runnable() {
        @Override
        public void run() {
            if (player != null && playerPrepared && player.isPlaying()) {
                int pos = player.getCurrentPosition();
                int dur = Math.max(1, player.getDuration());
                currentPositionMs = pos;
                if (previewStopAtMs > 0L && pos >= previewStopAtMs) {
                    Runnable cb = previewStopCallback;
                    previewStopAtMs = -1L;
                    previewStopCallback = null;
                    pause();
                    if (cb != null) cb.run();
                    return;
                }
                if (!userSeeking) {
                    callbacks.onTimeDisplayChanged(pos, dur, true);
                    callbacks.onPositionHighlightChanged(pos, true, true, true);
                }
                mainHandler.postDelayed(this, 150L);
            }
        }
    };

    RecordingPlaybackController(Context context, Handler mainHandler, Callbacks callbacks) {
        this.context = context;
        this.mainHandler = mainHandler;
        this.callbacks = callbacks;
        this.playbackSpeed = loadSavedPlaybackSpeed();
    }

    float getPlaybackSpeed() {
        return playbackSpeed;
    }

    boolean isPrepared() {
        return playerPrepared;
    }

    boolean isPlaying() {
        try {
            return player != null && playerPrepared && player.isPlaying();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    long getCurrentPositionMs() {
        return currentPositionMs;
    }

    void resetPosition() {
        currentPositionMs = 0L;
    }

    long getEffectiveDurationMs() {
        if (player != null && playerPrepared) {
            return Math.max(1L, player.getDuration());
        }
        return callbacks.getFallbackDurationMs();
    }

    void onScrubStart() {
        userSeeking = true;
        clearPreviewAutoStop();
    }

    void onScrubProgress(long positionMs) {
        currentPositionMs = positionMs;
        callbacks.onTimeDisplayChanged(positionMs, getEffectiveDurationMs(), false);
        callbacks.onPositionHighlightChanged(positionMs, isPlaying(), false, true);
    }

    void onScrubStop(long positionMs) {
        userSeeking = false;
        currentPositionMs = positionMs;
        if (player != null && playerPrepared) {
            int target = (int) Math.min(Math.max(0L, positionMs), player.getDuration());
            player.seekTo(target);
        }
        callbacks.onPositionHighlightChanged(positionMs, isPlaying(), false, true);
    }

    void onScrubCancel(long originalPositionMs) {
        userSeeking = false;
        currentPositionMs = originalPositionMs;
        callbacks.onTimeDisplayChanged(originalPositionMs, getEffectiveDurationMs(), true);
        callbacks.onPositionHighlightChanged(originalPositionMs, isPlaying(), false, true);
    }

    long seekSilently(long positionMs) {
        long total = getEffectiveDurationMs();
        long target = Math.max(0L, Math.min(positionMs, total));
        currentPositionMs = target;
        if (player != null && playerPrepared) {
            player.seekTo((int) Math.min(target, player.getDuration()));
        }
        callbacks.onTimeDisplayChanged(target, total, true);
        return target;
    }

    void prepare(File audioFile) {
        release();
        try {
            player = new MediaPlayer();
            player.setDataSource(audioFile.getAbsolutePath());
            player.prepare();
            playerPrepared = true;
            int duration = Math.max(1, player.getDuration());
            currentPositionMs = 0L;
            callbacks.onDurationChanged(duration);
            callbacks.onTimeDisplayChanged(0L, duration, true);
            player.setOnCompletionListener(mp -> {
                clearPreviewAutoStop();
                playbackFocus.abandon(context);
                MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
                callbacks.onPlayingStateChanged(false);
                currentPositionMs = 0L;
                callbacks.onTimeDisplayChanged(0L, duration, true);
                callbacks.onPositionHighlightChanged(0L, false, false, true);
            });
            callbacks.onTimelinePrepared();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Cannot prepare MediaPlayer", e);
            release();
        }
    }

    void clearPreviewAutoStop() {
        previewStopAtMs = -1L;
        previewStopCallback = null;
    }

    static boolean acquirePlaybackFocusForDetail(
            AudioFocusPauser pauser,
            Context context,
            AudioFocusPauser.InterruptionListener onInterrupted,
            Runnable onDeniedCleanup) {
        if (pauser.requestForPlayback(context, onInterrupted)) {
            return true;
        }
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
        if (onDeniedCleanup != null) {
            onDeniedCleanup.run();
        }
        return false;
    }

    private boolean requestPlaybackFocusOrAbort(long positionMs,
                                                boolean scrollHighlight,
                                                @Nullable Runnable onAborted) {
        return acquirePlaybackFocusForDetail(
                playbackFocus,
                context,
                headsetDisconnected -> mainHandler.post(this::pause),
                () -> {
                    clearPreviewAutoStop();
                    callbacks.onPlayingStateChanged(false);
                    callbacks.onAudioFocusDenied();
                    callbacks.onPositionHighlightChanged(positionMs, false, scrollHighlight, true);
                    if (onAborted != null) {
                        onAborted.run();
                    }
                });
    }

    void playTurnPreview(TranscriptTurns.Turn turn, @Nullable Runnable onStopped) {
        if (player == null || !playerPrepared || !turn.hasTimestamp()) {
            if (onStopped != null) onStopped.run();
            return;
        }
        if (MicrophoneArbiter.isPlaybackBlockedByRecorder()
                || !MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER)) {
            String msg = MicrophoneArbiter.conflictMessage(context,
                    MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.PLAYER));
            if (msg != null) callbacks.onPlaybackConflict(msg);
            if (onStopped != null) onStopped.run();
            return;
        }
        int dur = Math.max(1, player.getDuration());
        int target = (int) Math.min(Math.max(0L, turn.startMs), dur);
        previewStopAtMs = Math.min(Math.max(turn.endMs, turn.startMs + 1500L), dur);
        previewStopCallback = onStopped;
        currentPositionMs = target;
        player.seekTo(target);
        callbacks.onTimeDisplayChanged(target, dur, true);
        if (!player.isPlaying()) {
            if (!requestPlaybackFocusOrAbort(target, false, onStopped)) {
                return;
            }
            player.start();
            callbacks.onPlayingStateChanged(true);
        }
        applyPlaybackSpeedIfPlaying();
        callbacks.onPositionHighlightChanged(target, true, false, true);
        mainHandler.removeCallbacks(playerTick);
        mainHandler.post(playerTick);
    }

    void togglePlayback() {
        if (player == null || !playerPrepared) return;
        clearPreviewAutoStop();
        if (player.isPlaying()) {
            pause();
        } else {
            if (MicrophoneArbiter.isPlaybackBlockedByRecorder()
                    || !MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER)) {
                String msg = MicrophoneArbiter.conflictMessage(context,
                        MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.PLAYER));
                if (msg != null) callbacks.onPlaybackConflict(msg);
                return;
            }
            if (!requestPlaybackFocusOrAbort(player.getCurrentPosition(), false, null)) {
                return;
            }
            player.start();
            applyPlaybackSpeedIfPlaying();
            callbacks.onPlayingStateChanged(true);
            callbacks.onPositionHighlightChanged(player.getCurrentPosition(), true, false, false);
            mainHandler.post(playerTick);
        }
    }

    void seekByDelta(long deltaMs) {
        clearPreviewAutoStop();
        long total = getEffectiveDurationMs();
        long base = (player != null && playerPrepared) ? player.getCurrentPosition() : currentPositionMs;
        long target = Math.max(0L, Math.min(base + deltaMs, total));
        currentPositionMs = target;
        if (player != null && playerPrepared) {
            player.seekTo((int) Math.min(target, player.getDuration()));
        }
        callbacks.onTimeDisplayChanged(target, total, true);
        callbacks.onPositionHighlightChanged(target, isPlaying(), true, true);
    }

    void seekAndPlay(long timeMs) {
        clearPreviewAutoStop();
        long total = getEffectiveDurationMs();
        long clamped = Math.min(Math.max(0L, timeMs), total);
        currentPositionMs = clamped;
        callbacks.onTimeDisplayChanged(clamped, total, true);

        if (player == null || !playerPrepared) {
            callbacks.onPositionHighlightChanged(clamped, false, true, true);
            return;
        }
        if (MicrophoneArbiter.isPlaybackBlockedByRecorder()
                || !MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER)) {
            String msg = MicrophoneArbiter.conflictMessage(context,
                    MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.PLAYER));
            if (msg != null) callbacks.onPlaybackConflict(msg);
            callbacks.onPositionHighlightChanged(clamped, false, true, true);
            return;
        }
        int target = (int) Math.min(clamped, player.getDuration());
        player.seekTo(target);
        if (!player.isPlaying()) {
            if (!requestPlaybackFocusOrAbort(target, true, null)) {
                return;
            }
            player.start();
            callbacks.onPlayingStateChanged(true);
        }
        applyPlaybackSpeedIfPlaying();
        callbacks.onPositionHighlightChanged(target, true, true, true);
        mainHandler.removeCallbacks(playerTick);
        mainHandler.post(playerTick);
    }

    void pause() {
        mainHandler.removeCallbacks(playerTick);
        playbackFocus.abandon(context);
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
        if (player != null && playerPrepared && player.isPlaying()) {
            try {
                currentPositionMs = player.getCurrentPosition();
                player.pause();
            } catch (RuntimeException ignored) {
            }
        }
        callbacks.onPlayingStateChanged(false);
        callbacks.onPositionHighlightChanged(currentPositionMs, false, false, false);
    }

    void release() {
        mainHandler.removeCallbacks(playerTick);
        playbackFocus.abandon(context);
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
        clearPreviewAutoStop();
        playerPrepared = false;
        if (player != null) {
            try {
                player.release();
            } catch (RuntimeException ignored) {
            }
            player = null;
        }
    }

    void cycleSpeed() {
        int nextIdx = 0;
        for (int i = 0; i < PLAYBACK_SPEEDS.length; i++) {
            if (Math.abs(PLAYBACK_SPEEDS[i] - playbackSpeed) < 0.01f) {
                nextIdx = (i + 1) % PLAYBACK_SPEEDS.length;
                break;
            }
        }
        playbackSpeed = PLAYBACK_SPEEDS[nextIdx];
        context.getSharedPreferences(PREF_PLAYER, Context.MODE_PRIVATE)
                .edit()
                .putFloat(KEY_PLAYBACK_SPEED, playbackSpeed)
                .apply();
        callbacks.onSpeedLabelChanged(formatSpeedLabel(playbackSpeed));
        applyPlaybackSpeedIfPlaying();
    }

    static String formatSpeedLabel(float speed) {
        if (Math.abs(speed - 1.0f) < 0.01f) return "1\u00D7";
        if (Math.abs(speed - 2.0f) < 0.01f) return "2\u00D7";
        if (Math.abs(speed - 1.5f) < 0.01f) return "1.5\u00D7";
        return "1.25\u00D7";
    }

    private float loadSavedPlaybackSpeed() {
        SharedPreferences prefs = context.getSharedPreferences(PREF_PLAYER, Context.MODE_PRIVATE);
        float saved = prefs.getFloat(KEY_PLAYBACK_SPEED, 1.0f);
        for (float s : PLAYBACK_SPEEDS) {
            if (Math.abs(s - saved) < 0.01f) return s;
        }
        return 1.0f;
    }

    private void applyPlaybackSpeedIfPlaying() {
        if (player == null || !playerPrepared) return;
        try {
            if (player.isPlaying()) {
                PlaybackParams params = player.getPlaybackParams();
                params.setSpeed(playbackSpeed);
                player.setPlaybackParams(params);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Playback speed unsupported on device", e);
        }
    }
}
