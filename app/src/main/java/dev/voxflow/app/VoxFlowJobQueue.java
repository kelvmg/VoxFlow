package dev.voxflow.app;

import android.content.Context;
import android.database.sqlite.SQLiteException;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide persistent queue for long-running local transcription jobs
 * outside Activity lifecycles.
 *
 * <p>Key guarantees (Handoff.md §1.2):
 * <ul>
 *   <li>Every job has its own {@code jobId} and independent cancellation.</li>
 *   <li>Local ASR executes strictly sequentially (never two native engines at once).</li>
 *   <li>Between chunks, execution yields while interactive dictation
 *       ({@link MicrophoneArbiter#isInteractiveDictationActive()}) is active.</li>
 *   <li>Cancelling from a list, detail screen, or notification cancels only that job.</li>
 *   <li>Process death leaves persisted jobs in {@code interrupted_by_system} on restart,
 *       showing explicit "Retry" without auto-replaying network requests.</li>
 * </ul>
 */
final class VoxFlowJobQueue {
    interface Listener {
        void onJobUpdated(JobSnapshot snapshot);
    }

    static final class JobSnapshot {
        final String jobId;
        final long entryId;
        final String status;
        final int doneChunks;
        final int totalChunks;
        final String partialTranscript;
        final String errorMessage;

        JobSnapshot(String jobId, long entryId, String status, int doneChunks, int totalChunks,
                    String partialTranscript, String errorMessage) {
            this.jobId = jobId;
            this.entryId = entryId;
            this.status = status;
            this.doneChunks = doneChunks;
            this.totalChunks = totalChunks;
            this.partialTranscript = partialTranscript == null ? "" : partialTranscript;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
        }

        boolean isActive() {
            return JournalStore.BackgroundJob.STATUS_QUEUED.equals(status)
                    || JournalStore.BackgroundJob.STATUS_DIARIZING.equals(status)
                    || JournalStore.BackgroundJob.STATUS_RUNNING.equals(status);
        }
    }

    enum RequestLifecycle {
        ACTIVE,
        COMMITTING,
        COMPLETED,
        CANCELLED,
        FAILED
    }

    static final class QueuedRequest {
        final String jobId;
        final long entryId;
        final int expectedRevision;
        final DialogueSettings.InstalledModel model;
        final String languageTag;
        final boolean enableDiarization;
        final int speakerCountHint;
        volatile boolean cancelled;
        volatile boolean terminalPersisted;
        volatile AudioTranscriber.Handle activeHandle;
        RequestLifecycle lifecycle = RequestLifecycle.ACTIVE;

        QueuedRequest(String jobId, long entryId, int expectedRevision,
                      DialogueSettings.InstalledModel model,
                      String languageTag, boolean enableDiarization, int speakerCountHint) {
            this.jobId = jobId;
            this.entryId = entryId;
            this.expectedRevision = expectedRevision;
            this.model = model;
            this.languageTag = languageTag == null ? "" : languageTag;
            this.enableDiarization = enableDiarization;
            this.speakerCountHint = speakerCountHint;
        }
    }

    private static final class MainHandlerHolder {
        static final Handler INSTANCE = new Handler(Looper.getMainLooper());
    }
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final LinkedList<QueuedRequest> pendingQueue = new LinkedList<>();
    private static final Map<String, QueuedRequest> requestsById = new ConcurrentHashMap<>();
    private static final Map<Long, JobSnapshot> latestByEntry = new ConcurrentHashMap<>();
    private static final Map<Long, String> currentJobIdByEntry = new ConcurrentHashMap<>();
    private static final Object CANCEL_PERSIST_LOCK = new Object();
    private static final java.util.Set<String> unpersistedCancellations = ConcurrentHashMap.newKeySet();
    private static volatile QueuedRequest runningRequest = null;

    private VoxFlowJobQueue() {}

    static void addListener(Listener listener) {
        if (listener != null) listeners.addIfAbsent(listener);
    }

    static void removeListener(Listener listener) {
        if (listener != null) listeners.remove(listener);
    }

    @Nullable
    static JobSnapshot getSnapshotForEntry(Context context, long entryId) {
        Context app = context.getApplicationContext();
        flushUnpersistedCancellations(app);
        JobSnapshot live = latestByEntry.get(entryId);
        if (live != null) return live;
        return readPersistedSnapshotSynchronized(() ->
                JournalStore.get(app).getLatestJobForEntry(entryId, JournalStore.BackgroundJob.KIND_TRANSCRIBE));
    }

    interface PersistedJobReader {
        @Nullable JournalStore.BackgroundJob readLatest();
    }

    @Nullable
    static JobSnapshot readPersistedSnapshotSynchronized(PersistedJobReader dbReader) {
        synchronized (CANCEL_PERSIST_LOCK) {
            JournalStore.BackgroundJob persisted = dbReader.readLatest();
            if (persisted == null) return null;
            String status = resolvePersistedStatus(
                    persisted.jobId, persisted.status, unpersistedCancellations.contains(persisted.jobId));
            boolean cancelled = JournalStore.BackgroundJob.STATUS_CANCELLED.equals(status);
            return new JobSnapshot(
                    persisted.jobId,
                    persisted.entryId,
                    status,
                    cancelled ? 0 : persisted.progressDone,
                    cancelled ? 0 : persisted.progressTotal,
                    "",
                    cancelled ? "" : persisted.errorMessage);
        }
    }

    static boolean isActiveSnapshotForRequest(@Nullable QueuedRequest req, @Nullable JobSnapshot snap) {
        return req != null
                && !req.cancelled
                && req.lifecycle == RequestLifecycle.ACTIVE
                && snap != null
                && req.jobId.equals(snap.jobId)
                && snap.isActive();
    }

    static synchronized List<JobSnapshot> listActiveSnapshots() {
        List<JobSnapshot> out = new ArrayList<>();
        if (runningRequest != null) {
            JobSnapshot s = latestByEntry.get(runningRequest.entryId);
            if (isActiveSnapshotForRequest(runningRequest, s)) {
                out.add(s);
            }
        }
        for (QueuedRequest q : pendingQueue) {
            JobSnapshot s = latestByEntry.get(q.entryId);
            if (isActiveSnapshotForRequest(q, s)) {
                out.add(s);
            }
        }
        return out;
    }

    static String enqueueTranscription(Context context, long entryId,
                                       DialogueSettings.InstalledModel model,
                                       String languageTag) {
        Context app = context.getApplicationContext();
        flushUnpersistedCancellations(app);
        // Cancel any previous active job for this same entry so two jobs never race.
        cancelJobsForEntry(app, entryId);

        String jobId = "asr-" + UUID.randomUUID().toString();
        boolean diarize = DiarizationModels.shouldDiarize(app);
        int hint = DiarizationModels.getSpeakerCountHint(app);
        JournalEntry snapshotEntry;
        try {
            snapshotEntry = JournalStore.get(app).getById(entryId);
        } catch (SQLiteException e) {
            synchronized (VoxFlowJobQueue.class) {
                currentJobIdByEntry.put(entryId, jobId);
            }
            publish(new JobSnapshot(jobId, entryId, JournalStore.BackgroundJob.STATUS_FAILED,
                    0, 0, "", app.getString(R.string.note_save_failed_sqlite)));
            return jobId;
        }
        int expectedRevision = snapshotEntry == null ? 0 : snapshotEntry.revision;
        QueuedRequest req = new QueuedRequest(
                jobId, entryId, expectedRevision, model, languageTag, diarize, hint);

        long now = System.currentTimeMillis();
        boolean persisted = JournalStore.get(app).upsertJob(new JournalStore.BackgroundJob(
                jobId,
                JournalStore.BackgroundJob.KIND_TRANSCRIBE,
                entryId,
                "",
                expectedRevision,
                "",
                JournalStore.BackgroundJob.STATUS_QUEUED,
                0,
                0,
                "",
                "",
                now,
                now));
        if (!persisted) {
            synchronized (VoxFlowJobQueue.class) {
                currentJobIdByEntry.put(entryId, jobId);
            }
            publish(new JobSnapshot(jobId, entryId, JournalStore.BackgroundJob.STATUS_FAILED,
                    0, 0, "", app.getString(R.string.note_save_failed_sqlite)));
            return jobId;
        }

        synchronized (VoxFlowJobQueue.class) {
            currentJobIdByEntry.put(entryId, jobId);
            requestsById.put(jobId, req);
            pendingQueue.addLast(req);
        }
        publish(new JobSnapshot(jobId, entryId, JournalStore.BackgroundJob.STATUS_QUEUED, 0, 0, "", ""));
        TranscriptionService.ensureStarted(app);
        return jobId;
    }

    /**
     * Atomically transitions {@code req} from {@code ACTIVE} to {@code COMMITTING},
     * granting exclusive ownership to persist the completed transcript. Returns
     * {@code false} if the job was already cancelled or terminated.
     */
    static synchronized boolean tryBeginCommit(QueuedRequest req) {
        if (req == null || req.cancelled || req.lifecycle != RequestLifecycle.ACTIVE) {
            return false;
        }
        req.lifecycle = RequestLifecycle.COMMITTING;
        return true;
    }

    /**
     * Atomically transitions {@code req} from {@code ACTIVE} to {@code CANCELLED}.
     * Returns {@code false} if commit has already started or the job terminated.
     */
    static synchronized boolean tryTransitionCancel(QueuedRequest req) {
        if (req == null || req.lifecycle != RequestLifecycle.ACTIVE) {
            return false;
        }
        req.lifecycle = RequestLifecycle.CANCELLED;
        req.cancelled = true;
        return true;
    }

    /**
     * Atomically transitions {@code req} from {@code ACTIVE} to {@code FAILED}.
     * Returns {@code false} if the job was already cancelled or terminated.
     */
    static synchronized boolean tryTransitionError(QueuedRequest req) {
        if (req == null || req.cancelled || req.lifecycle != RequestLifecycle.ACTIVE) {
            return false;
        }
        req.lifecycle = RequestLifecycle.FAILED;
        return true;
    }

    static synchronized void finishCommitState(QueuedRequest req, RequestLifecycle finalState) {
        if (req != null && req.lifecycle == RequestLifecycle.COMMITTING) {
            req.lifecycle = finalState;
        }
    }

    static synchronized RequestLifecycle getLifecycle(QueuedRequest req) {
        return req == null ? RequestLifecycle.FAILED : req.lifecycle;
    }

    static synchronized boolean canEmitProgress(QueuedRequest req) {
        return req != null && !req.cancelled && req.lifecycle == RequestLifecycle.ACTIVE;
    }

    static void attachActiveHandle(QueuedRequest req, AudioTranscriber.Handle handle) {
        if (req == null || handle == null) return;
        boolean alreadyCancelled;
        synchronized (VoxFlowJobQueue.class) {
            alreadyCancelled = req.cancelled || req.lifecycle != RequestLifecycle.ACTIVE;
            if (!alreadyCancelled) {
                req.activeHandle = handle;
            }
        }
        if (alreadyCancelled) {
            handle.cancel();
        }
    }

    static synchronized void detachActiveHandle(QueuedRequest req, AudioTranscriber.Handle handle) {
        if (req != null && req.activeHandle == handle) {
            req.activeHandle = null;
        }
    }

    static boolean cancelJob(Context context, String jobId) {
        if (jobId == null || jobId.isEmpty()) return false;
        Context app = context.getApplicationContext();
        QueuedRequest target;
        AudioTranscriber.Handle handleToCancel;
        synchronized (VoxFlowJobQueue.class) {
            target = requestsById.get(jobId);
            if (target == null || !tryTransitionCancel(target)) {
                return false;
            }
            if (pendingQueue.remove(target)) {
                requestsById.remove(jobId);
            }
            handleToCancel = target.activeHandle;
        }
        if (handleToCancel != null) {
            handleToCancel.cancel();
        }
        // Register unpersisted cancellation BEFORE publishing so neither
        // clearFinishedEntrySnapshot() nor getSnapshotForEntry() can drop or
        // revert to stale "queued" while persistence is in flight or fails.
        synchronized (CANCEL_PERSIST_LOCK) {
            unpersistedCancellations.add(jobId);
        }
        publish(new JobSnapshot(jobId, target.entryId, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", ""));
        persistCancellationSynchronized(target, jobId,
                id -> persistJobStateWithRetry(app, id, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", true));
        return true;
    }

    static void flushUnpersistedCancellations(Context app) {
        if (unpersistedCancellations.isEmpty()) return;
        JournalStore store = JournalStore.get(app);
        flushUnpersistedCancellationsSynchronized(jobId ->
                store.updateJobState(jobId, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, ""));
    }

    interface CancellationPersister {
        boolean persistCancelled(String jobId);
    }

    static boolean persistCancellationSynchronized(@Nullable QueuedRequest req, String jobId,
                                                   CancellationPersister persister) {
        synchronized (CANCEL_PERSIST_LOCK) {
            if (req != null && req.terminalPersisted) {
                unpersistedCancellations.remove(jobId);
                return true;
            }
            unpersistedCancellations.add(jobId);
            boolean persisted = persister.persistCancelled(jobId);
            if (persisted) {
                if (req != null) req.terminalPersisted = true;
                unpersistedCancellations.remove(jobId);
            }
            return persisted;
        }
    }

    static void flushUnpersistedCancellationsSynchronized(CancellationPersister persister) {
        synchronized (CANCEL_PERSIST_LOCK) {
            if (unpersistedCancellations.isEmpty()) return;
            for (String jobId : new ArrayList<>(unpersistedCancellations)) {
                if (persister.persistCancelled(jobId)) {
                    unpersistedCancellations.remove(jobId);
                }
            }
        }
    }

    /** Pure helper exposing effective status when an unpersisted cancellation exists in memory. */
    static String resolvePersistedStatus(String jobId, String dbStatus, boolean hasPendingCancel) {
        return hasPendingCancel ? JournalStore.BackgroundJob.STATUS_CANCELLED : dbStatus;
    }

    static boolean canClearFinishedSnapshot(@Nullable JobSnapshot snap) {
        return snap != null
                && !snap.isActive()
                && !unpersistedCancellations.contains(snap.jobId);
    }

    static void cancelJobsForEntry(Context context, long entryId) {
        if (entryId <= 0) return;
        List<String> toCancel = new ArrayList<>();
        synchronized (VoxFlowJobQueue.class) {
            if (runningRequest != null && runningRequest.entryId == entryId) {
                toCancel.add(runningRequest.jobId);
            }
            for (QueuedRequest q : pendingQueue) {
                if (q.entryId == entryId) {
                    toCancel.add(q.jobId);
                }
            }
        }
        for (String id : toCancel) {
            cancelJob(context, id);
        }
    }

    @Nullable
    static synchronized QueuedRequest pollNextRequest() {
        Iterator<QueuedRequest> it = pendingQueue.iterator();
        while (it.hasNext()) {
            QueuedRequest next = it.next();
            it.remove();
            if (!next.cancelled) {
                runningRequest = next;
                return next;
            }
            requestsById.remove(next.jobId);
        }
        runningRequest = null;
        return null;
    }

    static synchronized void finishRunningRequest(QueuedRequest req) {
        if (req != null) {
            requestsById.remove(req.jobId);
            if (runningRequest == req) {
                runningRequest = null;
            }
        }
    }

    static synchronized int pendingCount() {
        return pendingQueue.size();
    }

    @Nullable
    static QueuedRequest getRunningRequest() {
        return runningRequest;
    }

    /**
     * Runs a worker body with a fallback error handler and guarantees that
     * {@code markDone} always executes even if both {@code body} and
     * {@code fallbackError} throw {@link Throwable} (such as {@link OutOfMemoryError}).
     */
    static void runWithGuaranteedDone(Runnable body, Runnable fallbackError, Runnable markDone) {
        try {
            body.run();
        } finally {
            try {
                fallbackError.run();
            } catch (Throwable ignored) {
            } finally {
                markDone.run();
            }
        }
    }

    /**
     * Emits a non-terminal progress update only if {@code req} is still
     * {@code ACTIVE}, atomically checking lifecycle state, updating the latest
     * snapshot, and enqueuing listener delivery under the queue monitor so a
     * late progress tick can never revive a cancelled job in the UI.
     */
    static boolean updateNonTerminalProgress(Context app, QueuedRequest req, String status,
                                             int done, int total, String partial) {
        synchronized (VoxFlowJobQueue.class) {
            if (!canEmitProgress(req)) {
                return false;
            }
        }
        boolean persisted = JournalStore.get(app).updateActiveJobProgress(req.jobId, status, done, total);
        JobSnapshot snap = new JobSnapshot(req.jobId, req.entryId, status, done, total, partial, "");
        synchronized (VoxFlowJobQueue.class) {
            if (!canEmitProgress(req)) {
                return false;
            }
            if (!acceptSnapshotLocked(snap)) {
                return false;
            }
            enqueueDeliveryLocked(snap);
        }
        return persisted;
    }

    static boolean updateProgress(Context app, QueuedRequest req, String status,
                                  int done, int total, String partial, String error) {
        boolean persisted;
        if (JournalStore.BackgroundJob.STATUS_CANCELLED.equals(status)) {
            // Route every STATUS_CANCELLED persistence through the unified
            // unpersisted-cancellation guard BEFORE publishing the snapshot so
            // failed SQLite writes stay tracked and pinned until flushed.
            persisted = ensureTerminalPersisted(app, req, status, "");
        } else {
            boolean isTerminal = !JournalStore.isActiveJobStatus(status);
            persisted = persistJobStateWithRetry(app, req.jobId, status, done, total, error, isTerminal);
            if (isTerminal && persisted) {
                req.terminalPersisted = true;
            }
        }
        publish(new JobSnapshot(req.jobId, req.entryId, status, done, total, partial, error));
        return persisted;
    }

    static boolean ensureTerminalPersisted(Context app, QueuedRequest req, String status, String error) {
        if (req == null) return true;
        if (req.terminalPersisted) return true;
        if (JournalStore.BackgroundJob.STATUS_CANCELLED.equals(status)) {
            return persistCancellationSynchronized(req, req.jobId,
                    id -> persistJobStateWithRetry(app, id, status, 0, 0, "", true));
        }
        boolean persisted = persistJobStateWithRetry(app, req.jobId, status, 0, 0, error, true);
        if (persisted) {
            req.terminalPersisted = true;
        }
        return persisted;
    }

    static void publishCompletedSnapshot(QueuedRequest req, String transcript) {
        req.terminalPersisted = true;
        publish(new JobSnapshot(req.jobId, req.entryId,
                JournalStore.BackgroundJob.STATUS_COMPLETED, 1, 1, transcript, ""));
    }

    private static boolean persistJobStateWithRetry(Context app, String jobId, String status,
                                                    int done, int total, String error,
                                                    boolean retryOnFailure) {
        JournalStore store = JournalStore.get(app);
        if (store.updateJobState(jobId, status, done, total, error)) {
            return true;
        }
        if (!retryOnFailure) {
            return false;
        }
        try {
            Thread.sleep(50L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return store.updateJobState(jobId, status, done, total, error);
    }

    static void clearFinishedEntrySnapshot(long entryId) {
        synchronized (VoxFlowJobQueue.class) {
            JobSnapshot snap = latestByEntry.get(entryId);
            // Keep the in-memory CANCELLED snapshot pinned until SQLite persists it.
            if (canClearFinishedSnapshot(snap)) {
                latestByEntry.remove(entryId);
            }
        }
    }

    /** Pure monotonic snapshot guard: never lets an active snapshot supersede a terminal one for the same job. */
    static boolean shouldAcceptSnapshot(@Nullable String activeJobId,
                                        @Nullable JobSnapshot previous,
                                        JobSnapshot next) {
        if (next == null) return false;
        if (activeJobId != null && !activeJobId.equals(next.jobId)) {
            return false;
        }
        if (previous != null && previous.jobId.equals(next.jobId)
                && !previous.isActive() && next.isActive()) {
            return false;
        }
        return true;
    }

    private static boolean acceptSnapshotLocked(JobSnapshot snapshot) {
        String activeId = currentJobIdByEntry.get(snapshot.entryId);
        JobSnapshot prev = latestByEntry.get(snapshot.entryId);
        if (!shouldAcceptSnapshot(activeId, prev, snapshot)) {
            return false;
        }
        latestByEntry.put(snapshot.entryId, snapshot);
        return true;
    }

    private static void enqueueDeliveryLocked(JobSnapshot snapshot) {
        // Posting under VoxFlowJobQueue.class guarantees listener delivery on
        // the main Looper preserves the exact monotonic order of latestByEntry.
        MainHandlerHolder.INSTANCE.post(() -> {
            for (Listener l : listeners) {
                l.onJobUpdated(snapshot);
            }
        });
    }

    private static void publish(JobSnapshot snapshot) {
        synchronized (VoxFlowJobQueue.class) {
            if (!acceptSnapshotLocked(snapshot)) {
                return;
            }
            enqueueDeliveryLocked(snapshot);
        }
    }
}
