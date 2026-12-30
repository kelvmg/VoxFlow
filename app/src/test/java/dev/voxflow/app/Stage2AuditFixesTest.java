package dev.voxflow.app;

import android.content.ComponentCallbacks2;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for Stage 2 fixes:
 * - NativeMemoryTrimmer level classification and no-load guard
 * - NativeCaptureStatus <-> src/voice_session.rs cross-language constant parity
 * - Windowed audio chunking with global timestamps and quiet-boundary cuts
 * - BoundedFloatBuffer growth cap and zero-copy exact-fit toArray()
 * - SlidingChunkExtractor sample-timeline parity, overlap handling, and truncation failure
 * - Diarization memory budget pre-flight guard
 */
public class Stage2AuditFixesTest {

    @Test
    public void trimMemoryClassifierDistinguishesUiHiddenFromRunningLow() {
        assertEquals(NativeMemoryTrimmer.TrimPolicy.NONE,
                NativeMemoryTrimmer.classifyLevel(0));
        assertEquals(NativeMemoryTrimmer.TrimPolicy.SOFT,
                NativeMemoryTrimmer.classifyLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE));
        // TRIM_MEMORY_UI_HIDDEN (20) > TRIM_MEMORY_RUNNING_LOW (10); must stay SOFT
        // so backgrounding an Activity never evicts the active keyboard model.
        assertEquals(NativeMemoryTrimmer.TrimPolicy.SOFT,
                NativeMemoryTrimmer.classifyLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN));
        assertEquals(NativeMemoryTrimmer.TrimPolicy.AGGRESSIVE,
                NativeMemoryTrimmer.classifyLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW));
        assertEquals(NativeMemoryTrimmer.TrimPolicy.AGGRESSIVE,
                NativeMemoryTrimmer.classifyLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL));
        assertEquals(NativeMemoryTrimmer.TrimPolicy.AGGRESSIVE,
                NativeMemoryTrimmer.classifyLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND));
        assertEquals(NativeMemoryTrimmer.TrimPolicy.AGGRESSIVE,
                NativeMemoryTrimmer.classifyLevel(ComponentCallbacks2.TRIM_MEMORY_MODERATE));
        assertEquals(NativeMemoryTrimmer.TrimPolicy.AGGRESSIVE,
                NativeMemoryTrimmer.classifyLevel(ComponentCallbacks2.TRIM_MEMORY_COMPLETE));
    }

    @Test
    public void trimMemoryIsNoOpWhenNativeLibraryNotLoaded() {
        assertFalse(NativeMemoryTrimmer.isNativeLoaded());
        assertEquals(0, NativeMemoryTrimmer.trimSynchronously(false));
        assertEquals(0, NativeMemoryTrimmer.trimSynchronously(true));
        assertEquals(0, NativeMemoryTrimmer.trimForOomRecovery());
    }

    @Test
    public void nativeCaptureStatusProtocolMatchesRustSourceConstants() throws Exception {
        File rustFile = locateRepoFile("src/voice_session.rs");
        assertTrue("Expected src/voice_session.rs to exist for cross-language check", rustFile.isFile());
        String rustSrc = new String(Files.readAllBytes(rustFile.toPath()), StandardCharsets.UTF_8);

        Pattern p = Pattern.compile("pub const (CAPTURE_STATUS_[A-Z0-9_]+):\\s*i32\\s*=\\s*(\\d+);");
        Matcher m = p.matcher(rustSrc);
        Map<String, Integer> rustConstants = new HashMap<>();
        while (m.find()) {
            rustConstants.put(m.group(1), Integer.parseInt(m.group(2)));
        }

        assertEquals(Integer.valueOf(NativeCaptureStatus.LISTENING), rustConstants.get("CAPTURE_STATUS_LISTENING"));
        assertEquals(Integer.valueOf(NativeCaptureStatus.TRANSCRIBING), rustConstants.get("CAPTURE_STATUS_TRANSCRIBING"));
        assertEquals(Integer.valueOf(NativeCaptureStatus.READY), rustConstants.get("CAPTURE_STATUS_READY"));
        assertEquals(Integer.valueOf(NativeCaptureStatus.CANCELED), rustConstants.get("CAPTURE_STATUS_CANCELED"));
        assertEquals(Integer.valueOf(NativeCaptureStatus.ERROR_NO_AUDIO), rustConstants.get("CAPTURE_STATUS_ERROR_NO_AUDIO"));
        assertEquals(Integer.valueOf(NativeCaptureStatus.ERROR_MODEL_LOAD), rustConstants.get("CAPTURE_STATUS_ERROR_MODEL_LOAD"));
        assertEquals(Integer.valueOf(NativeCaptureStatus.ERROR_TRANSCRIBE), rustConstants.get("CAPTURE_STATUS_ERROR_TRANSCRIBE"));
        assertEquals(Integer.valueOf(NativeCaptureStatus.BUFFER_LIMIT_REACHED), rustConstants.get("CAPTURE_STATUS_BUFFER_LIMIT_REACHED"));
        assertEquals("Unexpected extra or missing CAPTURE_STATUS constants in Rust", 8, rustConstants.size());

        assertFalse(NativeCaptureStatus.isError(NativeCaptureStatus.LISTENING));
        assertFalse(NativeCaptureStatus.isError(NativeCaptureStatus.TRANSCRIBING));
        assertFalse(NativeCaptureStatus.isError(NativeCaptureStatus.READY));
        assertFalse(NativeCaptureStatus.isError(NativeCaptureStatus.CANCELED));
        assertFalse(NativeCaptureStatus.isError(NativeCaptureStatus.BUFFER_LIMIT_REACHED));

        assertTrue(NativeCaptureStatus.isError(NativeCaptureStatus.ERROR_NO_AUDIO));
        assertTrue(NativeCaptureStatus.isError(NativeCaptureStatus.ERROR_MODEL_LOAD));
        assertTrue(NativeCaptureStatus.isError(NativeCaptureStatus.ERROR_TRANSCRIBE));

        for (int code = 1; code <= 8; code++) {
            assertFalse(NativeCaptureStatus.toLegacyLabel(code).isEmpty());
        }
    }

    private static File locateRepoFile(String relativePath) {
        File dir = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        for (int i = 0; i < 4 && dir != null; i++) {
            File candidate = new File(dir, relativePath);
            if (candidate.isFile()) return candidate;
            dir = dir.getParentFile();
        }
        return new File(relativePath);
    }

    @Test
    public void splitPrefixPreservesGlobalTimestampsAcrossWindows() {
        int sr = AudioChunker.SAMPLE_RATE;
        // 50 s window inside a buffer with extra trailing headroom (60 s total capacity).
        float[] window = new float[60 * sr];
        for (int i = 0; i < 50 * sr; i++) {
            window[i] = 0.25f;
        }
        // Insert a clear 500 ms quiet pause at 22 s.
        for (int i = 22 * sr; i < (int) (22.5 * sr); i++) {
            window[i] = 0.0f;
        }

        long baseOffsetSamples = 180L * sr; // Window #2 starts at 03:00
        List<AudioChunker.Chunk> chunks = AudioChunker.splitPrefix(window, 50 * sr, baseOffsetSamples);
        assertEquals(2, chunks.size());

        AudioChunker.Chunk first = chunks.get(0);
        AudioChunker.Chunk second = chunks.get(1);

        assertEquals(0, first.startSample);
        assertTrue(first.endSample >= 22 * sr && first.endSample <= (int) (22.5 * sr));
        assertEquals(180_000L, first.startMs());

        assertEquals(first.endSample, second.startSample);
        assertEquals(50 * sr, second.endSample);
        assertEquals(first.endMs(), second.startMs());
        assertEquals(230_000L, second.endMs());
    }

    @Test
    public void findQuietBoundaryCutsInsideTailSilenceInsteadOfSpeech() {
        int sr = AudioChunker.SAMPLE_RATE;
        int len = 40 * sr;
        float[] buf = new float[len];
        for (int i = 0; i < len; i++) {
            buf[i] = 0.5f;
        }
        // Silence between 34.0 s and 35.0 s inside the final 10-second search tail [30s..40s].
        int quietStart = 34 * sr;
        int quietEnd = 35 * sr;
        for (int i = quietStart; i < quietEnd; i++) {
            buf[i] = 0.0f;
        }

        int cut = AudioChunker.findQuietBoundary(buf, len, 10 * sr);
        assertTrue("Expected cut inside [34s, 35s] quiet window, got " + cut,
                cut >= quietStart && cut <= quietEnd);
    }

    @Test
    public void estimateChunkCountHandlesUnknownShortAndLongDurations() {
        assertEquals(1, AudioChunker.estimateChunkCount(-1L));
        assertEquals(1, AudioChunker.estimateChunkCount(0L));
        assertEquals(1, AudioChunker.estimateChunkCount(10_000_000L)); // 10 s
        int twoHours = AudioChunker.estimateChunkCount(7_200_000_000L);
        assertTrue(twoHours >= 250 && twoHours <= 400);
    }

    @Test
    public void boundedFloatBufferEnforcesCapAndAvoidsCopyOnExactFit() {
        AudioChunker.BoundedFloatBuffer buf = new AudioChunker.BoundedFloatBuffer(4, 10);
        for (int i = 0; i < 10; i++) {
            assertTrue(buf.add(i * 0.5f));
        }
        // 11th sample must be rejected without exceeding maxSamples.
        assertFalse(buf.add(99f));
        assertEquals(10, buf.size());
        assertEquals(10, buf.capacity());

        float[] out1 = buf.toArray();
        float[] out2 = buf.toArray();
        assertEquals(10, out1.length);
        assertSame("Exact-capacity buffer should return backing array without extra copy", out1, out2);
        assertEquals(4.5f, out1[9], 0.0001f);
    }

    @Test
    public void computeInitialCapacityRespectsDurationAndCap() {
        int cap = 1_000_000;
        assertEquals(16_384, AudioChunker.computeInitialCapacity(-1L, cap));
        // 10 s @ 16 kHz = 160,000 + 16,384 margin = 176,384
        assertEquals(176_384, AudioChunker.computeInitialCapacity(10_000_000L, cap));
        // Very long duration is clamped to maxSamples
        assertEquals(cap, AudioChunker.computeInitialCapacity(3_600_000_000L, cap));
    }

    @Test
    public void slidingChunkExtractorPreservesExactSamplesAcrossGapsAndOverlaps() {
        // Chunk 0: [100, 600), Chunk 1: [500, 1100) (100-sample pad overlap), Chunk 2: [2000, 2400) (gap)
        List<AudioChunker.Chunk> chunks = Arrays.asList(
                new AudioChunker.Chunk(100, 600, 0),
                new AudioChunker.Chunk(500, 1100, 1),
                new AudioChunker.Chunk(2000, 2400, 0)
        );
        List<float[]> emitted = new ArrayList<>();
        AudioChunker.SlidingChunkExtractor extractor = new AudioChunker.SlidingChunkExtractor(
                chunks,
                (idx, chunk, pcm) -> {
                    emitted.add(pcm);
                    return true;
                });

        for (int pos = 0; pos < 2600; pos++) {
            boolean more = extractor.pushSample(pos, (float) pos);
            if (!more) break;
        }
        assertTrue(extractor.isDone());
        assertTrue(extractor.finish());
        assertFalse(extractor.hasIntegrityFailure());
        assertEquals(3, emitted.size());

        // Verify every sample matches its exact global sample index.
        for (int c = 0; c < chunks.size(); c++) {
            AudioChunker.Chunk chunk = chunks.get(c);
            float[] pcm = emitted.get(c);
            assertEquals(chunk.length(), pcm.length);
            assertEquals((float) chunk.startSample, pcm[0], 0.0f);
            assertEquals((float) (chunk.endSample - 1), pcm[pcm.length - 1], 0.0f);
        }
    }

    @Test
    public void slidingChunkExtractorFlagsIntegrityFailureOnTruncatedStream() {
        int sr = AudioChunker.SAMPLE_RATE;
        List<AudioChunker.Chunk> chunks = Arrays.asList(
                new AudioChunker.Chunk(0, sr, 0),
                new AudioChunker.Chunk(sr, 2 * sr, 1)
        );
        List<float[]> emitted = new ArrayList<>();
        AudioChunker.SlidingChunkExtractor extractor = new AudioChunker.SlidingChunkExtractor(
                chunks,
                (idx, chunk, pcm) -> {
                    emitted.add(pcm);
                    return true;
                });
        // Stream ends 0.5 s early (> 200 ms tolerance).
        for (int pos = 0; pos < (int) (1.5 * sr); pos++) {
            extractor.pushSample(pos, 0.1f);
        }
        assertFalse(extractor.finish());
        assertTrue(extractor.hasIntegrityFailure());
        assertEquals(1, emitted.size());
    }

    @Test
    public void slidingChunkExtractorStopsImmediatelyWhenListenerCancels() {
        List<AudioChunker.Chunk> chunks = Arrays.asList(
                new AudioChunker.Chunk(0, 100, 0),
                new AudioChunker.Chunk(200, 300, 1)
        );
        int[] calls = {0};
        AudioChunker.SlidingChunkExtractor extractor = new AudioChunker.SlidingChunkExtractor(
                chunks,
                (idx, chunk, pcm) -> {
                    calls[0]++;
                    return false; // cancel after first chunk
                });
        for (int pos = 0; pos < 500; pos++) {
            if (!extractor.pushSample(pos, 0.2f)) break;
        }
        assertTrue(extractor.wasStoppedEarly());
        assertFalse(extractor.hasIntegrityFailure());
        assertEquals(1, calls[0]);
    }

    @Test
    public void diarizationMemoryBudgetRejectsOversizedOrTightHeapRecordings() {
        long mb = 1024L * 1024L;
        // Unknown duration requires at least 1 minute of heap headroom; tight heap rejects it immediately.
        assertTrue(AudioChunker.hasDiarizationMemoryBudget(-1L, 256 * mb, 100 * mb));
        assertFalse(AudioChunker.hasDiarizationMemoryBudget(-1L, 128 * mb, 85 * mb));
        assertEquals(0, AudioChunker.maxDiarizationSamplesForHeap(128 * mb, 90 * mb));

        // 5 min @ 16 kHz f32 ~= 19.2 MB PCM; needs ~86 MB available heap.
        assertTrue(AudioChunker.hasDiarizationMemoryBudget(5L * 60 * 1_000_000L, 256 * mb, 100 * mb));
        // 15 min ~= 57.6 MB PCM; needs ~163 MB available, only 100 MB free -> reject.
        assertFalse(AudioChunker.hasDiarizationMemoryBudget(15L * 60 * 1_000_000L, 256 * mb, 156 * mb));
        // 60 min ~= 230 MB PCM > 160 MB hard cap -> reject even on large heap.
        assertFalse(AudioChunker.hasDiarizationMemoryBudget(60L * 60 * 1_000_000L, 1024 * mb, 50 * mb));
        // Even on huge heap, maxDiarizationSamplesForHeap never exceeds MAX_DIARIZATION_PCM_BYTES / 4.
        assertEquals((int) (AudioChunker.MAX_DIARIZATION_PCM_BYTES / 4L),
                AudioChunker.maxDiarizationSamplesForHeap(2048 * mb, 10 * mb));
    }

    @Test
    public void jobQueueLifecyclePreventsCancelCommitAndErrorRaces() {
        VoxFlowJobQueue.QueuedRequest reqCancelFirst = new VoxFlowJobQueue.QueuedRequest(
                "job-cancel-first", 1L, 1, null, "ru", false, 0);
        assertTrue(VoxFlowJobQueue.canEmitProgress(reqCancelFirst));
        assertTrue(VoxFlowJobQueue.tryTransitionCancel(reqCancelFirst));
        assertFalse("Cancelled job must not be allowed to commit transcript",
                VoxFlowJobQueue.tryBeginCommit(reqCancelFirst));
        assertFalse("Cancelled job must not transition to failed on late error",
                VoxFlowJobQueue.tryTransitionError(reqCancelFirst));
        assertFalse("Cancelled job must reject late progress updates",
                VoxFlowJobQueue.canEmitProgress(reqCancelFirst));

        VoxFlowJobQueue.QueuedRequest reqCommitFirst = new VoxFlowJobQueue.QueuedRequest(
                "job-commit-first", 2L, 1, null, "ru", false, 0);
        assertTrue(VoxFlowJobQueue.tryBeginCommit(reqCommitFirst));
        assertFalse("Cancel arriving after commit started must fail cleanly",
                VoxFlowJobQueue.tryTransitionCancel(reqCommitFirst));
        assertFalse(VoxFlowJobQueue.canEmitProgress(reqCommitFirst));
        VoxFlowJobQueue.finishCommitState(reqCommitFirst, VoxFlowJobQueue.RequestLifecycle.COMPLETED);
        assertEquals(VoxFlowJobQueue.RequestLifecycle.COMPLETED, reqCommitFirst.lifecycle);
    }

    @Test
    public void guaranteedDoneRunsEvenWhenBodyAndFallbackBothThrowOutOfMemoryError() {
        int[] doneCalls = {0};
        boolean caught = false;
        try {
            VoxFlowJobQueue.runWithGuaranteedDone(
                    () -> {
                        throw new OutOfMemoryError("simulated decode OOM");
                    },
                    () -> {
                        throw new OutOfMemoryError("simulated fallback error OOM");
                    },
                    () -> doneCalls[0]++);
        } catch (OutOfMemoryError expected) {
            caught = true;
        }
        assertTrue(caught);
        assertEquals("markDone must execute exactly once even on double OOM", 1, doneCalls[0]);
    }

    @Test
    public void unreconciledActiveJobsAreSanitizedToInterruptedOnRead() {
        JournalStore.BackgroundJob running = new JournalStore.BackgroundJob(
                "j1", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 10L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_RUNNING, 2, 5, "", "", 100L, 200L);
        JournalStore.BackgroundJob completed = new JournalStore.BackgroundJob(
                "j2", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 11L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_COMPLETED, 1, 1, "", "", 100L, 200L);

        JournalStore.BackgroundJob sanitized = JournalStore.sanitizeUnreconciledJob(running, false);
        assertEquals(JournalStore.BackgroundJob.STATUS_INTERRUPTED, sanitized.status);
        assertEquals(JournalStore.BackgroundJob.STATUS_RUNNING,
                JournalStore.sanitizeUnreconciledJob(running, true).status);
        assertEquals(JournalStore.BackgroundJob.STATUS_COMPLETED,
                JournalStore.sanitizeUnreconciledJob(completed, false).status);
    }

    @Test
    public void snapshotGuardBlocksLateActiveSnapshotAfterTerminalCancellation() {
        VoxFlowJobQueue.JobSnapshot cancelled = new VoxFlowJobQueue.JobSnapshot(
                "job-1", 42L, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
        VoxFlowJobQueue.JobSnapshot lateRunning = new VoxFlowJobQueue.JobSnapshot(
                "job-1", 42L, JournalStore.BackgroundJob.STATUS_RUNNING, 3, 5, "partial", "");
        VoxFlowJobQueue.JobSnapshot newJobRunning = new VoxFlowJobQueue.JobSnapshot(
                "job-2", 42L, JournalStore.BackgroundJob.STATUS_RUNNING, 1, 5, "new", "");

        assertFalse("Late running snapshot must never overwrite cancelled snapshot of same job",
                VoxFlowJobQueue.shouldAcceptSnapshot("job-1", cancelled, lateRunning));
        assertFalse("Superseded job snapshot must be dropped once a newer job is active",
                VoxFlowJobQueue.shouldAcceptSnapshot("job-2", cancelled, lateRunning));
        assertTrue("Newer job may transition from previous job's cancelled snapshot to running",
                VoxFlowJobQueue.shouldAcceptSnapshot("job-2", cancelled, newJobRunning));
    }

    @Test
    public void activeSnapshotFilterExcludesCancelledAndMismatchedRequests() {
        VoxFlowJobQueue.QueuedRequest activeReq = new VoxFlowJobQueue.QueuedRequest(
                "job-10", 5L, 1, null, "ru", false, 0);
        VoxFlowJobQueue.JobSnapshot runningSnap = new VoxFlowJobQueue.JobSnapshot(
                "job-10", 5L, JournalStore.BackgroundJob.STATUS_RUNNING, 1, 3, "", "");
        VoxFlowJobQueue.JobSnapshot cancelledSnap = new VoxFlowJobQueue.JobSnapshot(
                "job-10", 5L, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
        VoxFlowJobQueue.JobSnapshot otherJobSnap = new VoxFlowJobQueue.JobSnapshot(
                "job-11", 5L, JournalStore.BackgroundJob.STATUS_QUEUED, 0, 0, "", "");

        assertTrue(VoxFlowJobQueue.isActiveSnapshotForRequest(activeReq, runningSnap));
        assertFalse(VoxFlowJobQueue.isActiveSnapshotForRequest(activeReq, cancelledSnap));
        assertFalse(VoxFlowJobQueue.isActiveSnapshotForRequest(activeReq, otherJobSnap));

        assertTrue(VoxFlowJobQueue.tryTransitionCancel(activeReq));
        assertFalse("Cancelled request must not be reported as active even before worker finishes",
                VoxFlowJobQueue.isActiveSnapshotForRequest(activeReq, runningSnap));
        assertEquals(VoxFlowJobQueue.RequestLifecycle.CANCELLED, VoxFlowJobQueue.getLifecycle(activeReq));
        assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED,
                VoxFlowJobQueue.resolvePersistedStatus("job-10", JournalStore.BackgroundJob.STATUS_QUEUED, true));
    }

    @Test
    public void unpersistedCancellationBlocksClearAndSynchronizesDbReadAgainstFlush() throws Exception {
        String jobId = "job-cancel-race-test";
        VoxFlowJobQueue.QueuedRequest req = new VoxFlowJobQueue.QueuedRequest(
                jobId, 99L, 1, null, "ru", false, 0);
        VoxFlowJobQueue.JobSnapshot cancelledSnap = new VoxFlowJobQueue.JobSnapshot(
                jobId, 99L, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", "");
        try {
            // 1. Simulate both SQLite cancel write attempts failing inside production
            // persistCancellationSynchronized (used by cancelJob, updateProgress, ensureTerminalPersisted).
            assertFalse(VoxFlowJobQueue.persistCancellationSynchronized(req, jobId, id -> false));
            assertFalse(req.terminalPersisted);
            assertFalse("Unpersisted cancellation snapshot must stay pinned in memory",
                    VoxFlowJobQueue.canClearFinishedSnapshot(cancelledSnap));

            // 2. Call the actual production synchronized methods directly from two threads:
            // reader sees stale "queued" in SQLite while a concurrent flush tries to persist
            // CANCELLED and clear the marker. Production CANCEL_PERSIST_LOCK must serialize them.
            final String[] dbStatus = {JournalStore.BackgroundJob.STATUS_QUEUED};
            java.util.concurrent.CountDownLatch readerInsideDb = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch flushStarted = new java.util.concurrent.CountDownLatch(1);
            VoxFlowJobQueue.JobSnapshot[] readResult = {null};

            Thread reader = new Thread(() -> readResult[0] =
                    VoxFlowJobQueue.readPersistedSnapshotSynchronized(() -> {
                        String observedDbStatus = dbStatus[0]; // stale "queued"
                        readerInsideDb.countDown();
                        try {
                            flushStarted.await(1, java.util.concurrent.TimeUnit.SECONDS);
                            Thread.sleep(30L);
                        } catch (InterruptedException ignored) {
                        }
                        return new JournalStore.BackgroundJob(
                                jobId, JournalStore.BackgroundJob.KIND_TRANSCRIBE, 99L, "", 1, "",
                                observedDbStatus, 0, 0, "", "", 100L, 200L);
                    }));

            Thread flusher = new Thread(() -> {
                try {
                    readerInsideDb.await(1, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                flushStarted.countDown();
                VoxFlowJobQueue.flushUnpersistedCancellationsSynchronized(id -> {
                    if (jobId.equals(id)) {
                        dbStatus[0] = JournalStore.BackgroundJob.STATUS_CANCELLED;
                        return true;
                    }
                    return false;
                });
            });

            reader.start();
            flusher.start();
            reader.join(2000L);
            flusher.join(2000L);

            assertEquals("Reader must still observe CANCELLED despite concurrent flush",
                    JournalStore.BackgroundJob.STATUS_CANCELLED, readResult[0].status);
            assertEquals("Flush must have persisted CANCELLED to DB",
                    JournalStore.BackgroundJob.STATUS_CANCELLED, dbStatus[0]);
            // 3. Once flushed, the in-memory snapshot may be safely cleared and subsequent
            // DB reads directly return CANCELLED.
            assertTrue("Snapshot may be cleared once cancellation is persisted",
                    VoxFlowJobQueue.canClearFinishedSnapshot(cancelledSnap));
            VoxFlowJobQueue.JobSnapshot postFlush = VoxFlowJobQueue.readPersistedSnapshotSynchronized(() ->
                    new JournalStore.BackgroundJob(
                            jobId, JournalStore.BackgroundJob.KIND_TRANSCRIBE, 99L, "", 1, "",
                            dbStatus[0], 0, 0, "", "", 100L, 200L));
            assertEquals(JournalStore.BackgroundJob.STATUS_CANCELLED, postFlush.status);
        } finally {
            VoxFlowJobQueue.flushUnpersistedCancellationsSynchronized(id -> jobId.equals(id));
        }
    }
}
