package dev.voxflow.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;

import java.util.List;

/**
 * Watches Android 10+ audio recording configurations during an active capture
 * to detect when the system silences VoxFlow's microphone input because another
 * app holds the microphone with higher priority (for example, a foreground app
 * running hotword detection).
 *
 * <p>All methods must be called on the UI / main thread.
 */
final class MicSilenceMonitor {

    interface Listener {
        void onSilencedChanged(boolean silenced);
    }

    static final float AUDIO_PRESENT_THRESHOLD = 0.001f;

    private AudioManager audioManager;
    private AudioManager.AudioRecordingCallback callback;
    private Listener listener;
    private boolean monitoring;
    private boolean currentlySilenced;
    private boolean silencedDuringCapture;
    private boolean heardAudio;

    void start(Context context, Handler handler, Listener listener) {
        stop();
        this.listener = listener;
        currentlySilenced = false;
        silencedDuringCapture = false;
        heardAudio = false;
        monitoring = true;

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        audioManager = am;
        callback = new AudioManager.AudioRecordingCallback() {
            @Override
            public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                if (!monitoring) return;
                updateFromConfigs(configs);
            }
        };
        am.registerAudioRecordingCallback(callback, handler);
        try {
            updateFromConfigs(am.getActiveRecordingConfigurations());
        } catch (RuntimeException ignored) {
        }
    }

    /** Stops listening for recording changes while keeping the capture outcome until reset. */
    void stop() {
        monitoring = false;
        currentlySilenced = false;
        listener = null;
        if (audioManager != null && callback != null) {
            try {
                audioManager.unregisterAudioRecordingCallback(callback);
            } catch (RuntimeException ignored) {
            }
        }
        audioManager = null;
        callback = null;
    }

    /** Clears outcome flags once the dictation has finished or been cancelled. */
    void resetCapture() {
        silencedDuringCapture = false;
        heardAudio = false;
        currentlySilenced = false;
    }

    void onAudioLevel(float level) {
        if (level > AUDIO_PRESENT_THRESHOLD) {
            heardAudio = true;
            if (currentlySilenced) {
                currentlySilenced = false;
                if (listener != null) listener.onSilencedChanged(false);
            }
        }
    }

    boolean isCurrentlySilenced() {
        return currentlySilenced;
    }

    /** True when Android silenced our recording and no non-silent audio arrived. */
    boolean wasBlockedByOtherApp() {
        return silencedDuringCapture && !heardAudio;
    }

    private void updateFromConfigs(List<AudioRecordingConfiguration> configs) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || configs == null) return;
        boolean hasSilenced = false;
        boolean hasActive = false;
        for (AudioRecordingConfiguration config : configs) {
            if (config == null) continue;
            if (!isVoxFlowInput(config.getClientAudioSource(), config.getClientFormat())) continue;
            if (config.isClientSilenced()) {
                hasSilenced = true;
            } else {
                hasActive = true;
            }
        }
        applySilencedState(decideSilenced(hasSilenced, hasActive));
    }

    void applySilencedState(boolean silenced) {
        if (silenced) silencedDuringCapture = true;
        if (silenced == currentlySilenced) return;
        currentlySilenced = silenced;
        if (listener != null) listener.onSilencedChanged(silenced);
    }

    static boolean isVoxFlowInput(int clientAudioSource, AudioFormat format) {
        if (clientAudioSource != MediaRecorder.AudioSource.VOICE_RECOGNITION) return false;
        if (format == null) return true;
        int rate = format.getSampleRate();
        int channels = format.getChannelCount();
        return (rate <= 0 || rate == 16000) && (channels <= 0 || channels == 1);
    }

    static boolean decideSilenced(boolean hasSilencedMatching, boolean hasActiveMatching) {
        return hasSilencedMatching && !hasActiveMatching;
    }
}
