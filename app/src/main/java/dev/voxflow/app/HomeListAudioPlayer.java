package dev.voxflow.app;

import android.content.Context;
import android.media.MediaPlayer;
import android.os.Handler;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;

/**
 * Manages inline audio preview playback inside {@link HomeActivity}'s recordings
 * list, keeping {@link MediaPlayer}, {@link AudioFocusPauser}, waveform ticker,
 * and {@link MicrophoneArbiter} lifecycle encapsulated in one place.
 *
 * <p>Each playback session gets a monotonic generation counter so stale
 * focus-loss, completion, or ticker callbacks from a previously stopped track
 * cannot stop a newly started track. {@link MicrophoneArbiter} ownership is
 * bound to a unique lease token so this player can neither alias nor release
 * another player's {@link MicrophoneArbiter.Owner#PLAYER} lock.
 */
final class HomeListAudioPlayer {
    interface PlaybackHandle {
        void setOnCompletionListener(Runnable listener);
        void start();
        int getDuration();
        int getCurrentPosition();
        boolean isPlaying();
        void stopAndRelease();
    }

    interface PlaybackBackend {
        boolean isPlaybackBlockedByRecorder();
        long tryAcquirePlaybackLease();
        void releasePlaybackLease(long token);
        boolean requestAudioFocus(Runnable onFocusLost);
        void abandonAudioFocus();
        PlaybackHandle createAndPrepare(File file) throws IOException;
        void postMain(Runnable r);
        void postDelayed(Runnable r, long delayMs);
        void removeCallbacks(Runnable r);
        void showToast(int stringRes);
        void showConflictToast(long heldLeaseToken);
    }

    private final PlaybackBackend backend;
    private final Runnable onStateChanged;

    private PlaybackHandle player;
    private long playingEntryId = -1L;
    private RecordingWaveBarView waveView;
    private int playbackGen = 0;
    private long playbackLeaseToken = 0L;
    private boolean hasAudioFocus = false;
    private Runnable activeTicker = null;

    HomeListAudioPlayer(Context context, Handler mainHandler, Runnable onStateChanged) {
        this(new AndroidPlaybackBackend(context, mainHandler), onStateChanged);
    }

    HomeListAudioPlayer(PlaybackBackend backend, Runnable onStateChanged) {
        this.backend = backend;
        this.onStateChanged = onStateChanged;
    }

    long playingEntryId() {
        return playingEntryId;
    }

    boolean isPlaying() {
        return playingEntryId > 0;
    }

    boolean isPlayingEntry(long entryId) {
        return playingEntryId == entryId && entryId > 0;
    }

    void clearWaveView() {
        waveView = null;
    }

    void bindWaveView(long entryId, RecordingWaveBarView view) {
        if (!isPlayingEntry(entryId)) return;
        waveView = view;
        if (player != null && view != null) {
            try {
                int dur = player.getDuration();
                if (dur > 0) {
                    view.setProgress((float) player.getCurrentPosition() / (float) dur);
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    void toggle(long entryId, File file) {
        if (playingEntryId == entryId) {
            stop();
            onStateChanged.run();
            return;
        }
        boolean wasPlaying = isPlaying();
        if (file == null || !file.exists()) {
            if (wasPlaying) {
                stop();
                onStateChanged.run();
            }
            backend.showToast(R.string.recorder_error_no_audio);
            return;
        }
        if (backend.isPlaybackBlockedByRecorder()) {
            if (wasPlaying) {
                stop();
                onStateChanged.run();
            }
            backend.showConflictToast(playbackLeaseToken);
            return;
        }
        stop();
        long leaseToken = backend.tryAcquirePlaybackLease();
        if (leaseToken <= 0L) {
            backend.showConflictToast(0L);
            if (wasPlaying) {
                onStateChanged.run();
            }
            return;
        }
        playbackLeaseToken = leaseToken;
        final int gen = ++playbackGen;
        PlaybackHandle handle = null;
        try {
            handle = backend.createAndPrepare(file);
            handle.setOnCompletionListener(() -> onPlaybackInterrupted(gen));
            hasAudioFocus = true;
            boolean focusGranted = backend.requestAudioFocus(() -> onPlaybackInterrupted(gen));
            if (gen != playbackGen) {
                try { handle.stopAndRelease(); } catch (RuntimeException ignored) {}
                return;
            }
            if (!focusGranted) {
                try { handle.stopAndRelease(); } catch (RuntimeException ignored) {}
                stop();
                backend.showToast(R.string.audio_conflict_busy);
                if (wasPlaying) {
                    onStateChanged.run();
                }
                return;
            }
            player = handle;
            handle.start();
            playingEntryId = entryId;
            onStateChanged.run();
            startTicker(gen);
        } catch (IOException | RuntimeException e) {
            if (handle != null && player == null) {
                try { handle.stopAndRelease(); } catch (RuntimeException ignored) {}
            }
            stop();
            backend.showToast(R.string.recorder_error_decode);
            if (wasPlaying) {
                onStateChanged.run();
            }
        }
    }

    void stop() {
        playbackGen++;
        if (activeTicker != null) {
            backend.removeCallbacks(activeTicker);
            activeTicker = null;
        }
        playingEntryId = -1L;
        waveView = null;
        if (player != null) {
            try { player.stopAndRelease(); } catch (RuntimeException ignored) {}
            player = null;
        }
        if (hasAudioFocus) {
            hasAudioFocus = false;
            backend.abandonAudioFocus();
        }
        if (playbackLeaseToken > 0L) {
            long token = playbackLeaseToken;
            playbackLeaseToken = 0L;
            backend.releasePlaybackLease(token);
        }
    }

    private void onPlaybackInterrupted(int gen) {
        if (gen != playbackGen) return;
        stop();
        onStateChanged.run();
    }

    private void startTicker(final int gen) {
        Runnable ticker = new Runnable() {
            @Override
            public void run() {
                if (gen != playbackGen || player == null || playingEntryId <= 0) return;
                try {
                    int dur = player.getDuration();
                    int pos = player.getCurrentPosition();
                    if (dur > 0 && waveView != null) {
                        waveView.setProgress((float) pos / (float) dur);
                    }
                    if (player.isPlaying() && gen == playbackGen) {
                        backend.postDelayed(this, 80L);
                    }
                } catch (RuntimeException ignored) {
                }
            }
        };
        activeTicker = ticker;
        backend.postMain(ticker);
    }

    private static final class AndroidPlaybackBackend implements PlaybackBackend {
        private final Context context;
        private final Handler mainHandler;
        private final AudioFocusPauser audioFocus = new AudioFocusPauser();

        AndroidPlaybackBackend(Context context, Handler mainHandler) {
            this.context = context;
            this.mainHandler = mainHandler;
        }

        @Override
        public boolean isPlaybackBlockedByRecorder() {
            return MicrophoneArbiter.isPlaybackBlockedByRecorder();
        }

        @Override
        public long tryAcquirePlaybackLease() {
            return MicrophoneArbiter.tryAcquirePlaybackLease(MicrophoneArbiter.Owner.PLAYER);
        }

        @Override
        public void releasePlaybackLease(long token) {
            MicrophoneArbiter.releasePlaybackLease(MicrophoneArbiter.Owner.PLAYER, token);
        }

        @Override
        public boolean requestAudioFocus(Runnable onFocusLost) {
            return audioFocus.requestForPlayback(context, headsetDisconnected ->
                    mainHandler.post(onFocusLost));
        }

        @Override
        public void abandonAudioFocus() {
            audioFocus.abandon(context);
        }

        @Override
        public PlaybackHandle createAndPrepare(File file) throws IOException {
            MediaPlayer mp = new MediaPlayer();
            try {
                mp.setDataSource(file.getAbsolutePath());
                mp.prepare();
            } catch (IOException | RuntimeException e) {
                try { mp.release(); } catch (RuntimeException ignored) {}
                throw e;
            }
            return new PlaybackHandle() {
                @Override
                public void setOnCompletionListener(Runnable listener) {
                    mp.setOnCompletionListener(completed -> listener.run());
                }

                @Override
                public void start() {
                    mp.start();
                }

                @Override
                public int getDuration() {
                    return mp.getDuration();
                }

                @Override
                public int getCurrentPosition() {
                    return mp.getCurrentPosition();
                }

                @Override
                public boolean isPlaying() {
                    return mp.isPlaying();
                }

                @Override
                public void stopAndRelease() {
                    try { mp.stop(); } catch (RuntimeException ignored) {}
                    try { mp.release(); } catch (RuntimeException ignored) {}
                }
            };
        }

        @Override
        public void postMain(Runnable r) {
            mainHandler.post(r);
        }

        @Override
        public void postDelayed(Runnable r, long delayMs) {
            mainHandler.postDelayed(r, delayMs);
        }

        @Override
        public void removeCallbacks(Runnable r) {
            mainHandler.removeCallbacks(r);
        }

        @Override
        public void showToast(int stringRes) {
            Toast.makeText(context, stringRes, Toast.LENGTH_SHORT).show();
        }

        @Override
        public void showConflictToast(long heldLeaseToken) {
            String msg = MicrophoneArbiter.conflictMessage(context,
                    MicrophoneArbiter.checkAvailabilityForLease(
                            MicrophoneArbiter.Owner.PLAYER, heldLeaseToken));
            if (msg != null) Toast.makeText(context, msg, Toast.LENGTH_SHORT).show();
        }
    }
}
