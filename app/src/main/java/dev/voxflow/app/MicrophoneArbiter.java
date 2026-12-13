package dev.voxflow.app;

import androidx.annotation.Nullable;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Single process-wide owner of microphone capture and conflicting audio playback.
 *
 * <p>Enforces the VoxFlow 0.40.0 audio arbitration rules:
 * <ul>
 *   <li>Only one component may capture audio at a time (recorder, keyboard dictation,
 *       or dialogue translator).</li>
 *   <li>While {@link RecorderService} is active OR paused, keyboard dictation,
 *       dialogue capture, playback, voice sampling, and TTS are blocked, while
 *       manual typing and reading remain available.</li>
 *   <li>Interactive dictation ({@link Owner#KEYBOARD} or {@link Owner#DIALOGUE_MIC})
 *       signals {@link #isInteractiveDictationActive()} so background file
 *       transcription yields cleanly between chunks without running two native
 *       engines simultaneously.</li>
 * </ul>
 */
final class MicrophoneArbiter {
    enum Owner {
        NONE,
        RECORDER,
        KEYBOARD,
        DIALOGUE_MIC,
        PLAYER,
        DIALOGUE_TTS
    }

    enum Conflict {
        NONE,
        RECORDER_RECORDING,
        RECORDER_PAUSED,
        KEYBOARD_ACTIVE,
        DIALOGUE_ACTIVE,
        OTHER_BUSY
    }

    private static final AtomicReference<Owner> currentMicOwner = new AtomicReference<>(Owner.NONE);

    private MicrophoneArbiter() {}

    /**
     * Checks whether {@code requester} can use the microphone or audio output now.
     */
    static Conflict checkAvailability(Owner requester) {
        if (requester != Owner.RECORDER && RecorderService.isActive()) {
            return RecorderService.isPaused()
                    ? Conflict.RECORDER_PAUSED
                    : Conflict.RECORDER_RECORDING;
        }
        Owner mic = currentMicOwner.get();
        if (mic == Owner.NONE || mic == requester) {
            return Conflict.NONE;
        }
        if (mic == Owner.RECORDER) {
            return RecorderService.isPaused()
                    ? Conflict.RECORDER_PAUSED
                    : Conflict.RECORDER_RECORDING;
        }
        if (mic == Owner.KEYBOARD) return Conflict.KEYBOARD_ACTIVE;
        if (mic == Owner.DIALOGUE_MIC) return Conflict.DIALOGUE_ACTIVE;
        return Conflict.OTHER_BUSY;
    }

    static boolean tryAcquireMic(Owner owner) {
        if (owner == null || owner == Owner.NONE) return false;
        if (owner != Owner.RECORDER && RecorderService.isActive()) {
            return false;
        }
        while (true) {
            Owner current = currentMicOwner.get();
            if (current == owner) return true;
            if (current != Owner.NONE) return false;
            if (currentMicOwner.compareAndSet(Owner.NONE, owner)) {
                return true;
            }
        }
    }

    static void releaseMic(Owner owner) {
        if (owner == null || owner == Owner.NONE) return;
        currentMicOwner.compareAndSet(owner, Owner.NONE);
    }

    static boolean tryAcquirePlayback(Owner owner) {
        if (owner != Owner.PLAYER && owner != Owner.DIALOGUE_TTS) return false;
        if (RecorderService.isActive()) return false;
        while (true) {
            Owner current = currentMicOwner.get();
            if (current == owner) return true;
            if (current != Owner.NONE) return false;
            if (currentMicOwner.compareAndSet(Owner.NONE, owner)) {
                return true;
            }
        }
    }

    static void releasePlayback(Owner owner) {
        if (owner != Owner.PLAYER && owner != Owner.DIALOGUE_TTS) return;
        currentMicOwner.compareAndSet(owner, Owner.NONE);
    }

    static Owner currentMicOwner() {
        if (RecorderService.isActive()) return Owner.RECORDER;
        return currentMicOwner.get();
    }

    static boolean isInteractiveDictationActive() {
        Owner owner = currentMicOwner.get();
        return owner == Owner.KEYBOARD || owner == Owner.DIALOGUE_MIC;
    }

    static boolean isPlaybackBlockedByRecorder() {
        if (RecorderService.isActive()) return true;
        Owner owner = currentMicOwner.get();
        return owner == Owner.RECORDER || owner == Owner.KEYBOARD || owner == Owner.DIALOGUE_MIC;
    }

    @Nullable
    static String conflictMessage(android.content.Context context, Conflict conflict) {
        if (context == null || conflict == null || conflict == Conflict.NONE) return null;
        switch (conflict) {
            case RECORDER_RECORDING:
                return context.getString(R.string.audio_conflict_recorder_active);
            case RECORDER_PAUSED:
                return context.getString(R.string.audio_conflict_recorder_paused);
            case KEYBOARD_ACTIVE:
                return context.getString(R.string.audio_conflict_keyboard_active);
            case DIALOGUE_ACTIVE:
                return context.getString(R.string.audio_conflict_dialogue_active);
            default:
                return context.getString(R.string.audio_conflict_busy);
        }
    }
}
