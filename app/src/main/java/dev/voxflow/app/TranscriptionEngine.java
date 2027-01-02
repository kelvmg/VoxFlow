package dev.voxflow.app;

import android.content.Context;
import android.database.sqlite.SQLiteException;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Deep, self-contained background transcription engine combining the persistent
 * job queue, sequential ASR pump loop, interactive-dictation yield, atomic
 * commit-vs-cancel arbitration, and unpersisted-cancellation retry guards
 * behind narrow {@link JobStore}, {@link AsrRunner}, {@link Environment},
 * {@link ServiceStarter}, and {@link NotificationSink} adapters.
 *
 * <p>External callers interact only with {@link #enqueueTranscription},
 * {@link #cancelJob}, {@link #cancelJobsForEntry}, {@link #getSnapshotForEntry},
 * {@link #listActiveSnapshots}, {@link #clearFinishedEntrySnapshot}, and
 * {@link #addListener}/{@link #removeListener}. All 5-state lifecycle
 * transitions and terminal-persistence retries stay strictly internal.
 */
final class TranscriptionEngine {

    private static final String TAG = "VoxFlowTranscribeEng";

    static final class EntryInfo {
        final long id;
        final int revision;
        final boolean deleted;
        @Nullable final File audioFile;

        EntryInfo(long id, int revision, boolean deleted, @Nullable File audioFile) {
            this.id = id;
            this.revision = revision;
            this.deleted = deleted;
            this.audioFile = audioFile;
        }
    }

    interface JobStore {
        @Nullable EntryInfo getEntry(long entryId);
        boolean upsertJob(JournalStore.BackgroundJob job);
        boolean updateJobState(String jobId, String status, int done, int total, String error);
        boolean updateActiveJobProgress(String jobId, String status, int done, int total);
        @Nullable JournalStore.BackgroundJob getLatestTranscribeJob(long entryId);
        JournalStore.TranscriptionApplyResult applyTranscriptionAndCompleteJobIfRevisionMatches(
                long entryId, int expectedRevision, String transcript,
                String modelName, String speakersJson, String jobId);
    }

    interface JobHandle {
        void cancel();
        void awaitWorkerDone() throws InterruptedException;
    }

    interface AsrRunner {
        JobHandle start(File audioFile,
                        DialogueSettings.InstalledModel model,
                        String languageTag,
                        boolean enableDiarization,
                        int speakerCountHint,
                        AudioTranscriber.Callback callback);
    }

    interface Environment {
        boolean shouldDiarize();
        int speakerCountHint();
        boolean isInteractiveDictationActive();
        void sleepMs(long ms) throws InterruptedException;
        long nowMs();
        String errorSqliteFailed();
        String errorNoAudio();
        String errorTranscribeFailed();
        String errorRevisionConflict();
    }

    interface ServiceStarter {
        void ensureStarted();
    }

    interface NotificationSink {
        void onJobStarting(String jobId, long entryId);
        void onJobDiarizing(String jobId, long entryId);
        void onJobProgress(String jobId, long entryId, int done, int total);
        void onPumpIdle(long idleGeneration);
    }

    private enum RequestLifecycle {
        ACTIVE,
        COMMITTING,
        COMPLETED,
        CANCELLED,
        FAILED
    }

    private static final class QueuedRequest {
        final String jobId;
        final long entryId;
        final int expectedRevision;
        final DialogueSettings.InstalledModel model;
        final String languageTag;
        final boolean enableDiarization;
        final int speakerCountHint;
        volatile boolean cancelled;
        volatile boolean terminalPersisted;
        volatile boolean terminalPublished;
        @Nullable volatile String lastFailureError;
        @Nullable volatile JobHandle activeHandle;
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

    private static final Executor DEFAULT_PUMP_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-job-pump");
        t.setDaemon(true);
        return t;
    });

    private static volatile Handler defaultMainHandler;
    private static final Executor DEFAULT_DELIVERY_EXECUTOR = runnable -> {
        Handler h = defaultMainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            defaultMainHandler = h;
        }
        h.post(runnable);
    };

    private final JobStore store;
    private final AsrRunner asrRunner;
    private final Environment env;
    @Nullable private final ServiceStarter serviceStarter;
    private final Executor pumpExecutor;
    private final Executor deliveryExecutor;

    private final Object stateLock = new Object();
    private final Object cancelPersistLock = new Object();

    private final CopyOnWriteArrayList<VoxFlowJobQueue.Listener> listeners;
    private final LinkedList<QueuedRequest> pendingQueue = new LinkedList<>();
    private final Map<String, QueuedRequest> requestsById = new ConcurrentHashMap<>();
    private final Map<Long, VoxFlowJobQueue.JobSnapshot> latestByEntry = new ConcurrentHashMap<>();
    private final Map<Long, String> currentJobIdByEntry = new ConcurrentHashMap<>();
    private final Set<String> unpersistedCancellations = ConcurrentHashMap.newKeySet();

    @Nullable private volatile QueuedRequest runningRequest = null;
    private boolean pumping = false;
    private long pumpGeneration = 0L;
    @Nullable private volatile NotificationSink notificationSink;

    TranscriptionEngine(@NonNull JobStore store,
                        @NonNull AsrRunner asrRunner,
                        @NonNull Environment env,
                        @Nullable ServiceStarter serviceStarter,
                        @Nullable NotificationSink initialSink,
                        @NonNull Executor pumpExecutor,
                        @NonNull Executor deliveryExecutor) {
        this(store, asrRunner, env, serviceStarter, initialSink,
                pumpExecutor, deliveryExecutor, new CopyOnWriteArrayList<>());
    }

    TranscriptionEngine(@NonNull JobStore store,
                        @NonNull AsrRunner asrRunner,
                        @NonNull Environment env,
                        @Nullable ServiceStarter serviceStarter,
                        @Nullable NotificationSink initialSink,
                        @NonNull Executor pumpExecutor,
                        @NonNull Executor deliveryExecutor,
                        @NonNull CopyOnWriteArrayList<VoxFlowJobQueue.Listener> sharedListeners) {
        this.store = store;
        this.asrRunner = asrRunner;
        this.env = env;
        this.serviceStarter = serviceStarter;
        this.notificationSink = initialSink;
        this.pumpExecutor = pumpExecutor;
        this.deliveryExecutor = deliveryExecutor;
        this.listeners = sharedListeners;
    }

    static TranscriptionEngine createProduction(
            @NonNull Context context,
            @NonNull CopyOnWriteArrayList<VoxFlowJobQueue.Listener> sharedListeners) {
        Context app = AiExecutionGateway.safeAppContext(context);
        if (app == null) app = context;
        final Context appCtx = app;

        JobStore prodStore = new JobStore() {
            @Override
            @Nullable
            public EntryInfo getEntry(long entryId) {
                JournalStore js = JournalStore.get(appCtx);
                JournalEntry e = js.getById(entryId);
                if (e == null) return null;
                return new EntryInfo(e.id, e.revision, e.isDeleted(), js.audioFileFor(e));
            }

            @Override
            public boolean upsertJob(JournalStore.BackgroundJob job) {
                return JournalStore.get(appCtx).upsertJob(job);
            }

            @Override
            public boolean updateJobState(String jobId, String status, int done, int total, String error) {
                return JournalStore.get(appCtx).updateJobState(jobId, status, done, total, error);
            }

            @Override
            public boolean updateActiveJobProgress(String jobId, String status, int done, int total) {
                return JournalStore.get(appCtx).updateActiveJobProgress(jobId, status, done, total);
            }

            @Override
            @Nullable
            public JournalStore.BackgroundJob getLatestTranscribeJob(long entryId) {
                return JournalStore.get(appCtx).getLatestJobForEntry(
                        entryId, JournalStore.BackgroundJob.KIND_TRANSCRIBE);
            }

            @Override
            public JournalStore.TranscriptionApplyResult applyTranscriptionAndCompleteJobIfRevisionMatches(
                    long entryId, int expectedRevision, String transcript,
                    String modelName, String speakersJson, String jobId) {
                return JournalStore.get(appCtx).applyTranscriptionAndCompleteJobIfRevisionMatches(
                        entryId, expectedRevision, transcript, modelName, speakersJson, jobId);
            }
        };

        AsrRunner prodRunner = (audioFile, model, languageTag, enableDiarization, speakerCountHint, callback) -> {
            AudioTranscriber.Handle handle = AudioTranscriber.transcribeFile(
                    appCtx, audioFile, model, languageTag, enableDiarization, speakerCountHint,
                    /* dispatchOnMainThread= */ false, callback);
            return new JobHandle() {
                @Override public void cancel() { handle.cancel(); }
                @Override public void awaitWorkerDone() throws InterruptedException { handle.awaitWorkerDone(); }
            };
        };

        Environment prodEnv = new Environment() {
            @Override public boolean shouldDiarize() { return DiarizationModels.shouldDiarize(appCtx); }
            @Override public int speakerCountHint() { return DiarizationModels.getSpeakerCountHint(appCtx); }
            @Override public boolean isInteractiveDictationActive() { return MicrophoneArbiter.isInteractiveDictationActive(); }
            @Override public void sleepMs(long ms) throws InterruptedException { Thread.sleep(ms); }
            @Override public long nowMs() { return System.currentTimeMillis(); }
            @Override public String errorSqliteFailed() { return appCtx.getString(R.string.note_save_failed_sqlite); }
            @Override public String errorNoAudio() { return appCtx.getString(R.string.recorder_error_no_audio); }
            @Override public String errorTranscribeFailed() { return appCtx.getString(R.string.recorder_error_transcribe); }
            @Override public String errorRevisionConflict() { return appCtx.getString(R.string.job_failed_revision_conflict); }
        };

        ServiceStarter starter = () -> TranscriptionService.ensureStarted(appCtx);

        return new TranscriptionEngine(
                prodStore, prodRunner, prodEnv, starter, null,
                DEFAULT_PUMP_EXECUTOR, DEFAULT_DELIVERY_EXECUTOR, sharedListeners);
    }

    void attachNotificationSink(@NonNull NotificationSink sink) {
        synchronized (stateLock) {
            this.notificationSink = sink;
            this.pumpGeneration++;
        }
    }

    void detachNotificationSink(@NonNull NotificationSink sink) {
        synchronized (stateLock) {
            if (this.notificationSink == sink) {
                this.notificationSink = null;
            }
        }
    }

    void addListener(@Nullable VoxFlowJobQueue.Listener listener) {
        if (listener != null) listeners.addIfAbsent(listener);
    }

    void removeListener(@Nullable VoxFlowJobQueue.Listener listener) {
        if (listener != null) listeners.remove(listener);
    }

    boolean hasRunningJob() {
        return runningRequest != null;
    }

    boolean hasRunningOrPendingJobs() {
        synchronized (stateLock) {
            return runningRequest != null || !pendingQueue.isEmpty();
        }
    }

    boolean isIdleAtGeneration(long expectedGeneration) {
        synchronized (stateLock) {
            return !pumping
                    && runningRequest == null
                    && pendingQueue.isEmpty()
                    && pumpGeneration == expectedGeneration;
        }
    }

    @Nullable
    VoxFlowJobQueue.JobSnapshot getSnapshotForEntry(long entryId) {
        flushUnpersistedCancellations();
        VoxFlowJobQueue.JobSnapshot live = latestByEntry.get(entryId);
        if (live != null) return live;
        return readPersistedSnapshotSynchronized(entryId);
    }

    @Nullable
    VoxFlowJobQueue.JobSnapshot readPersistedSnapshotSynchronized(long entryId) {
        synchronized (cancelPersistLock) {
            JournalStore.BackgroundJob persisted = store.getLatestTranscribeJob(entryId);
            if (persisted == null) return null;
            boolean pendingCancel = unpersistedCancellations.contains(persisted.jobId);
            String status = pendingCancel ? JournalStore.BackgroundJob.STATUS_CANCELLED : persisted.status;
            boolean cancelled = JournalStore.BackgroundJob.STATUS_CANCELLED.equals(status);
            return new VoxFlowJobQueue.JobSnapshot(
                    persisted.jobId,
                    persisted.entryId,
                    status,
                    cancelled ? 0 : persisted.progressDone,
                    cancelled ? 0 : persisted.progressTotal,
                    "",
                    cancelled ? "" : persisted.errorMessage);
        }
    }

    List<VoxFlowJobQueue.JobSnapshot> listActiveSnapshots() {
        synchronized (stateLock) {
            List<VoxFlowJobQueue.JobSnapshot> out = new ArrayList<>();
            if (runningRequest != null) {
                VoxFlowJobQueue.JobSnapshot s = latestByEntry.get(runningRequest.entryId);
                if (isActiveSnapshotForRequest(runningRequest, s)) {
                    out.add(s);
                }
            }
            for (QueuedRequest q : pendingQueue) {
                VoxFlowJobQueue.JobSnapshot s = latestByEntry.get(q.entryId);
                if (isActiveSnapshotForRequest(q, s)) {
                    out.add(s);
                }
            }
            return out;
        }
    }

    void clearFinishedEntrySnapshot(long entryId) {
        synchronized (stateLock) {
            VoxFlowJobQueue.JobSnapshot snap = latestByEntry.get(entryId);
            if (snap != null && !snap.isActive() && !unpersistedCancellations.contains(snap.jobId)) {
                latestByEntry.remove(entryId);
            }
        }
    }

    String enqueueTranscription(long entryId,
                                DialogueSettings.InstalledModel model,
                                String languageTag) {
        flushUnpersistedCancellations();
        // Cancel any previous active job for this same entry so two jobs never race.
        cancelJobsForEntry(entryId);

        String jobId = "asr-" + UUID.randomUUID().toString();
        boolean diarize = env.shouldDiarize();
        int hint = env.speakerCountHint();
        EntryInfo snapshotEntry;
        try {
            snapshotEntry = store.getEntry(entryId);
        } catch (SQLiteException e) {
            synchronized (stateLock) {
                currentJobIdByEntry.put(entryId, jobId);
            }
            publish(new VoxFlowJobQueue.JobSnapshot(
                    jobId, entryId, JournalStore.BackgroundJob.STATUS_FAILED,
                    0, 0, "", env.errorSqliteFailed()));
            return jobId;
        }
        int expectedRevision = snapshotEntry == null ? 0 : snapshotEntry.revision;
        QueuedRequest req = new QueuedRequest(
                jobId, entryId, expectedRevision, model, languageTag, diarize, hint);

        long now = env.nowMs();
        boolean persisted = store.upsertJob(new JournalStore.BackgroundJob(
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
            synchronized (stateLock) {
                currentJobIdByEntry.put(entryId, jobId);
            }
            publish(new VoxFlowJobQueue.JobSnapshot(
                    jobId, entryId, JournalStore.BackgroundJob.STATUS_FAILED,
                    0, 0, "", env.errorSqliteFailed()));
            return jobId;
        }

        synchronized (stateLock) {
            currentJobIdByEntry.put(entryId, jobId);
            requestsById.put(jobId, req);
            pendingQueue.addLast(req);
            pumpGeneration++;
        }
        publish(new VoxFlowJobQueue.JobSnapshot(
                jobId, entryId, JournalStore.BackgroundJob.STATUS_QUEUED, 0, 0, "", ""));
        if (serviceStarter != null) {
            serviceStarter.ensureStarted();
        }
        return jobId;
    }

    boolean cancelJob(@Nullable String jobId) {
        if (jobId == null || jobId.isEmpty()) return false;
        QueuedRequest target;
        JobHandle handleToCancel;
        synchronized (stateLock) {
            target = requestsById.get(jobId);
            if (target == null || !tryTransitionCancelLocked(target)) {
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
        synchronized (cancelPersistLock) {
            unpersistedCancellations.add(jobId);
        }
        publishTerminal(target, new VoxFlowJobQueue.JobSnapshot(
                jobId, target.entryId, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", ""));
        persistCancellationSynchronized(target, jobId);
        return true;
    }

    void cancelJobsForEntry(long entryId) {
        if (entryId <= 0) return;
        List<String> toCancel = new ArrayList<>();
        synchronized (stateLock) {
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
            cancelJob(id);
        }
    }

    void kickPump() {
        synchronized (stateLock) {
            if (pumping) return;
            pumping = true;
        }
        pumpExecutor.execute(this::runPumpLoop);
    }

    private void runPumpLoop() {
        try {
            while (true) {
                QueuedRequest req = pollNextRequest();
                if (req == null) break;
                try {
                    flushUnpersistedCancellations();
                    runSingleJob(req);
                } catch (Throwable t) {
                    logError("Unhandled error while running transcription job " + req.jobId, t);
                    try {
                        finalizeFallbackTerminalState(req, env.errorTranscribeFailed());
                    } catch (Throwable ignored) {
                    }
                } finally {
                    finishRunningRequest(req);
                    try {
                        flushUnpersistedCancellations();
                    } catch (Throwable ignored) {
                    }
                }
                // Clear interrupt flag and break so finally schedules a fresh pump
                // task instead of carrying the interrupt onto the next queued job.
                if (Thread.interrupted()) {
                    break;
                }
            }
        } finally {
            boolean hasMore;
            long idleGen;
            NotificationSink sink;
            synchronized (stateLock) {
                pumping = false;
                hasMore = !pendingQueue.isEmpty();
                idleGen = pumpGeneration;
                sink = notificationSink;
            }
            if (hasMore) {
                kickPump();
            } else if (sink != null) {
                sink.onPumpIdle(idleGen);
            }
        }
    }

    private void runSingleJob(QueuedRequest req) {
        EntryInfo entry = store.getEntry(req.entryId);
        if (entry == null || entry.deleted) {
            terminateAsCancelled(req);
            return;
        }
        File audioFile = entry.audioFile;
        if (audioFile == null || !audioFile.exists() || audioFile.length() == 0L) {
            terminateAsFailed(req, env.errorNoAudio());
            return;
        }

        // Wait cleanly if interactive keyboard/dialogue dictation currently holds the engine.
        while (env.isInteractiveDictationActive() && !req.cancelled) {
            try {
                env.sleepMs(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (req.cancelled) {
            terminateAsCancelled(req);
            return;
        }

        NotificationSink startSink = notificationSink;
        if (startSink != null) {
            startSink.onJobStarting(req.jobId, req.entryId);
        }

        JobHandle handle = asrRunner.start(
                audioFile,
                req.model,
                req.languageTag,
                req.enableDiarization,
                req.speakerCountHint,
                new AudioTranscriber.Callback() {
                    @Override
                    public void onDiarizing() {
                        try {
                            if (!updateNonTerminalProgress(
                                    req, JournalStore.BackgroundJob.STATUS_DIARIZING, 0, 0, "")) {
                                return;
                            }
                            NotificationSink sink = notificationSink;
                            if (sink != null) sink.onJobDiarizing(req.jobId, req.entryId);
                        } catch (Throwable t) {
                            logWarn("onDiarizing callback failed", t);
                        }
                    }

                    @Override
                    public void onProgress(int doneChunks, int totalChunks, String partialTranscript) {
                        try {
                            if (!updateNonTerminalProgress(
                                    req, JournalStore.BackgroundJob.STATUS_RUNNING,
                                    doneChunks, totalChunks, partialTranscript)) {
                                return;
                            }
                            NotificationSink sink = notificationSink;
                            if (sink != null) {
                                sink.onJobProgress(req.jobId, req.entryId, doneChunks, totalChunks);
                            }
                        } catch (Throwable t) {
                            logWarn("onProgress callback failed", t);
                        }
                    }

                    @Override
                    public void onCompleted(String transcript, String modelName, String speakersJson) {
                        if (!tryBeginCommit(req)) {
                            try {
                                ensureTerminalPersisted(req, JournalStore.BackgroundJob.STATUS_CANCELLED, "");
                            } catch (Throwable t) {
                                logError("Failed to persist cancellation after skipped commit", t);
                            }
                            return;
                        }
                        JournalStore.TranscriptionApplyResult res;
                        try {
                            res = store.applyTranscriptionAndCompleteJobIfRevisionMatches(
                                    req.entryId, req.expectedRevision,
                                    transcript, modelName, speakersJson, req.jobId);
                        } catch (Throwable t) {
                            logError("onCompleted commit failed", t);
                            if (finishCommitState(req, RequestLifecycle.FAILED)) {
                                try {
                                    updateTerminalProgress(req, JournalStore.BackgroundJob.STATUS_FAILED,
                                            env.errorTranscribeFailed());
                                } catch (Throwable ignored) {
                                }
                            }
                            return;
                        }
                        if (res == JournalStore.TranscriptionApplyResult.APPLIED) {
                            if (finishCommitState(req, RequestLifecycle.COMPLETED)) {
                                req.terminalPersisted = true;
                                try {
                                    publishTerminal(req, new VoxFlowJobQueue.JobSnapshot(
                                            req.jobId, req.entryId,
                                            JournalStore.BackgroundJob.STATUS_COMPLETED,
                                            1, 1, transcript, ""));
                                } catch (Throwable t) {
                                    logError("Failed to deliver COMPLETED snapshot for job " + req.jobId, t);
                                }
                            }
                        } else if (res == JournalStore.TranscriptionApplyResult.MISSING_OR_DELETED) {
                            if (finishCommitState(req, RequestLifecycle.CANCELLED)) {
                                try {
                                    updateTerminalProgress(req, JournalStore.BackgroundJob.STATUS_CANCELLED, "");
                                } catch (Throwable t) {
                                    logError("Failed to finalize MISSING_OR_DELETED for job " + req.jobId, t);
                                }
                            }
                        } else {
                            String errMsg = (res == JournalStore.TranscriptionApplyResult.REVISION_CONFLICT)
                                    ? env.errorRevisionConflict()
                                    : env.errorSqliteFailed();
                            if (finishCommitState(req, RequestLifecycle.FAILED)) {
                                try {
                                    updateTerminalProgress(req, JournalStore.BackgroundJob.STATUS_FAILED, errMsg);
                                } catch (Throwable t) {
                                    logError("Failed to finalize commit failure for job " + req.jobId, t);
                                }
                            }
                        }
                    }

                    @Override
                    public void onCancelled() {
                        try {
                            terminateAsCancelled(req);
                        } catch (Throwable t) {
                            logError("onCancelled callback failed", t);
                        }
                    }

                    @Override
                    public void onError(String message) {
                        try {
                            String err = message == null ? env.errorTranscribeFailed() : message;
                            terminateAsFailed(req, err);
                        } catch (Throwable t) {
                            logError("onError callback failed", t);
                        }
                    }
                });

        attachActiveHandle(req, handle);
        boolean interrupted = false;
        try {
            // Wait unconditionally until worker finishes so late callbacks can
            // never collide with fallback status or the next queued job.
            while (true) {
                try {
                    handle.awaitWorkerDone();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                    handle.cancel();
                }
            }
        } finally {
            detachActiveHandle(req, handle);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        if (!req.terminalPersisted) {
            finalizeFallbackTerminalState(req, env.errorTranscribeFailed());
        }
    }

    private void terminateAsCancelled(QueuedRequest req) {
        if (tryTransitionCancel(req)) {
            updateTerminalProgress(req, JournalStore.BackgroundJob.STATUS_CANCELLED, "");
        } else {
            RequestLifecycle state = getLifecycle(req);
            if (state == RequestLifecycle.CANCELLED) {
                ensureTerminalPersisted(req, JournalStore.BackgroundJob.STATUS_CANCELLED, "");
            }
        }
    }

    private void terminateAsFailed(QueuedRequest req, String errorMessage) {
        if (tryTransitionError(req)) {
            updateTerminalProgress(req, JournalStore.BackgroundJob.STATUS_FAILED, errorMessage);
        } else {
            RequestLifecycle state = getLifecycle(req);
            if (state == RequestLifecycle.CANCELLED) {
                ensureTerminalPersisted(req, JournalStore.BackgroundJob.STATUS_CANCELLED, "");
            }
        }
    }

    private void finalizeFallbackTerminalState(QueuedRequest req, String fallbackError) {
        if (tryTransitionError(req)) {
            if (!updateTerminalProgress(req, JournalStore.BackgroundJob.STATUS_FAILED, fallbackError)) {
                logWarn("Could not persist fallback FAILED status for job " + req.jobId, null);
            }
        } else {
            // Determine authoritative status AFTER the synchronized transition check
            // so a concurrent cancelJob() can never be overwritten with FAILED.
            RequestLifecycle state = getLifecycle(req);
            if (state == RequestLifecycle.CANCELLED) {
                if (!ensureTerminalPersisted(req, JournalStore.BackgroundJob.STATUS_CANCELLED, "")) {
                    logWarn("Could not persist fallback CANCELLED status for job " + req.jobId, null);
                }
            } else if (state == RequestLifecycle.FAILED) {
                String effectiveError = req.lastFailureError != null ? req.lastFailureError : fallbackError;
                if (!ensureTerminalPersisted(req, JournalStore.BackgroundJob.STATUS_FAILED, effectiveError)) {
                    logWarn("Could not persist fallback FAILED status for job " + req.jobId, null);
                }
                if (!req.terminalPublished) {
                    publishTerminal(req, new VoxFlowJobQueue.JobSnapshot(
                            req.jobId, req.entryId, JournalStore.BackgroundJob.STATUS_FAILED,
                            0, 0, "", effectiveError));
                }
            }
        }
    }

    private boolean tryBeginCommit(QueuedRequest req) {
        synchronized (stateLock) {
            if (req.cancelled || req.lifecycle != RequestLifecycle.ACTIVE) {
                return false;
            }
            req.lifecycle = RequestLifecycle.COMMITTING;
            return true;
        }
    }

    private boolean tryTransitionCancel(QueuedRequest req) {
        synchronized (stateLock) {
            return tryTransitionCancelLocked(req);
        }
    }

    private boolean tryTransitionCancelLocked(QueuedRequest req) {
        if (req.lifecycle != RequestLifecycle.ACTIVE) {
            return false;
        }
        req.lifecycle = RequestLifecycle.CANCELLED;
        req.cancelled = true;
        return true;
    }

    private boolean tryTransitionError(QueuedRequest req) {
        synchronized (stateLock) {
            if (req.cancelled || req.lifecycle != RequestLifecycle.ACTIVE) {
                return false;
            }
            req.lifecycle = RequestLifecycle.FAILED;
            return true;
        }
    }

    private boolean finishCommitState(QueuedRequest req, RequestLifecycle finalState) {
        synchronized (stateLock) {
            if (req.lifecycle == RequestLifecycle.COMMITTING) {
                req.lifecycle = finalState;
                return true;
            }
            return false;
        }
    }

    private RequestLifecycle getLifecycle(QueuedRequest req) {
        synchronized (stateLock) {
            return req.lifecycle;
        }
    }

    private boolean canEmitProgressLocked(QueuedRequest req) {
        return !req.cancelled && req.lifecycle == RequestLifecycle.ACTIVE;
    }

    private void attachActiveHandle(QueuedRequest req, @Nullable JobHandle handle) {
        if (handle == null) return;
        boolean alreadyCancelled;
        synchronized (stateLock) {
            alreadyCancelled = req.cancelled || req.lifecycle != RequestLifecycle.ACTIVE;
            if (!alreadyCancelled) {
                req.activeHandle = handle;
            }
        }
        if (alreadyCancelled) {
            handle.cancel();
        }
    }

    private void detachActiveHandle(QueuedRequest req, @Nullable JobHandle handle) {
        synchronized (stateLock) {
            if (req.activeHandle == handle) {
                req.activeHandle = null;
            }
        }
    }

    @Nullable
    private QueuedRequest pollNextRequest() {
        synchronized (stateLock) {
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
    }

    private void finishRunningRequest(QueuedRequest req) {
        synchronized (stateLock) {
            requestsById.remove(req.jobId);
            if (runningRequest == req) {
                runningRequest = null;
            }
        }
    }

    private boolean updateNonTerminalProgress(QueuedRequest req, String status,
                                              int done, int total, String partial) {
        synchronized (stateLock) {
            if (!canEmitProgressLocked(req)) {
                return false;
            }
        }
        boolean persisted = store.updateActiveJobProgress(req.jobId, status, done, total);
        VoxFlowJobQueue.JobSnapshot snap = new VoxFlowJobQueue.JobSnapshot(
                req.jobId, req.entryId, status, done, total, partial, "");
        synchronized (stateLock) {
            if (!canEmitProgressLocked(req)) {
                return false;
            }
            if (!acceptSnapshotLocked(snap)) {
                return false;
            }
            enqueueDeliveryLocked(snap);
        }
        return persisted;
    }

    private boolean updateTerminalProgress(QueuedRequest req, String status, String error) {
        boolean persisted;
        if (JournalStore.BackgroundJob.STATUS_CANCELLED.equals(status)) {
            persisted = ensureTerminalPersisted(req, status, "");
        } else {
            if (JournalStore.BackgroundJob.STATUS_FAILED.equals(status)) {
                req.lastFailureError = error;
            }
            persisted = persistJobStateWithRetry(req.jobId, status, 0, 0, error, true);
            if (persisted) {
                req.terminalPersisted = true;
            }
        }
        publishTerminal(req, new VoxFlowJobQueue.JobSnapshot(
                req.jobId, req.entryId, status, 0, 0, "", error));
        return persisted;
    }

    private boolean ensureTerminalPersisted(QueuedRequest req, String status, String error) {
        if (req.terminalPersisted) return true;
        if (JournalStore.BackgroundJob.STATUS_CANCELLED.equals(status)) {
            return persistCancellationSynchronized(req, req.jobId);
        }
        boolean persisted = persistJobStateWithRetry(req.jobId, status, 0, 0, error, true);
        if (persisted) {
            req.terminalPersisted = true;
        }
        return persisted;
    }

    private boolean persistCancellationSynchronized(@Nullable QueuedRequest req, String jobId) {
        synchronized (cancelPersistLock) {
            if (req != null && req.terminalPersisted) {
                unpersistedCancellations.remove(jobId);
                return true;
            }
            unpersistedCancellations.add(jobId);
            boolean persisted = persistJobStateWithRetry(
                    jobId, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", true);
            if (persisted) {
                if (req != null) req.terminalPersisted = true;
                unpersistedCancellations.remove(jobId);
            }
            return persisted;
        }
    }

    void flushUnpersistedCancellations() {
        if (unpersistedCancellations.isEmpty()) return;
        synchronized (cancelPersistLock) {
            if (unpersistedCancellations.isEmpty()) return;
            for (String jobId : new ArrayList<>(unpersistedCancellations)) {
                if (store.updateJobState(jobId, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "")) {
                    unpersistedCancellations.remove(jobId);
                }
            }
        }
    }

    private boolean persistJobStateWithRetry(String jobId, String status,
                                             int done, int total, String error,
                                             boolean retryOnFailure) {
        if (store.updateJobState(jobId, status, done, total, error)) {
            return true;
        }
        if (!retryOnFailure) {
            return false;
        }
        try {
            env.sleepMs(50L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return store.updateJobState(jobId, status, done, total, error);
    }

    private static boolean isActiveSnapshotForRequest(@Nullable QueuedRequest req,
                                                      @Nullable VoxFlowJobQueue.JobSnapshot snap) {
        return req != null
                && !req.cancelled
                && req.lifecycle == RequestLifecycle.ACTIVE
                && snap != null
                && req.jobId.equals(snap.jobId)
                && snap.isActive();
    }

    /** Monotonic snapshot guard: never lets an active snapshot supersede a terminal one for the same job. */
    static boolean shouldAcceptSnapshot(@Nullable String activeJobId,
                                        @Nullable VoxFlowJobQueue.JobSnapshot previous,
                                        @Nullable VoxFlowJobQueue.JobSnapshot next) {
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

    private boolean acceptSnapshotLocked(VoxFlowJobQueue.JobSnapshot snapshot) {
        String activeId = currentJobIdByEntry.get(snapshot.entryId);
        VoxFlowJobQueue.JobSnapshot prev = latestByEntry.get(snapshot.entryId);
        if (!shouldAcceptSnapshot(activeId, prev, snapshot)) {
            return false;
        }
        latestByEntry.put(snapshot.entryId, snapshot);
        return true;
    }

    private void enqueueDeliveryLocked(VoxFlowJobQueue.JobSnapshot snapshot) {
        deliveryExecutor.execute(() -> {
            for (VoxFlowJobQueue.Listener l : listeners) {
                l.onJobUpdated(snapshot);
            }
        });
    }

    private void publish(VoxFlowJobQueue.JobSnapshot snapshot) {
        synchronized (stateLock) {
            if (!acceptSnapshotLocked(snapshot)) {
                return;
            }
            enqueueDeliveryLocked(snapshot);
        }
    }

    private void publishTerminal(QueuedRequest req, VoxFlowJobQueue.JobSnapshot snapshot) {
        synchronized (stateLock) {
            if (req.terminalPublished) {
                return;
            }
            req.terminalPublished = true;
            if (!acceptSnapshotLocked(snapshot)) {
                return;
            }
            enqueueDeliveryLocked(snapshot);
        }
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

    private static void logWarn(String message, @Nullable Throwable error) {
        try {
            if (error != null) {
                Log.w(TAG, message, error);
            } else {
                Log.w(TAG, message);
            }
        } catch (RuntimeException ignored) {
            // Pure-JVM unit tests use unmocked android.util.Log stubs.
        }
    }

    private static void logError(String message, @Nullable Throwable error) {
        try {
            if (error != null) {
                Log.e(TAG, message, error);
            } else {
                Log.e(TAG, message);
            }
        } catch (RuntimeException ignored) {
            // Pure-JVM unit tests use unmocked android.util.Log stubs.
        }
    }
}
