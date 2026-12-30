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
 *
 * <p>When {@link AudioManager#requestAudioFocus(AudioFocusRequest)} is denied,
 * the rejected request is immediately abandoned so AOSP's internal focus
 * listener map does not accumulate leaked listeners, and the noisy headset
 * receiver is not registered.
 */
public class AudioFocusPauser {
    public interface InterruptionListener {
        void onAudioInterrupted(boolean headsetDisconnected);
    }

    interface FocusDriver {
        Object buildRequest(int focusGain, @Nullable InterruptionListener listener);
        int requestFocus(Object request);
        void abandonFocus(Object request);
        void registerNoisy(InterruptionListener listener);
        void unregisterNoisy();
    }

    @Nullable
    private final FocusDriver testDriver;
    private Object activeRequest = null;
    private BroadcastReceiver noisyReceiver = null;
    private Context registeredContext = null;

    public AudioFocusPauser() {
        this.testDriver = null;
    }

    AudioFocusPauser(FocusDriver testDriver) {
        this.testDriver = testDriver;
    }

    boolean hasActiveFocusRequest() {
        return activeRequest != null;
    }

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
        if (testDriver != null) {
            return requestWithDriver(testDriver, focusGain, listener, listenNoisy);
        }
        if (ctx == null) return false;
        final AudioManager am;
        try {
            am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        } catch (Exception ignored) {
            return false;
        }
        if (am == null) return false;
        final Context appCtx = ctx.getApplicationContext();
        return requestWithDriver(new FocusDriver() {
            @Override
            public Object buildRequest(int gain, @Nullable InterruptionListener l) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(gain == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                                ? AudioAttributes.USAGE_ASSISTANT
                                : AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();

                AudioFocusRequest.Builder builder = new AudioFocusRequest.Builder(gain)
                        .setAudioAttributes(attrs);
                if (l != null) {
                    builder.setOnAudioFocusChangeListener(change -> {
                        if (change == AudioManager.AUDIOFOCUS_LOSS
                                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            l.onAudioInterrupted(false);
                        }
                    });
                }
                return builder.build();
            }

            @Override
            public int requestFocus(Object request) {
                return am.requestAudioFocus((AudioFocusRequest) request);
            }

            @Override
            public void abandonFocus(Object request) {
                am.abandonAudioFocusRequest((AudioFocusRequest) request);
            }

            @Override
            public void registerNoisy(InterruptionListener l) {
                registerNoisyReceiver(appCtx, l);
            }

            @Override
            public void unregisterNoisy() {
                unregisterNoisyReceiver();
            }
        }, focusGain, listener, listenNoisy);
    }

    private boolean requestWithDriver(FocusDriver driver,
                                      int focusGain,
                                      @Nullable InterruptionListener listener,
                                      boolean listenNoisy) {
        abandonWithDriver(driver);
        Object req = null;
        try {
            req = driver.buildRequest(focusGain, listener);
            if (req == null) return false;
            activeRequest = req;
            int res = driver.requestFocus(req);
            if (res != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                abandonSpecificRequest(driver, req);
                return false;
            }
            if (activeRequest != req) {
                abandonSpecificRequest(driver, req);
                return false;
            }
            if (listenNoisy && listener != null) {
                driver.registerNoisy(listener);
            }
            return true;
        } catch (Exception ignored) {
            if (req != null) {
                abandonSpecificRequest(driver, req);
            }
            return false;
        }
    }

    private void abandonSpecificRequest(FocusDriver driver, Object req) {
        try {
            driver.abandonFocus(req);
        } catch (Exception ignored) {
        } finally {
            if (activeRequest == req) {
                activeRequest = null;
            }
        }
    }

    private void abandonWithDriver(FocusDriver driver) {
        driver.unregisterNoisy();
        Object req = activeRequest;
        if (req != null) {
            abandonSpecificRequest(driver, req);
        }
    }

    public void abandon(Context ctx) {
        if (testDriver != null) {
            abandonWithDriver(testDriver);
            return;
        }
        unregisterNoisyReceiver();
        Object req = activeRequest;
        if (req == null) return;
        try {
            if (ctx != null) {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    am.abandonAudioFocusRequest((AudioFocusRequest) req);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (activeRequest == req) {
                activeRequest = null;
            }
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
