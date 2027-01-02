package dev.voxflow.app;

import android.content.Context;

import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide access point to the deep {@link TranscriptionEngine} module for
 * persistent, sequential local transcription jobs outside Activity lifecycles.
 *
 * <p>All queue state, pump orchestration, interactive-dictation yielding,
 * atomic commit-vs-cancel arbitration, and unpersisted-cancellation retry
 * guards live inside {@link TranscriptionEngine}.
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

    private static final CopyOnWriteArrayList<Listener> SHARED_LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile TranscriptionEngine engine;

    private VoxFlowJobQueue() {}

    static TranscriptionEngine engine(Context context) {
        TranscriptionEngine current = engine;
        if (current != null) return current;
        synchronized (VoxFlowJobQueue.class) {
            if (engine == null) {
                engine = TranscriptionEngine.createProduction(context, SHARED_LISTENERS);
            }
            return engine;
        }
    }

    static void addListener(Listener listener) {
        if (listener != null) SHARED_LISTENERS.addIfAbsent(listener);
    }

    static void removeListener(Listener listener) {
        if (listener != null) SHARED_LISTENERS.remove(listener);
    }

    @Nullable
    static JobSnapshot getSnapshotForEntry(Context context, long entryId) {
        return engine(context).getSnapshotForEntry(entryId);
    }

    static List<JobSnapshot> listActiveSnapshots() {
        TranscriptionEngine current = engine;
        return current == null ? Collections.emptyList() : current.listActiveSnapshots();
    }

    static String enqueueTranscription(Context context, long entryId,
                                       DialogueSettings.InstalledModel model,
                                       String languageTag) {
        return engine(context).enqueueTranscription(entryId, model, languageTag);
    }

    static boolean cancelJob(Context context, String jobId) {
        return engine(context).cancelJob(jobId);
    }

    static void cancelJobsForEntry(Context context, long entryId) {
        if (entryId <= 0) return;
        engine(context).cancelJobsForEntry(entryId);
    }

    static void clearFinishedEntrySnapshot(long entryId) {
        TranscriptionEngine current = engine;
        if (current != null) {
            current.clearFinishedEntrySnapshot(entryId);
        }
    }

    static boolean hasRunningJob() {
        TranscriptionEngine current = engine;
        return current != null && current.hasRunningJob();
    }

    static boolean hasRunningOrPendingJobs() {
        TranscriptionEngine current = engine;
        return current != null && current.hasRunningOrPendingJobs();
    }

    static boolean isIdleAtGeneration(long idleGeneration) {
        TranscriptionEngine current = engine;
        return current == null || current.isIdleAtGeneration(idleGeneration);
    }

    static void detachNotificationSinkIfCreated(TranscriptionEngine.NotificationSink sink) {
        TranscriptionEngine current = engine;
        if (current != null) {
            current.detachNotificationSink(sink);
        }
    }

    static boolean shouldAcceptSnapshot(@Nullable String activeJobId,
                                        @Nullable JobSnapshot previous,
                                        JobSnapshot next) {
        return TranscriptionEngine.shouldAcceptSnapshot(activeJobId, previous, next);
    }

    static void runWithGuaranteedDone(Runnable body, Runnable fallbackError, Runnable markDone) {
        TranscriptionEngine.runWithGuaranteedDone(body, fallbackError, markDone);
    }
}
