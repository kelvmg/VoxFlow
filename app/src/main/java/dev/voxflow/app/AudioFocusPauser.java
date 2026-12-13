package dev.voxflow.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;

import androidx.annotation.Nullable;

/**
 * Requests and releases transient audio focus with optional callbacks for
 * focus loss and headset disconnect ({@link AudioManager#ACTION_AUDIO_BECOMING_NOISY}).
 */
public class AudioFocusPauser {
    public interface InterruptionListener {
        void onAudioInterrupted(boolean headsetDisconnected);
    }

    private AudioFocusRequest focusRequest = null;
    private BroadcastReceiver noisyReceiver = null;
    private Context registeredContext = null;

    public void request(Context ctx) {
        request(ctx, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE, null, false);
    }

    public boolean requestForPlayback(Context ctx, @Nullable InterruptionListener listener) {
        return request(ctx, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, listener, true);
    }

    public boolean requestForCapture(Context ctx, @Nullable InterruptionListener listener, boolean listenNoisy) {
        return request(ctx, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE, listener, listenNoisy);
    }

    private boolean request(Context ctx, int focusGain,
                            @Nullable InterruptionListener listener,
                            boolean listenNoisy) {
        if (ctx == null) return false;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;

            abandon(ctx);

            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(focusGain == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                            ? AudioAttributes.USAGE_ASSISTANT
                            : AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();

            AudioFocusRequest.Builder builder = new AudioFocusRequest.Builder(focusGain)
                    .setAudioAttributes(attrs);
            if (listener != null) {
                builder.setOnAudioFocusChangeListener(change -> {
                    if (change == AudioManager.AUDIOFOCUS_LOSS
                            || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        listener.onAudioInterrupted(false);
                    }
                });
            }
            focusRequest = builder.build();
            int res = am.requestAudioFocus(focusRequest);
            if (listenNoisy && listener != null) {
                registerNoisyReceiver(ctx.getApplicationContext(), listener);
            }
            return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        } catch (Exception ignored) {
            return false;
        }
    }

    public void abandon(Context ctx) {
        unregisterNoisyReceiver();
        if (ctx == null) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && focusRequest != null) {
                am.abandonAudioFocusRequest(focusRequest);
            }
            focusRequest = null;
        } catch (Exception ignored) {
        }
    }

    private void registerNoisyReceiver(Context appCtx, InterruptionListener listener) {
        unregisterNoisyReceiver();
        noisyReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                    listener.onAudioInterrupted(true);
                }
            }
        };
        registeredContext = appCtx;
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appCtx.registerReceiver(noisyReceiver, filter);
            }
        } catch (Exception ignored) {
            noisyReceiver = null;
            registeredContext = null;
        }
    }

    private void unregisterNoisyReceiver() {
        if (registeredContext != null && noisyReceiver != null) {
            try {
                registeredContext.unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {
            }
        }
        noisyReceiver = null;
        registeredContext = null;
    }
}
