package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.annotation.Nullable;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Direct-seam JVM tests for the deep {@link TranscriptionEngine} module.
 *
 * <p>Exercises the real queue, sequential pump loop, interactive-dictation
 * yield, commit-vs-cancel arbitration, unpersisted cancellation pinning, and
 * interrupt isolation through narrow fake adapters without mocking internals.
 */
public class TranscriptionEngineTest {

    private static final DialogueSettings.InstalledModel TEST_MODEL =
            new DialogueSettings.InstalledModel("gigaam", "GigaAM", "gigaam.bin", false, "ru");

    private File tempDir;
    private File validAudio;
    private File emptyAudio;
    private ExecutorService pumpPool;

    @Before
    public void setUp() throws IOException {
        tempDir = new File(System.getProperty("java.io.tmpdir"),
                "voxflow-transcribe-eng-test-" + System.nanoTime());
        assertTrue(tempDir.mkdirs());
        validAudio = new File(tempDir, "sample.wav");
        try (FileOutputStream fos = new FileOutputStream(validAudio)) {
            fos.write("RIFF-synthetic-audio".getBytes(StandardCharsets.UTF_8));
        }
        emptyAudio = new File(tempDir, "empty.wav");
        assertTrue(emptyAudio.createNewFile());
        pumpPool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-job-pump");
            t.setDaemon(true);
            return t;
        });
    }

    @After
    public void tearDown() {
        pumpPool.shutdownNow();
        if (validAudio != null) validAudio.delete();
        if (emptyAudio != null) emptyAudio.delete();
        if (tempDir != null) tempDir.delete();
    }

    private static final class FakeJobStore implements TranscriptionEngine.JobStore {
        final Map<Long, TranscriptionEngine.EntryInfo> entries = new ConcurrentHashMap<>();
        final Map<String, JournalStore.BackgroundJob> jobsById = new ConcurrentHashMap<>();
        final Map<Long, String> latestJobIdByEntry = new ConcurrentHashMap<>();
        final Map<Long, String> appliedTranscripts = new ConcurrentHashMap<>();
        final AtomicInteger applyCalls = new AtomicInteger();
        final AtomicInteger updateStateCalls = new AtomicInteger();

        volatile boolean upsertSucceeds = true;
        volatile boolean updateStateSucceeds = true;
        volatile int failNextCancelWrites = 0;
        volatile JournalStore.TranscriptionApplyResult nextApplyResult =
                JournalStore.TranscriptionApplyResult.APPLIED;
        @Nullable volatile Runnable onBeforeApply;
        @Nullable volatile RuntimeException throwOnApply;

        void putEntry(long id, int revision, boolean deleted, @Nullable File audio) {
            entries.put(id, new TranscriptionEngine.EntryInfo(id, revision, deleted, audio));
        }

        @Override
        @Nullable
        public TranscriptionEngine.EntryInfo getEntry(long entryId) {
            return entries.get(entryId);
        }

        @Override
        public boolean upsertJob(JournalStore.BackgroundJob job) {
            if (!upsertSucceeds) return false;
            jobsById.put(job.jobId, job);
            latestJobIdByEntry.put(job.entryId, job.jobId);
            return true;
        }

        @Override
        public boolean updateJobState(String jobId, String status, int done, int total, String error) {
            updateStateCalls.incrementAndGet();
            if (!updateStateSucceeds) return false;
            if (JournalStore.BackgroundJob.STATUS_CANCELLED.equals(status)) {
                synchronized (this) {
                    if (failNextCancelWrites > 0) {
                        failNextCancelWrites--;
                        return false;
                    }
                }
            }
            JournalStore.BackgroundJob prev = jobsById.get(jobId);
            if (prev == null) return false;
            jobsById.put(jobId, new JournalStore.BackgroundJob(
                    prev.jobId, prev.kind, prev.entryId, prev.draftUuid, prev.baseRevision,
                    prev.recipientKey, status, done, total, error == null ? "" : error,
                    prev.payloadJson, prev.createdAt, prev.updatedAt + 1));
            return true;
        }

        @Override
        public boolean updateActiveJobProgress(String jobId, String status, int done, int total) {
            JournalStore.BackgroundJob prev = jobsById.get(jobId);
            if (prev == null) return false;
            if (!JournalStore.BackgroundJob.STATUS_QUEUED.equals(prev.status)
                    && !JournalStore.BackgroundJob.STATUS_DIARIZING.equals(prev.status)
                    && !JournalStore.BackgroundJob.STATUS_RUNNING.equals(prev.status)) {
                return false;
            }
            return updateJobState(jobId, status, done, total, "");
        }

        @Override
        @Nullable
        public JournalStore.BackgroundJob getLatestTranscribeJob(long entryId) {
            String jobId = latestJobIdByEntry.get(entryId);
            return jobId == null ? null : jobsById.get(jobId);
        }

        @Override
        public JournalStore.TranscriptionApplyResult applyTranscriptionAndCompleteJobIfRevisionMatches(
                long entryId, int expectedRevision, String transcript,
                String modelName, String speakersJson, String jobId) {
            applyCalls.incrementAndGet();
            Runnable hook = onBeforeApply;
            if (hook != null) hook.run();
            RuntimeException err = throwOnApply;
            if (err != null) throw err;
            JournalStore.TranscriptionApplyResult res = nextApplyResult;
            if (res == JournalStore.TranscriptionApplyResult.APPLIED) {
                appliedTranscripts.put(entryId, transcript);
                updateJobState(jobId, JournalStore.BackgroundJob.STATUS_COMPLETED, 1, 1, "");
            }
            return res;
        }
    }

    private static final class FakeEnvironment implements TranscriptionEngine.Environment {
        volatile boolean diarize = false;
        volatile int speakerHint = 0;
        volatile boolean interactiveDictation = false;
        final AtomicInteger sleepCalls = new AtomicInteger();
        final AtomicLong clockMs = new AtomicLong(1000L);
        @Nullable volatile Runnable onSleep;

        @Override public boolean shouldDiarize() { return diarize; }
        @Override public int speakerCountHint() { return speakerHint; }
        @Override public boolean isInteractiveDictationActive() { return interactiveDictation; }
        @Override
        public void sleepMs(long ms) throws InterruptedException {
            sleepCalls.incrementAndGet();
            Runnable hook = onSleep;
            if (hook != null) hook.run();
        }
        @Override public long nowMs() { return clockMs.getAndAdd(10L); }
        @Override public String errorSqliteFailed() { return "sqlite_failed"; }
        @Override public String errorNoAudio() { return "no_audio"; }
        @Override public String errorTranscribeFailed() { return "transcribe_failed"; }
        @Override public String errorRevisionConflict() { return "revision_conflict"; }
    }

    private static final class RecordingSink implements TranscriptionEngine.NotificationSink {
        final List<String> events = new CopyOnWriteArrayList<>();
        final AtomicLong lastIdleGeneration = new AtomicLong(-1L);
        volatile CountDownLatch idleLatch = new CountDownLatch(1);

        @Override
        public void onJobStarting(String jobId, long entryId) {
            events.add("start:" + entryId);
        }

        @Override
        public void onJobDiarizing(String jobId, long entryId) {
            events.add("diarize:" + entryId);
        }

        @Override
        public void onJobProgress(String jobId, long entryId, int done, int total) {
            events.add("progress:" + entryId + ":" + done + "/" + total);
        }

        @Override
        public void onPumpIdle(long idleGeneration) {
            events.add("idle:" + idleGeneration);
            lastIdleGeneration.set(idleGeneration);
            idleLatch.countDown();
        }
    }

    private static final Executor DIRECT_EXECUTOR = Runnable::run;

    @Test
    public void sequentialJobsRunInOrderAndReportProgressAndIdle() throws Exception {
        FakeJobStore store = new FakeJobStore();
        store.putEntry(10L, 1, false, validAudio);
        store.putEntry(20L, 2, false, validAudio);
        FakeEnvironment env = new FakeEnvironment();
        env.diarize = true;
        RecordingSink sink = new RecordingSink();
        AtomicInteger startRequests = new AtomicInteger();
        AtomicInteger activeWorkers = new AtomicInteger();
        AtomicInteger maxConcurrentWorkers = new AtomicInteger();

        TranscriptionEngine.AsrRunner runner = (audio, model, lang, diarize, hint, cb) -> {
            int cur = activeWorkers.incrementAndGet();
            maxConcurrentWorkers.accumulateAndGet(cur, Math::max);
            return new TranscriptionEngine.JobHandle() {
                @Override public void cancel() {}
                @Override
                public void awaitWorkerDone() {
                    try {
                        cb.onDiarizing();
                        cb.onProgress(1, 2, "part");
                        cb.onCompleted("text-" + audio.getName(), model.name, "[]");
                    } finally {
                        activeWorkers.decrementAndGet();
                    }
                }
            };
        };

        TranscriptionEngine engine = new TranscriptionEngine(
                store, runner, env, startRequests::incrementAndGet, sink,
                pumpPool, DIRECT_EXECUTOR);
        List<String> listenerStatuses = new CopyOnWriteArrayList<>();
        engine.addListener(s -> listenerStatuses.add(s.entryId + ":" + s.status));

        String j1 = engine.enqueueTranscription(10L, TEST_MODEL, "ru");
        String j2 = engine.enqueueTranscription(20L, TEST_MODEL, "ru");
        assertEquals(2, startRequests.get());
        assertEquals(2, engine.listActiveSnapshots().size());

        engine.kickPump();
        assertTrue("Pump must finish and signal idle", sink.idleLatch.await(3, TimeUnit.SECONDS));

        assertEquals(1, maxConcurrentWorkers.get());
        assertFalse(engine.hasRunningOrPendingJobs());
        assertTrue(engine.isIdleAtGeneration(sink.lastIdleGeneration.get()));
        assertEquals("text-sample.wav", store.appliedTranscripts.get(10L));
        assertEquals("text-sample.wav", store.appliedTranscripts.get(20L));
        assertEquals(JournalStore.BackgroundJob.STATUS_COMPLETED, store.jobsById.get(j1).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_COMPLETED, store.jobsById.get(j2).status);
        assertTrue(sink.events.contains("start:10"));
        assertTrue(sink.events.contains("diarize:10"));
        assertTrue(sink.events.contains("progress:10:1/2"));
        assertTrue(sink.events.contains("start:20"));
        assertEquals(
                java.util.Arrays.asList(
                        "10:queued", "20:queued",
                        "10:diarizing", "10:running", "10:completed",
                        "20:diarizing", "20:running", "20:completed"),
                listenerStatuses);
    }

    @Test
    public void interactiveDictationYieldsUntilClearedAndThenTranscribes() throws Exception {
        FakeJobStore store = new FakeJobStore();
        store.putEntry(1L, 1, false, validAudio);
        FakeEnvironment env = new FakeEnvironment();
        env.interactiveDictation = true;
        AtomicInteger runnerStarts = new AtomicInteger();
        env.onSleep = () -> {
            assertEquals("ASR must not start while interactive dictation is active",
                    0, runnerStarts.get());
            if (env.sleepCalls.get() >= 2) {
                env.interactiveDictation = false;
            }
        };
        RecordingSink sink = new RecordingSink();

        TranscriptionEngine.AsrRunner runner = (audio, model, lang, diarize, hint, cb) -> {
            runnerStarts.incrementAndGet();
            return new TranscriptionEngine.JobHandle() {
                @Override public void cancel() {}
                @Override public void awaitWorkerDone() {
                    cb.onCompleted("after-yield", model.name, "");
                }
            };
        };

        TranscriptionEngine engine = new TranscriptionEngine(
                store, runner, env, null, sink, pumpPool, DIRECT_EXECUTOR);
        engine.enqueueTranscription(1L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(sink.idleLatch.await(3, TimeUnit.SECONDS));

        assertEquals(2, env.sleepCalls.get());
        assertEquals(1, runnerStarts.get());
        assertEquals("after-yield", store.appliedTranscripts.get(1L));
    }

    @Test
    public void cancelDuringInteractiveDictationYieldNeverStartsAsr() throws Exception {
        FakeJobStore store = new FakeJobStore();
        store.putEntry(1L, 1, false, validAudio);
        FakeEnvironment env = new FakeEnvironment();
        env.interactiveDictation = true;
        CountDownLatch inYield = new CountDownLatch(1);
        CountDownLatch cancelledLatch = new CountDownLatch(1);
        env.onSleep = () -> {
            inYield.countDown();
            try {
                cancelledLatch.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        AtomicInteger runnerStarts = new AtomicInteger();
        RecordingSink sink = new RecordingSink();

        TranscriptionEngine engine = new TranscriptionEngine(
                store,
                (audio, model, lang, diarize, hint, cb) -> {
                    runnerStarts.incrementAndGet();
                    return new TranscriptionEngine.JobHandle() {
                        @Override public void cancel() {}
                        @Override public void awaitWorkerDone() {}
                    };
                },
                env, null, sink, pumpPool, DIRECT_EXECUTOR);

        String jobId = engine.enqueueTranscription(1L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(inYield.await(2, TimeUnit.SECONDS));
        assertTrue(engine.cancelJob(jobId));
        cancelledLatch.countDown();

        assertTrue(sink.idleLatch.await(3, TimeUnit.SECONDS));
        assertEquals(0, runnerStarts.get());
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, store.jobsById.get(jobId).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED,
                engine.getSnapshotForEntry(1L).status);
        assertTrue(engine.listActiveSnapshots().isEmpty());
    }

    @Test
    public void cancelBeforeCommitBlocksTranscriptWriteAndRejectsLateProgressAndErrors() throws Exception {
        FakeJobStore store = new FakeJobStore();
        store.putEntry(7L, 3, false, validAudio);
        FakeEnvironment env = new FakeEnvironment();
        RecordingSink sink = new RecordingSink();

        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch allowWorkerFinish = new CountDownLatch(1);
        AtomicBoolean handleCancelled = new AtomicBoolean(false);

        TranscriptionEngine.AsrRunner runner = (audio, model, lang, diarize, hint, cb) ->
                new TranscriptionEngine.JobHandle() {
                    @Override public void cancel() { handleCancelled.set(true); }
                    @Override
                    public void awaitWorkerDone() throws InterruptedException {
                        cb.onProgress(1, 4, "chunk-1");
                        workerStarted.countDown();
                        assertTrue(allowWorkerFinish.await(3, TimeUnit.SECONDS));
                        // Late worker callbacks arriving AFTER cancelJob()
                        cb.onProgress(2, 4, "stale-chunk-2");
                        cb.onCompleted("must-not-be-written", model.name, "");
                        cb.onError("must-not-overwrite-cancel");
                    }
                };

        TranscriptionEngine engine = new TranscriptionEngine(
                store, runner, env, null, sink, pumpPool, DIRECT_EXECUTOR);
        List<String> delivered = new CopyOnWriteArrayList<>();
        engine.addListener(s -> delivered.add(s.status));

        String jobId = engine.enqueueTranscription(7L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(workerStarted.await(2, TimeUnit.SECONDS));
        assertEquals(1, engine.listActiveSnapshots().size());

        assertTrue(engine.cancelJob(jobId));
        assertTrue(handleCancelled.get());
        assertTrue("Cancelled running job must leave active list immediately",
                engine.listActiveSnapshots().isEmpty());
        assertFalse("Second cancel must return false", engine.cancelJob(jobId));

        allowWorkerFinish.countDown();
        assertTrue(sink.idleLatch.await(3, TimeUnit.SECONDS));

        assertEquals(0, store.applyCalls.get());
        assertNull(store.appliedTranscripts.get(7L));
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, store.jobsById.get(jobId).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED,
                engine.getSnapshotForEntry(7L).status);
        assertEquals(
                java.util.Arrays.asList("queued", "running", "cancelled"),
                delivered);
    }

    @Test
    public void cancelDuringCommitReturnsFalseAndLetsCommitComplete() throws Exception {
        FakeJobStore store = new FakeJobStore();
        store.putEntry(8L, 1, false, validAudio);
        CountDownLatch enteredCommit = new CountDownLatch(1);
        CountDownLatch releaseCommit = new CountDownLatch(1);
        store.onBeforeApply = () -> {
            enteredCommit.countDown();
            try {
                assertTrue(releaseCommit.await(3, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        FakeEnvironment env = new FakeEnvironment();
        RecordingSink sink = new RecordingSink();
        TranscriptionEngine engine = new TranscriptionEngine(
                store,
                (audio, model, lang, diarize, hint, cb) -> new TranscriptionEngine.JobHandle() {
                    @Override public void cancel() {}
                    @Override public void awaitWorkerDone() {
                        cb.onCompleted("committed-text", model.name, "");
                    }
                },
                env, null, sink, pumpPool, DIRECT_EXECUTOR);

        String jobId = engine.enqueueTranscription(8L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(enteredCommit.await(2, TimeUnit.SECONDS));

        assertFalse("Cancel during COMMITTING must be rejected", engine.cancelJob(jobId));
        releaseCommit.countDown();
        assertTrue(sink.idleLatch.await(3, TimeUnit.SECONDS));

        assertEquals("committed-text", store.appliedTranscripts.get(8L));
        assertEquals(JournalStore.BackgroundJob.STATUS_COMPLETED, store.jobsById.get(jobId).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_COMPLETED,
                engine.getSnapshotForEntry(8L).status);
    }

    @Test
    public void unpersistedCancellationPinsSnapshotAndRetryingFlushClearsItSafely() throws Exception {
        FakeJobStore store = new FakeJobStore();
        store.putEntry(99L, 1, false, validAudio);
        // Fail both initial attempt and retry during cancelJob()
        store.failNextCancelWrites = 2;
        FakeEnvironment env = new FakeEnvironment();

        TranscriptionEngine engine = new TranscriptionEngine(
                store,
                (audio, model, lang, diarize, hint, cb) -> new TranscriptionEngine.JobHandle() {
                    @Override public void cancel() {}
                    @Override public void awaitWorkerDone() {}
                },
                env, null, null, pumpPool, DIRECT_EXECUTOR);

        String jobId = engine.enqueueTranscription(99L, TEST_MODEL, "ru");
        assertTrue(engine.cancelJob(jobId));
        // Both cancel write attempts failed -> DB still says queued, snapshot is pinned.
        assertEquals(JournalStore.BackgroundJob.STATUS_QUEUED, store.jobsById.get(jobId).status);
        assertEquals(1, env.sleepCalls.get());

        // Attempting to clear finished snapshot while cancellation is unpersisted must keep it pinned.
        engine.clearFinishedEntrySnapshot(99L);
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED,
                engine.getSnapshotForEntry(99L).status);
        // Calling getSnapshotForEntry() above also ran flushUnpersistedCancellations(), which succeeded!
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, store.jobsById.get(jobId).status);

        // Now clearing the in-memory snapshot succeeds, and DB read still returns CANCELLED.
        engine.clearFinishedEntrySnapshot(99L);
        VoxFlowJobQueue.JobSnapshot fromDb = engine.getSnapshotForEntry(99L);
        assertNotNull(fromDb);
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, fromDb.status);
    }

    @Test
    public void deletedEntryCancelFailurePinsSnapshotAndSurvivesConcurrentClearAndFlush() throws Exception {
        FakeJobStore store = new FakeJobStore();
        store.putEntry(50L, 1, true, validAudio); // deleted entry -> terminateAsCancelled in pump
        store.failNextCancelWrites = 2; // fail both attempts inside updateTerminalProgress
        FakeEnvironment env = new FakeEnvironment();
        RecordingSink sink = new RecordingSink();

        TranscriptionEngine engine = new TranscriptionEngine(
                store,
                (audio, model, lang, diarize, hint, cb) -> new TranscriptionEngine.JobHandle() {
                    @Override public void cancel() {}
                    @Override public void awaitWorkerDone() {}
                },
                env, null, sink, pumpPool, DIRECT_EXECUTOR);

        String jobId = engine.enqueueTranscription(50L, TEST_MODEL, "ru");
        // Keep DB failing through pump's post-job flush too (2 in updateTerminalProgress + 1 in finally)
        store.failNextCancelWrites = 3;
        engine.kickPump();
        assertTrue(sink.idleLatch.await(3, TimeUnit.SECONDS));

        // DB still holds QUEUED, so snapshot MUST stay pinned against clearFinishedEntrySnapshot.
        assertEquals(JournalStore.BackgroundJob.STATUS_QUEUED, store.jobsById.get(jobId).status);
        engine.clearFinishedEntrySnapshot(50L);

        // Concurrent reader + clearer + flusher as DB recovers: reader must ALWAYS see CANCELLED.
        CountDownLatch startGate = new CountDownLatch(1);
        List<String> observedStatuses = new CopyOnWriteArrayList<>();
        Thread reader = new Thread(() -> {
            try {
                startGate.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            for (int i = 0; i < 20; i++) {
                VoxFlowJobQueue.JobSnapshot snap = engine.getSnapshotForEntry(50L);
                observedStatuses.add(snap == null ? "null" : snap.status);
            }
        });
        Thread clearer = new Thread(() -> {
            try {
                startGate.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            for (int i = 0; i < 20; i++) {
                engine.clearFinishedEntrySnapshot(50L);
            }
        });
        Thread flusher = new Thread(() -> {
            try {
                startGate.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            engine.flushUnpersistedCancellations();
        });

        reader.start();
        clearer.start();
        flusher.start();
        startGate.countDown();
        reader.join(3000L);
        clearer.join(3000L);
        flusher.join(3000L);

        assertEquals(20, observedStatuses.size());
        for (String status : observedStatuses) {
            assertEquals("Reader must never observe stale queued or null during concurrent flush/clear",
                    JournalStore.BackgroundJob.STATUS_CANCELLED, status);
        }
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, store.jobsById.get(jobId).status);
    }

    @Test
    public void deletedEntryMissingAudioRevisionConflictAndUpsertFailureProduceExpectedStates() throws Exception {
        FakeJobStore store = new FakeJobStore();
        FakeEnvironment env = new FakeEnvironment();
        AtomicInteger runnerCalls = new AtomicInteger();
        AtomicInteger serviceStarts = new AtomicInteger();

        // 1. upsertJob failure on enqueue
        store.putEntry(1L, 1, false, validAudio);
        store.upsertSucceeds = false;
        TranscriptionEngine engine = new TranscriptionEngine(
                store,
                (audio, model, lang, diarize, hint, cb) -> {
                    runnerCalls.incrementAndGet();
                    return new TranscriptionEngine.JobHandle() {
                        @Override public void cancel() {}
                        @Override public void awaitWorkerDone() {
                            cb.onCompleted("text", model.name, "");
                        }
                    };
                },
                env, serviceStarts::incrementAndGet, null, pumpPool, DIRECT_EXECUTOR);

        engine.enqueueTranscription(1L, TEST_MODEL, "ru");
        assertEquals(0, serviceStarts.get());
        assertEquals(JournalStore.BackgroundJob.STATUS_FAILED, engine.getSnapshotForEntry(1L).status);
        assertEquals("sqlite_failed", engine.getSnapshotForEntry(1L).errorMessage);

        // 2. Deleted entry at job start -> CANCELLED, ASR never started
        store.upsertSucceeds = true;
        store.putEntry(2L, 1, true, validAudio);
        RecordingSink sink2 = new RecordingSink();
        engine.attachNotificationSink(sink2);
        String jDeleted = engine.enqueueTranscription(2L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(sink2.idleLatch.await(3, TimeUnit.SECONDS));
        assertEquals(0, runnerCalls.get());
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, store.jobsById.get(jDeleted).status);

        // 3. Empty audio file -> FAILED with errorNoAudio, ASR never started
        store.putEntry(3L, 1, false, emptyAudio);
        RecordingSink sink3 = new RecordingSink();
        engine.attachNotificationSink(sink3);
        String jEmpty = engine.enqueueTranscription(3L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(sink3.idleLatch.await(3, TimeUnit.SECONDS));
        assertEquals(0, runnerCalls.get());
        assertEquals(JournalStore.BackgroundJob.STATUS_FAILED, store.jobsById.get(jEmpty).status);
        assertEquals("no_audio", engine.getSnapshotForEntry(3L).errorMessage);

        // 4. REVISION_CONFLICT at commit -> FAILED with errorRevisionConflict
        store.putEntry(4L, 1, false, validAudio);
        store.nextApplyResult = JournalStore.TranscriptionApplyResult.REVISION_CONFLICT;
        RecordingSink sink4 = new RecordingSink();
        engine.attachNotificationSink(sink4);
        String jConflict = engine.enqueueTranscription(4L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(sink4.idleLatch.await(3, TimeUnit.SECONDS));
        assertEquals(1, runnerCalls.get());
        assertEquals(JournalStore.BackgroundJob.STATUS_FAILED, store.jobsById.get(jConflict).status);
        assertEquals("revision_conflict", engine.getSnapshotForEntry(4L).errorMessage);

        // 5. MISSING_OR_DELETED at commit -> CANCELLED
        store.putEntry(5L, 1, false, validAudio);
        store.nextApplyResult = JournalStore.TranscriptionApplyResult.MISSING_OR_DELETED;
        RecordingSink sink5 = new RecordingSink();
        engine.attachNotificationSink(sink5);
        String jMissingCommit = engine.enqueueTranscription(5L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(sink5.idleLatch.await(3, TimeUnit.SECONDS));
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, store.jobsById.get(jMissingCommit).status);

        // 6. WRITE_FAILED at commit -> FAILED with errorSqliteFailed
        store.putEntry(6L, 1, false, validAudio);
        store.nextApplyResult = JournalStore.TranscriptionApplyResult.WRITE_FAILED;
        RecordingSink sink6 = new RecordingSink();
        engine.attachNotificationSink(sink6);
        String jSqliteCommit = engine.enqueueTranscription(6L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(sink6.idleLatch.await(3, TimeUnit.SECONDS));
        assertEquals(JournalStore.BackgroundJob.STATUS_FAILED, store.jobsById.get(jSqliteCommit).status);
        assertEquals("sqlite_failed", engine.getSnapshotForEntry(6L).errorMessage);
    }

    @Test
    public void silentWorkerAndCommitExceptionFallBackToFailedWithoutOverwritingCancel() throws Exception {
        // Case A: worker finishes without calling any callback -> fallback FAILED
        FakeJobStore store = new FakeJobStore();
        store.putEntry(1L, 1, false, validAudio);
        FakeEnvironment env = new FakeEnvironment();
        RecordingSink sinkA = new RecordingSink();

        TranscriptionEngine engineA = new TranscriptionEngine(
                store,
                (audio, model, lang, diarize, hint, cb) -> new TranscriptionEngine.JobHandle() {
                    @Override public void cancel() {}
                    @Override public void awaitWorkerDone() { /* returns silently */ }
                },
                env, null, sinkA, pumpPool, DIRECT_EXECUTOR);

        String jA = engineA.enqueueTranscription(1L, TEST_MODEL, "ru");
        engineA.kickPump();
        assertTrue(sinkA.idleLatch.await(3, TimeUnit.SECONDS));
        assertEquals(JournalStore.BackgroundJob.STATUS_FAILED, store.jobsById.get(jA).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_FAILED, engineA.getSnapshotForEntry(1L).status);

        // Case B: commit throws RuntimeException -> transitions to FAILED in both DB and UI snapshot
        store.putEntry(2L, 1, false, validAudio);
        store.throwOnApply = new IllegalStateException("simulated commit crash");
        RecordingSink sinkB = new RecordingSink();
        TranscriptionEngine engineB = new TranscriptionEngine(
                store,
                (audio, model, lang, diarize, hint, cb) -> new TranscriptionEngine.JobHandle() {
                    @Override public void cancel() {}
                    @Override public void awaitWorkerDone() {
                        cb.onProgress(1, 2, "halfway");
                        cb.onCompleted("text", model.name, "");
                    }
                },
                env, null, sinkB, pumpPool, DIRECT_EXECUTOR);

        String jB = engineB.enqueueTranscription(2L, TEST_MODEL, "ru");
        engineB.kickPump();
        assertTrue(sinkB.idleLatch.await(3, TimeUnit.SECONDS));
        assertEquals(JournalStore.BackgroundJob.STATUS_FAILED, store.jobsById.get(jB).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_FAILED, engineB.getSnapshotForEntry(2L).status);
        assertFalse(engineB.getSnapshotForEntry(2L).isActive());

        // Case C: worker cancelled concurrently and returns silently -> fallback MUST stay CANCELLED
        store.throwOnApply = null;
        store.putEntry(3L, 1, false, validAudio);
        CountDownLatch inWorker = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        RecordingSink sinkC = new RecordingSink();
        TranscriptionEngine engineC = new TranscriptionEngine(
                store,
                (audio, model, lang, diarize, hint, cb) -> new TranscriptionEngine.JobHandle() {
                    @Override public void cancel() { releaseWorker.countDown(); }
                    @Override public void awaitWorkerDone() throws InterruptedException {
                        inWorker.countDown();
                        assertTrue(releaseWorker.await(3, TimeUnit.SECONDS));
                        // Returns without calling onCancelled()
                    }
                },
                env, null, sinkC, pumpPool, DIRECT_EXECUTOR);

        String jC = engineC.enqueueTranscription(3L, TEST_MODEL, "ru");
        engineC.kickPump();
        assertTrue(inWorker.await(2, TimeUnit.SECONDS));
        assertTrue(engineC.cancelJob(jC));
        assertTrue(sinkC.idleLatch.await(3, TimeUnit.SECONDS));
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, store.jobsById.get(jC).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, engineC.getSnapshotForEntry(3L).status);
    }

    @Test
    public void pumpInterruptOnFirstJobDoesNotCarryIntoSecondJob() throws Exception {
        FakeJobStore store = new FakeJobStore();
        store.putEntry(1L, 1, false, validAudio);
        store.putEntry(2L, 1, false, validAudio);
        FakeEnvironment env = new FakeEnvironment();
        RecordingSink sink = new RecordingSink();

        AtomicInteger pumpSubmissions = new AtomicInteger();
        Executor countingPump = r -> {
            pumpSubmissions.incrementAndGet();
            pumpPool.execute(r);
        };

        AtomicInteger jobIndex = new AtomicInteger();
        AtomicBoolean secondJobSawInterrupt = new AtomicBoolean(true);

        TranscriptionEngine.AsrRunner runner = (audio, model, lang, diarize, hint, cb) -> {
            int idx = jobIndex.incrementAndGet();
            if (idx == 1) {
                return new TranscriptionEngine.JobHandle() {
                    private boolean firstWait = true;
                    @Override public void cancel() {}
                    @Override
                    public void awaitWorkerDone() throws InterruptedException {
                        if (firstWait) {
                            firstWait = false;
                            throw new InterruptedException("simulated pump interrupt");
                        }
                        cb.onCancelled();
                    }
                };
            }
            return new TranscriptionEngine.JobHandle() {
                @Override public void cancel() {}
                @Override
                public void awaitWorkerDone() {
                    secondJobSawInterrupt.set(Thread.currentThread().isInterrupted());
                    cb.onCompleted("second-job-ok", model.name, "");
                }
            };
        };

        TranscriptionEngine engine = new TranscriptionEngine(
                store, runner, env, null, sink, countingPump, DIRECT_EXECUTOR);
        String j1 = engine.enqueueTranscription(1L, TEST_MODEL, "ru");
        String j2 = engine.enqueueTranscription(2L, TEST_MODEL, "ru");
        engine.kickPump();
        assertTrue(sink.idleLatch.await(3, TimeUnit.SECONDS));

        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, store.jobsById.get(j1).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_COMPLETED, store.jobsById.get(j2).status);
        assertEquals("second-job-ok", store.appliedTranscripts.get(2L));
        assertFalse("Second job must not inherit stale interrupt flag from first job",
                secondJobSawInterrupt.get());
        assertTrue("Pump must re-kick a fresh task after interrupt", pumpSubmissions.get() >= 2);
    }

    @Test
    public void reenqueueSameEntryCancelsPriorJobAndInvalidatesStaleIdleGeneration() throws Exception {
        FakeJobStore store = new FakeJobStore();
        store.putEntry(42L, 1, false, validAudio);
        FakeEnvironment env = new FakeEnvironment();
        RecordingSink sink = new RecordingSink();

        TranscriptionEngine engine = new TranscriptionEngine(
                store,
                (audio, model, lang, diarize, hint, cb) -> new TranscriptionEngine.JobHandle() {
                    @Override public void cancel() {}
                    @Override public void awaitWorkerDone() {
                        cb.onCompleted("final-text", model.name, "");
                    }
                },
                env, null, sink, pumpPool, DIRECT_EXECUTOR);

        String firstJob = engine.enqueueTranscription(42L, TEST_MODEL, "ru");
        String secondJob = engine.enqueueTranscription(42L, TEST_MODEL, "ru");

        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, store.jobsById.get(firstJob).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_QUEUED, store.jobsById.get(secondJob).status);

        engine.kickPump();
        assertTrue(sink.idleLatch.await(3, TimeUnit.SECONDS));

        long idleGenAfterSecond = sink.lastIdleGeneration.get();
        assertTrue(engine.isIdleAtGeneration(idleGenAfterSecond));
        assertEquals("final-text", store.appliedTranscripts.get(42L));

        // Enqueueing a third job must immediately invalidate the previous idle generation
        // so a delayed onPumpIdle(idleGenAfterSecond) callback cannot stop the foreground service.
        engine.enqueueTranscription(42L, TEST_MODEL, "ru");
        assertFalse("Stale idle generation must be rejected after new enqueue",
                engine.isIdleAtGeneration(idleGenAfterSecond));
    }
}
