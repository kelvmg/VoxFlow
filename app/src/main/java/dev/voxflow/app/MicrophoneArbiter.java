package dev.voxflow.app;

import androidx.annotation.Nullable;

import java.util.concurrent.atomic.AtomicLong;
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
 *   <li>Playback leases ({@link #tryAcquirePlaybackLease(Owner)} /
 *       {@link #releasePlaybackLease(Owner, long)}) isolate individual player
 *       instances so one player can neither alias nor release another player's
 *       {@link Owner#PLAYER} lock.</li>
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

    private static final class Lease {
        static final Lease NONE = new Lease(Owner.NONE, 0L);
        final Owner owner;
        final long token;

        Lease(Owner owner, long token) {
            this.owner = owner;
            this.token = token;
        }
    }

    private static final AtomicReference<Lease> currentLease = new AtomicReference<>(Lease.NONE);
    private static final AtomicLong nextLeaseToken = new AtomicLong(1L);

    private MicrophoneArbiter() {}

    /**
     * Checks whether {@code requester} can use the microphone or audio output now.
     */
    static Conflict checkAvailability(Owner requester) {
        return checkAvailabilityInternal(requester, true, 0L);
    }

    /**
     * Checks availability for a lease-based caller holding {@code heldToken}
     * (pass {@code 0L} when no lease is currently held).
     */
    static Conflict checkAvailabilityForLease(Owner requester, long heldToken) {
        return checkAvailabilityInternal(requester, false, heldToken);
    }

    private static Conflict checkAvailabilityInternal(Owner requester,
                                                      boolean legacyCaller,
                                                      long heldToken) {
        if (requester != Owner.RECORDER && RecorderService.isActive()) {
            return RecorderService.isPaused()
                    ? Conflict.RECORDER_PAUSED
                    : Conflict.RECORDER_RECORDING;
        }
        Lease lease = currentLease.get();
        Owner mic = lease.owner;
        if (mic == Owner.NONE) {
            return Conflict.NONE;
        }
        if (mic == requester) {
            if (legacyCaller && lease.token == 0L) {
                return Conflict.NONE;
            }
            if (!legacyCaller && heldToken > 0L && lease.token == heldToken) {
                return Conflict.NONE;
            }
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
            Lease current = currentLease.get();
            if (current.owner == owner && current.token == 0L) return true;
            if (current.owner != Owner.NONE) return false;
            if (currentLease.compareAndSet(current, new Lease(owner, 0L))) {
                return true;
            }
        }
    }

    static void releaseMic(Owner owner) {
        if (owner == null || owner == Owner.NONE) return;
        while (true) {
            Lease current = currentLease.get();
            if (current.owner != owner || current.token != 0L) return;
            if (currentLease.compareAndSet(current, Lease.NONE)) return;
        }
    }

    static boolean tryAcquirePlayback(Owner owner) {
        if (owner != Owner.PLAYER && owner != Owner.DIALOGUE_TTS) return false;
        if (RecorderService.isActive()) return false;
        while (true) {
            Lease current = currentLease.get();
            if (current.owner == owner && current.token == 0L) return true;
            if (current.owner != Owner.NONE) return false;
            if (currentLease.compareAndSet(current, new Lease(owner, 0L))) {
                return true;
            }
        }
    }

    static void releasePlayback(Owner owner) {
        if (owner != Owner.PLAYER && owner != Owner.DIALOGUE_TTS) return;
        while (true) {
            Lease current = currentLease.get();
            if (current.owner != owner || current.token != 0L) return;
            if (currentLease.compareAndSet(current, Lease.NONE)) return;
        }
    }

    /**
     * Acquires an exclusive playback lease backed by a unique positive token.
     * Returns {@code 0L} if any owner (including another {@link Owner#PLAYER}
     * instance) currently holds the arbiter.
     */
    static long tryAcquirePlaybackLease(Owner owner) {
        if (owner != Owner.PLAYER && owner != Owner.DIALOGUE_TTS) return 0L;
        if (RecorderService.isActive()) return 0L;
        long token = nextLeaseToken.getAndIncrement();
        if (token <= 0L) {
            nextLeaseToken.compareAndSet(token + 1L, 1L);
            token = nextLeaseToken.getAndIncrement();
        }
        while (true) {
            Lease current = currentLease.get();
            if (current.owner != Owner.NONE) return 0L;
            if (currentLease.compareAndSet(current, new Lease(owner, token))) {
                return token;
            }
        }
    }

    /**
     * Releases only the exact lease identified by {@code (owner, token)}.
     * Returns {@code true} if the lease was active and released.
     */
    static boolean releasePlaybackLease(Owner owner, long token) {
        if ((owner != Owner.PLAYER && owner != Owner.DIALOGUE_TTS) || token <= 0L) return false;
        while (true) {
            Lease current = currentLease.get();
            if (current.owner != owner || current.token != token) return false;
            if (currentLease.compareAndSet(current, Lease.NONE)) return true;
        }
    }

    static Owner currentMicOwner() {
        if (RecorderService.isActive()) return Owner.RECORDER;
        return currentLease.get().owner;
    }

    static boolean isInteractiveDictationActive() {
        Owner owner = currentLease.get().owner;
        return owner == Owner.KEYBOARD || owner == Owner.DIALOGUE_MIC;
    }

    static boolean isPlaybackBlockedByRecorder() {
        if (RecorderService.isActive()) return true;
        Owner owner = currentLease.get().owner;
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
