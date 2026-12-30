package dev.voxflow.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Coordinates delayed finalization of soft-deleted {@link JournalEntry} items
 * across activity lifecycles and process restarts.
 *
 * <p>Each deletion has its own independent timer so multiple consecutive
 * deletions never cancel or extend one another. Expired deletions are finalized
 * immediately on app startup via {@link #scheduleOrFinalizePending(Context)}.
 */
final class DeletionFinalizer {
    interface MirrorStatusListener {
        void onDeletionFinalized(long entryId, MarkdownMirror.DeleteResult mirrorResult);
    }

    static final class PendingUndoNotice {
        final long entryId;
        final int messageRes;
        final long deadlineAtMs;

        PendingUndoNotice(long entryId, int messageRes, long deadlineAtMs) {
            this.entryId = entryId;
            this.messageRes = messageRes;
            this.deadlineAtMs = deadlineAtMs;
        }

        long remainingMs() {
            return Math.max(0L, deadlineAtMs - System.currentTimeMillis());
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<Long, Runnable> PENDING_TIMERS = new HashMap<>();
    private static PendingUndoNotice pendingUndoNotice;

    private DeletionFinalizer() {}

    static synchronized void setPendingUndoNotice(long entryId, int messageRes, long timeoutMs) {
        pendingUndoNotice = new PendingUndoNotice(
                entryId, messageRes, System.currentTimeMillis() + Math.max(1000L, timeoutMs));
    }

    @Nullable
    static synchronized PendingUndoNotice consumePendingUndoNotice() {
        PendingUndoNotice notice = pendingUndoNotice;
        pendingUndoNotice = null;
        if (notice == null || notice.remainingMs() <= 500L) {
            return null;
        }
        return notice;
    }

    /**
     * Soft-deletes {@code entryId} for {@link JournalStore#undoDeleteTimeoutMs(Context)}
     * and schedules independent background finalization.
     */
    static synchronized long softDeleteWithUndo(Context context, long entryId,
                                                @Nullable MirrorStatusListener listener) {
        Context app = context.getApplicationContext();
        long timeoutMs = JournalStore.undoDeleteTimeoutMs(app);
        long deadlineAt = System.currentTimeMillis() + timeoutMs;
        // Cancel any active background jobs bound to this entry immediately.
        VoxFlowJobQueue.cancelJobsForEntry(app, entryId);
        boolean ok = JournalStore.get(app).softDeleteEntry(entryId, deadlineAt);
        if (!ok) return -1L;
        scheduleTimerLocked(app, entryId, timeoutMs, listener);
        return timeoutMs;
    }

    /** Restores a soft-deleted entry and cancels its pending finalization timer. */
    static synchronized boolean undoDelete(Context context, long entryId) {
        cancelTimerLocked(entryId);
        return JournalStore.get(context.getApplicationContext()).restoreDeletedEntry(entryId);
    }

    /**
     * Called on {@link App#onCreate()}: immediately finalizes any expired
     * soft-deleted rows and re-arms timers for those still within their undo window.
     */
    static synchronized void scheduleOrFinalizePending(Context context) {
        Context app = context.getApplicationContext();
        JournalStore store = JournalStore.get(app);
        long now = System.currentTimeMillis();
        store.finalizeExpiredDeletions(now, null);
        List<JournalEntry> remaining = store.listPendingDeletions();
        for (JournalEntry entry : remaining) {
            // Preserve timers armed in this process (which may carry an active UI MirrorStatusListener).
            if (PENDING_TIMERS.containsKey(entry.id)) continue;
            long delay = Math.max(500L, entry.deleteDeadlineAt - now);
            scheduleTimerLocked(app, entry.id, delay, null);
        }
    }

    private static void scheduleTimerLocked(Context app, long entryId, long delayMs,
                                            @Nullable MirrorStatusListener listener) {
        cancelTimerLocked(entryId);
        Runnable task = () -> {
            synchronized (DeletionFinalizer.class) {
                PENDING_TIMERS.remove(entryId);
            }
            JournalEntry entry = JournalStore.get(app).getByIdIncludingDeleted(entryId);
            if (entry == null || !entry.isDeleted()) return;
            JournalStore.get(app).finalizeDeletionNow(entryId, result -> {
                if (listener != null) {
                    listener.onDeletionFinalized(entryId, result);
                }
            });
        };
        PENDING_TIMERS.put(entryId, task);
        MAIN.postDelayed(task, Math.max(500L, delayMs));
    }

    private static void cancelTimerLocked(long entryId) {
        Runnable existing = PENDING_TIMERS.remove(entryId);
        if (existing != null) {
            MAIN.removeCallbacks(existing);
        }
    }
}
