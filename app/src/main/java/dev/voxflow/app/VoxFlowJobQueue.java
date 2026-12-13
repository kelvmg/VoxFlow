package dev.voxflow.app;

import android.content.Context;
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

    static final class QueuedRequest {
        final String jobId;
        final long entryId;
        final int expectedRevision;
        final DialogueSettings.InstalledModel model;
        final String languageTag;
        final boolean enableDiarization;
        final int speakerCountHint;
        volatile boolean cancelled;
        volatile AudioTranscriber.Handle activeHandle;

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

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final LinkedList<QueuedRequest> pendingQueue = new LinkedList<>();
    private static final Map<String, QueuedRequest> requestsById = new ConcurrentHashMap<>();
    private static final Map<Long, JobSnapshot> latestByEntry = new ConcurrentHashMap<>();
    private static final Map<Long, String> currentJobIdByEntry = new ConcurrentHashMap<>();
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
        JobSnapshot live = latestByEntry.get(entryId);
        if (live != null) return live;
        JournalStore.BackgroundJob persisted =
                JournalStore.get(context).getLatestJobForEntry(entryId, JournalStore.BackgroundJob.KIND_TRANSCRIBE);
        if (persisted == null) return null;
        return new JobSnapshot(
                persisted.jobId,
                persisted.entryId,
                persisted.status,
                persisted.progressDone,
                persisted.progressTotal,
                "",
                persisted.errorMessage);
    }

    static synchronized List<JobSnapshot> listActiveSnapshots() {
        List<JobSnapshot> out = new ArrayList<>();
        if (runningRequest != null) {
            JobSnapshot s = latestByEntry.get(runningRequest.entryId);
            if (s != null) out.add(s);
        }
        for (QueuedRequest q : pendingQueue) {
            JobSnapshot s = latestByEntry.get(q.entryId);
            if (s != null) out.add(s);
        }
        return out;
    }

    static String enqueueTranscription(Context context, long entryId,
                                       DialogueSettings.InstalledModel model,
                                       String languageTag) {
        Context app = context.getApplicationContext();
        // Cancel any previous active job for this same entry so two jobs never race.
        cancelJobsForEntry(app, entryId);

        String jobId = "asr-" + UUID.randomUUID().toString();
        boolean diarize = DiarizationModels.shouldDiarize(app);
        int hint = DiarizationModels.getSpeakerCountHint(app);
        JournalEntry snapshotEntry = JournalStore.get(app).getById(entryId);
        int expectedRevision = snapshotEntry == null ? 0 : snapshotEntry.revision;
        QueuedRequest req = new QueuedRequest(
                jobId, entryId, expectedRevision, model, languageTag, diarize, hint);

        long now = System.currentTimeMillis();
        JournalStore.get(app).upsertJob(new JournalStore.BackgroundJob(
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

        synchronized (VoxFlowJobQueue.class) {
            currentJobIdByEntry.put(entryId, jobId);
            requestsById.put(jobId, req);
            pendingQueue.addLast(req);
        }
        publish(new JobSnapshot(jobId, entryId, JournalStore.BackgroundJob.STATUS_QUEUED, 0, 0, "", ""));
        TranscriptionService.ensureStarted(app);
        return jobId;
    }

    static boolean cancelJob(Context context, String jobId) {
        if (jobId == null || jobId.isEmpty()) return false;
        Context app = context.getApplicationContext();
        QueuedRequest target;
        synchronized (VoxFlowJobQueue.class) {
            target = requestsById.get(jobId);
            if (target == null) return false;
            target.cancelled = true;
            if (pendingQueue.remove(target)) {
                requestsById.remove(jobId);
            }
            if (target.activeHandle != null) {
                target.activeHandle.cancel();
            }
        }
        JournalStore.get(app).updateJobState(jobId, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "");
        publish(new JobSnapshot(jobId, target.entryId, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", ""));
        return true;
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

    static void updateProgress(Context app, QueuedRequest req, String status,
                               int done, int total, String partial, String error) {
        JournalStore.get(app).updateJobState(req.jobId, status, done, total, error);
        publish(new JobSnapshot(req.jobId, req.entryId, status, done, total, partial, error));
    }

    static void clearFinishedEntrySnapshot(long entryId) {
        synchronized (VoxFlowJobQueue.class) {
            JobSnapshot snap = latestByEntry.get(entryId);
            if (snap != null && !snap.isActive()) {
                latestByEntry.remove(entryId);
            }
        }
    }

    private static void publish(JobSnapshot snapshot) {
        synchronized (VoxFlowJobQueue.class) {
            String activeId = currentJobIdByEntry.get(snapshot.entryId);
            // Drop stale notifications from superseded/cancelled older jobs for the same entry.
            if (activeId != null && !activeId.equals(snapshot.jobId)) {
                return;
            }
            latestByEntry.put(snapshot.entryId, snapshot);
        }
        MAIN.post(() -> {
            for (Listener l : listeners) {
                l.onJobUpdated(snapshot);
            }
        });
    }
}
