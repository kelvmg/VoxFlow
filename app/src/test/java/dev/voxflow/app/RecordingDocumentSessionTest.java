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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Direct-seam JVM tests for the deep {@link RecordingDocumentSession} module.
 *
 * <p>Exercises edit persistence, active-job transcript locking, checklist sync,
 * background job snapshot reconciliation, speaker reassignment/merging/reset
 * and voiceprint enrichment, revision-checked AI summary workflows, search
 * indexing, and selective export without Android instrumentation.
 */
public class RecordingDocumentSessionTest {

    private static final DialogueSettings.InstalledModel TEST_MODEL =
            new DialogueSettings.InstalledModel("gigaam", "GigaAM", "gigaam.bin", false, "ru");

    private ScheduledExecutorService watchdog;

    @Before
    public void setUp() {
        watchdog = Executors.newSingleThreadScheduledExecutor();
    }

    @After
    public void tearDown() {
        watchdog.shutdownNow();
    }

    private static final class FakeDocumentStore implements RecordingDocumentSession.DocumentStore {
        @Nullable JournalEntry entry;
        @Nullable File audioFile;
        boolean transcriptWriteSucceeds = true;
        boolean summaryWriteSucceeds = true;
        boolean speakerWriteSucceeds = true;
        boolean revisionMatchSucceeds = true;
        int transcriptWriteCalls = 0;
        int summaryWriteCalls = 0;
        int speakerWriteCalls = 0;
        int profileUpsertCalls = 0;
        long nextProfileId = 500L;
        @Nullable String lastSavedTasksJson;
        @Nullable String lastSavedTemplate;
        @Nullable String lastUpsertedProfileName;

        FakeDocumentStore(JournalEntry initial) {
            this.entry = initial;
        }

        @Override @Nullable public JournalEntry getById(long id) {
            return entry != null && entry.id == id ? entry : null;
        }

        @Override @Nullable public File audioFileFor(JournalEntry e) {
            return audioFile;
        }

        @Override
        public boolean updateRecordingTranscript(long id, @Nullable String title, String body, @Nullable String modelName) {
            transcriptWriteCalls++;
            if (!transcriptWriteSucceeds || entry == null || entry.id != id) return false;
            entry = new JournalEntry(
                    entry.id, entry.kind, title != null ? title : entry.title,
                    body, entry.summary, entry.summaryTemplate,
                    entry.audioPath, entry.audioSizeBytes, entry.durationMs,
                    entry.langA, entry.langB, modelName != null ? modelName : entry.modelName,
                    entry.turnCount, entry.turnsJson, entry.marksJson, entry.speakersJson,
                    entry.createdAt, entry.updatedAt + 1,
                    entry.revision + 1, entry.hasExplicitTitle,
                    entry.deletedAt, entry.deleteDeadlineAt, entry.tasksJson, entry.peaksJson);
            return true;
        }

        @Override
        public boolean updateRecordingSpeakers(long id, String speakersJson) {
            speakerWriteCalls++;
            if (!speakerWriteSucceeds || entry == null || entry.id != id) return false;
            entry = new JournalEntry(
                    entry.id, entry.kind, entry.title, entry.body,
                    entry.summary, entry.summaryTemplate,
                    entry.audioPath, entry.audioSizeBytes, entry.durationMs,
                    entry.langA, entry.langB, entry.modelName,
                    entry.turnCount, entry.turnsJson, entry.marksJson, speakersJson,
                    entry.createdAt, entry.updatedAt + 1,
                    entry.revision + 1, entry.hasExplicitTitle,
                    entry.deletedAt, entry.deleteDeadlineAt, entry.tasksJson, entry.peaksJson);
            return true;
        }

        @Override
        public boolean updateRecordingTranscriptAndSpeakers(long id, String body, String speakersJson) {
            transcriptWriteCalls++;
            speakerWriteCalls++;
            if (!transcriptWriteSucceeds || !speakerWriteSucceeds || entry == null || entry.id != id) {
                return false;
            }
            entry = new JournalEntry(
                    entry.id, entry.kind, entry.title, body,
                    entry.summary, entry.summaryTemplate,
                    entry.audioPath, entry.audioSizeBytes, entry.durationMs,
                    entry.langA, entry.langB, entry.modelName,
                    entry.turnCount, entry.turnsJson, entry.marksJson, speakersJson,
                    entry.createdAt, entry.updatedAt + 1,
                    entry.revision + 1, entry.hasExplicitTitle,
                    entry.deletedAt, entry.deleteDeadlineAt, entry.tasksJson, entry.peaksJson);
            return true;
        }

        @Override
        public boolean updateSummaryWithTasks(long id, String summary,
                                              @Nullable String summaryTemplate, String tasksJson) {
            summaryWriteCalls++;
            if (!summaryWriteSucceeds || entry == null || entry.id != id) return false;
            lastSavedTasksJson = tasksJson;
            lastSavedTemplate = summaryTemplate;
            entry = new JournalEntry(
                    entry.id, entry.kind, entry.title, entry.body,
                    summary, summaryTemplate != null ? summaryTemplate : entry.summaryTemplate,
                    entry.audioPath, entry.audioSizeBytes, entry.durationMs,
                    entry.langA, entry.langB, entry.modelName,
                    entry.turnCount, entry.turnsJson, entry.marksJson, entry.speakersJson,
                    entry.createdAt, entry.updatedAt + 1,
                    entry.revision + 1, entry.hasExplicitTitle,
                    entry.deletedAt, entry.deleteDeadlineAt, tasksJson, entry.peaksJson);
            return true;
        }

        @Override
        public boolean updateSummaryWithTasksIfRevisionMatches(long id, int expectedRevision,
                                                               String summary,
                                                               @Nullable String summaryTemplate,
                                                               String tasksJson) {
            if (!revisionMatchSucceeds || entry == null || entry.revision != expectedRevision) {
                summaryWriteCalls++;
                return false;
            }
            return updateSummaryWithTasks(id, summary, summaryTemplate, tasksJson);
        }

        @Override
        public boolean updateTitle(long id, String title) {
            if (entry == null || entry.id != id) return false;
            entry = new JournalEntry(
                    entry.id, entry.kind, title, entry.body,
                    entry.summary, entry.summaryTemplate,
                    entry.audioPath, entry.audioSizeBytes, entry.durationMs,
                    entry.langA, entry.langB, entry.modelName,
                    entry.turnCount, entry.turnsJson, entry.marksJson, entry.speakersJson,
                    entry.createdAt, entry.updatedAt + 1,
                    entry.revision + 1, true,
                    entry.deletedAt, entry.deleteDeadlineAt, entry.tasksJson, entry.peaksJson);
            return true;
        }

        @Override
        public void deleteAudioOnly(long id) {
            audioFile = null;
        }

        @Override
        public long upsertSpeakerProfile(long profileId, String name, float[] embedding) {
            profileUpsertCalls++;
            lastUpsertedProfileName = name;
            return profileId > 0L ? profileId : nextProfileId++;
        }
    }

    private static final class FakeJobBridge implements RecordingDocumentSession.JobBridge {
        @Nullable VoxFlowJobQueue.JobSnapshot currentSnapshot;
        final List<String> cancelledJobs = new ArrayList<>();
        int clearCalls = 0;
        int enqueueSeq = 0;

        @Override @Nullable public VoxFlowJobQueue.JobSnapshot getSnapshotForEntry(long entryId) {
            return currentSnapshot != null && currentSnapshot.entryId == entryId ? currentSnapshot : null;
        }

        @Override public String enqueueTranscription(long entryId, DialogueSettings.InstalledModel model, String lang) {
            return "job-" + (++enqueueSeq);
        }

        @Override public void cancelJob(String jobId) { cancelledJobs.add(jobId); }
        @Override public void cancelJobsForEntry(long entryId) { cancelledJobs.add("entry:" + entryId); }
        @Override public void clearFinishedEntrySnapshot(long entryId) {
            clearCalls++;
            currentSnapshot = null;
        }
    }

    private final class Harness {
        final FakeDocumentStore store;
        final FakeJobBridge jobs = new FakeJobBridge();
        final List<Runnable> gatewayWork = new ArrayList<>();
        boolean configured = true;
        boolean hasRecordingConsent = true;
        long consentEpoch = 1L;
        long globalRevocationEpoch = 1L;
        String recipientKey = "example.invalid|model";
        OpenAiCompatibleClient.Result nextAiResult = OpenAiCompatibleClient.Result.ok(
                "## Итоги\nОбсудили сроки.\n\n## Задачи\n- [ ] [00:15] Отправить макет");
        int transportCalls = 0;

        final RecordingDocumentSession session;

        Harness(JournalEntry initial) {
            this.store = new FakeDocumentStore(initial);
            AiExecutionGateway.SettingsStore gwStore = new AiExecutionGateway.SettingsStore() {
                @Override public boolean isConfigured() { return configured; }
                @Override public String getEndpoint() { return "https://example.invalid/v1/chat/completions"; }
                @Override public String getModel() { return "model"; }
                @Override public String getDisplayHost() { return "example.invalid"; }
                @Override public String getRecipientKey() { return recipientKey; }
                @Override public String getApiKeyFor(String endpoint) { return "key"; }
                @Override public int getTimeoutMs() { return 15_000; }
                @Override public ModelParams getModelParams(String endpoint, String model) { return new ModelParams(); }
                @Override public String getDefaultPrompt() { return "prompt ${output}"; }
                @Override public String getPromptForVariantIndex(int variantIndex) { return "prompt ${output}"; }
                @Override public String getGlossaryPrefix() { return ""; }
                @Override public int getGlossaryCount() { return 0; }
                @Override public boolean isRevocationUnsettled() { return false; }
                @Override public long getGlobalRevocationEpoch() { return globalRevocationEpoch; }
                @Override public long getConsentEpoch() { return consentEpoch; }
                @Override public boolean isKeyboardProcessingEnabled() { return true; }
                @Override public boolean isTranslationFeatureEnabled() { return false; }
                @Override public long getTranslationEpoch() { return 1L; }
                @Override public String getSelectedTranslationLanguage() { return ""; }
                @Override public boolean hasScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
                    return scope == AiExecutionGateway.ConsentScope.RECORDING_AI
                            && hasRecordingConsent
                            && recipientKey.equals(expectedRecipient);
                }
                @Override public boolean recordScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
                    if (scope != AiExecutionGateway.ConsentScope.RECORDING_AI) return false;
                    hasRecordingConsent = true;
                    return true;
                }
            };
            AiExecutionGateway.Transport transport = new AiExecutionGateway.Transport() {
                @Override
                public OpenAiCompatibleClient.Result complete(String endpoint, String model, String apiKey,
                                                              String prompt, int timeoutMs, ModelParams params,
                                                              boolean withReasoning, boolean withOptional,
                                                              OpenAiCompatibleClient.ConnectionSink sink) {
                    transportCalls++;
                    if (sink != null && sink.isCancelled()) {
                        return OpenAiCompatibleClient.Result.cancelled();
                    }
                    return nextAiResult;
                }
                @Override
                public OpenAiCompatibleClient.Models listModels(String endpoint, String apiKey,
                                                                int timeoutMs,
                                                                OpenAiCompatibleClient.ConnectionSink sink) {
                    return OpenAiCompatibleClient.Models.ok(Collections.emptyList());
                }
                @Override public void abortAsync(java.net.HttpURLConnection connection) {}
            };

            AiExecutionGateway gateway = new AiExecutionGateway(
                    transport, gwStore, gatewayWork::add, watchdog, Runnable::run,
                    System::currentTimeMillis);
            this.session = new RecordingDocumentSession(initial.id, store, jobs, gateway);
            this.session.reload();
        }

        void drainGatewayWork() {
            while (!gatewayWork.isEmpty()) {
                gatewayWork.remove(0).run();
            }
        }
    }

    private static JournalEntry sampleEntry(String body, String summary, String speakersJson, String tasksJson) {
        return new JournalEntry(
                42L, JournalEntry.KIND_RECORDING, "Созвон по релизу",
                body, summary, "",
                "rec_42.wav", 4096L, 120_000L,
                "", "", "GigaAM",
                0, "", "", speakersJson,
                1000L, 2000L,
                3, true, 0L, 0L, tasksJson, "");
    }

    @Test
    public void persistEditsTracksDirtyStateRespectsActiveJobLockAndSyncsDeletedChecklists() {
        String existingTasks = RecordingTasks.encode(Collections.singletonList(
                new RecordingTasks.TaskItem("t1", "Позвонить клиенту", false, 10_000L)));
        Harness h = new Harness(sampleEntry(
                "Исходная расшифровка",
                "Краткий итог без чекбоксов",
                "",
                existingTasks));

        // 1. Clean state -> zero SQLite writes
        assertTrue(h.session.persistEditsIfChanged("Исходная расшифровка", "Краткий итог без чекбоксов"));
        assertEquals(0, h.store.transcriptWriteCalls);
        assertEquals(0, h.store.summaryWriteCalls);

        // 2. Editing a summary that NEVER contained checklist items preserves existing tasksJson
        assertTrue(h.session.persistEditsIfChanged("Исходная расшифровка", "Обновлённый итог без чекбоксов"));
        assertEquals(1, h.store.summaryWriteCalls);
        assertEquals(existingTasks, h.store.lastSavedTasksJson);

        // 3. Adding checklist items to summary parses and persists them; deleting them later clears tasksJson to "[]"
        assertTrue(h.session.persistEditsIfChanged("Исходная расшифровка", "Итоги\n- [ ] Сделать релиз"));
        assertTrue(h.store.lastSavedTasksJson.contains("Сделать релиз"));

        assertTrue(h.session.persistEditsIfChanged("Исходная расшифровка", "Итоги без задач"));
        assertEquals("Explicitly deleting checklist items from summary must clear tasksJson",
                "[]", h.store.lastSavedTasksJson);

        // 4. While a background transcription job is active, transcript edits are NOT written,
        //    but summary edits still persist cleanly.
        h.session.handleJobSnapshot(new VoxFlowJobQueue.JobSnapshot(
                "job-running", 42L, JournalStore.BackgroundJob.STATUS_RUNNING, 1, 4, "partial", ""),
                "Итоги без задач");
        assertTrue(h.session.isTranscriptionRunning());

        int trBefore = h.store.transcriptWriteCalls;
        int sumBefore = h.store.summaryWriteCalls;
        assertTrue(h.session.persistEditsIfChanged("Правка во время ASR", "Новая правка сводки"));
        assertEquals("Transcript must not be persisted while ASR job is active",
                trBefore, h.store.transcriptWriteCalls);
        assertEquals("Summary edits must still persist while ASR job is active",
                sumBefore + 1, h.store.summaryWriteCalls);

        // 5. Soft-deleted recording skips BOTH transcript and summary persistence even when idle.
        h.session.handleJobSnapshot(new VoxFlowJobQueue.JobSnapshot(
                "job-running", 42L, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", ""),
                "Новая правка сводки");
        assertFalse(h.session.isTranscriptionRunning());
        int trIdleBefore = h.store.transcriptWriteCalls;
        int sumIdleBefore = h.store.summaryWriteCalls;
        h.session.setDeleted(true);
        assertTrue(h.session.persistEditsIfChanged("новая расшифровка", "новая сводка"));
        assertEquals(trIdleBefore, h.store.transcriptWriteCalls);
        assertEquals(sumIdleBefore, h.store.summaryWriteCalls);
    }

    @Test
    public void jobSnapshotReconciliationHandlesSupersededSyncInterruptedCompletedCancelledAndFailed() {
        Harness h = new Harness(sampleEntry("Старый текст", "Старая сводка", "", ""));

        String jobId = h.session.enqueueTranscription(TEST_MODEL, "Старый текст", "Старая сводка");
        assertEquals("job-1", jobId);
        assertTrue(h.session.isTranscriptionRunning());

        // Late terminal listener event from an older superseded job must be ignored while job-1 is active.
        RecordingDocumentSession.JobUpdateResult late = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-0", 42L, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", ""),
                "Старая сводка");
        assertEquals(RecordingDocumentSession.JobOutcome.IGNORED, late.outcome);
        assertEquals("job-1", h.session.getActiveJobId());

        // Explicit syncJobSnapshot() reconciles against authoritative queue state even when
        // job-1 was superseded by a completed job-B while the listener was detached (F1).
        h.store.updateRecordingTranscript(42L, null, "Текст от нового задания B", "GigaAM");
        h.jobs.currentSnapshot = new VoxFlowJobQueue.JobSnapshot(
                "job-B", 42L, JournalStore.BackgroundJob.STATUS_COMPLETED, 1, 1, "", "");
        RecordingDocumentSession.JobUpdateResult synced = h.session.syncJobSnapshot("Старая сводка");
        assertEquals(RecordingDocumentSession.JobOutcome.COMPLETED, synced.outcome);
        assertFalse("Sync with completed job-B must clear stale activeJobId",
                h.session.isTranscriptionRunning());
        assertEquals("Текст от нового задания B", h.session.getEntry().body);

        // Interrupted status clears activeJobId so manual edits become saveable again.
        h.session.enqueueTranscription(TEST_MODEL, "Текст от нового задания B", "Старая сводка");
        RecordingDocumentSession.JobUpdateResult interrupted = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-2", 42L, JournalStore.BackgroundJob.STATUS_INTERRUPTED, 0, 0, "", ""),
                "Старая сводка");
        assertEquals(RecordingDocumentSession.JobOutcome.INTERRUPTED, interrupted.outcome);
        assertFalse(h.session.isTranscriptionRunning());
        assertEquals("job-2", h.session.getInterruptedJobId());

        // Cancelled job after a FAILED pre-enqueue save restores the unsaved draft AND keeps it dirty
        // so subsequent persistEditsIfChanged() actually persists it to SQLite (F6).
        h.store.transcriptWriteSucceeds = false;
        h.session.enqueueTranscription(TEST_MODEL, "Несохранённая правка до повтора", "Старая сводка");
        RecordingDocumentSession.JobUpdateResult cancelled = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-3", 42L, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", ""),
                "Старая сводка");
        assertEquals(RecordingDocumentSession.JobOutcome.CANCELLED, cancelled.outcome);
        assertEquals("Несохранённая правка до повтора", cancelled.restoredTranscript);
        h.store.transcriptWriteSucceeds = true;
        int trWritesBeforeRetrySave = h.store.transcriptWriteCalls;
        assertTrue(h.session.persistEditsIfChanged(cancelled.restoredTranscript, "Старая сводка"));
        assertEquals("Restored unsaved draft must remain dirty and write to SQLite on next save",
                trWritesBeforeRetrySave + 1, h.store.transcriptWriteCalls);
        assertEquals("Несохранённая правка до повтора", h.session.getEntry().body);

        // Failed job delivered BOTH via synchronous syncJobSnapshot() AND delayed listener handleJobSnapshot()
        // must be deduplicated so the second delivery does NOT overwrite the restored unsaved draft (R2-2).
        h.store.transcriptWriteSucceeds = false;
        h.session.enqueueTranscription(TEST_MODEL, "Несохранённый черновик при сбое upsert", "Старая сводка");
        h.jobs.currentSnapshot = new VoxFlowJobQueue.JobSnapshot(
                "job-4", 42L, JournalStore.BackgroundJob.STATUS_FAILED, 0, 0, "", "revision_conflict");
        int clearsBeforeFail = h.jobs.clearCalls;
        RecordingDocumentSession.JobUpdateResult failedSync = h.session.syncJobSnapshot("Старая сводка");
        assertEquals(RecordingDocumentSession.JobOutcome.FAILED, failedSync.outcome);
        assertEquals("revision_conflict", failedSync.errorMessage);
        assertEquals("Несохранённый черновик при сбое upsert", failedSync.restoredTranscript);
        assertEquals(clearsBeforeFail + 1, h.jobs.clearCalls);

        // Late queued/running AND duplicate terminal listener callbacks for the exact same
        // already-finished job-4 must ALL be ignored so editor never re-locks (R3-1).
        RecordingDocumentSession.JobUpdateResult lateRunning = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-4", 42L, JournalStore.BackgroundJob.STATUS_RUNNING,
                        1, 3, "stale", ""),
                "Старая сводка");
        assertEquals("Late RUNNING for already-terminal jobId must be ignored",
                RecordingDocumentSession.JobOutcome.IGNORED, lateRunning.outcome);
        assertFalse("Late RUNNING must not re-lock activeJobId", h.session.isTranscriptionRunning());

        RecordingDocumentSession.JobUpdateResult dupFailed = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-4", 42L, JournalStore.BackgroundJob.STATUS_FAILED,
                        0, 0, "", "revision_conflict"),
                "Старая сводка");
        assertEquals("Duplicate terminal notification for same jobId must be ignored",
                RecordingDocumentSession.JobOutcome.IGNORED, dupFailed.outcome);
        assertFalse(h.session.isTranscriptionRunning());
        h.store.transcriptWriteSucceeds = true;
        assertTrue(h.session.persistEditsIfChanged(failedSync.restoredTranscript, "Старая сводка"));
        assertEquals("Несохранённый черновик при сбое upsert", h.store.entry.body);

        // Completed job preserves unsaved manual summary edit even when SQLite write fails.
        h.session.enqueueTranscription(TEST_MODEL, "Несохранённая правка до повтора", "Старая сводка");
        h.store.updateRecordingTranscript(42L, null, "Новая расшифровка от ASR", "GigaAM");
        h.store.summaryWriteSucceeds = false;
        RecordingDocumentSession.JobUpdateResult completed = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-5", 42L, JournalStore.BackgroundJob.STATUS_COMPLETED, 1, 1, "", ""),
                "Несохранённая правка сводки");
        assertEquals(RecordingDocumentSession.JobOutcome.COMPLETED, completed.outcome);
        assertTrue(completed.summarySaveFailed);
        assertEquals("Несохранённая правка сводки", completed.preservedUnsavedSummary);
        assertEquals("Новая расшифровка от ASR", h.session.getEntry().body);
    }

    @Test
    public void speakerReassignmentMergeResetAndSliceVoiceprintEnrichment() {
        SpeakerMatcher.RecordingSpeaker s1 =
                new SpeakerMatcher.RecordingSpeaker(0, "Спикер 1", new float[]{0.1f, 0.2f, 0.3f});
        SpeakerMatcher.RecordingSpeaker s2 =
                new SpeakerMatcher.RecordingSpeaker(1, "Анна", new float[]{0.4f, 0.5f, 0.6f});
        s2.confirmed = true;
        s2.matchedProfileId = 77L;

        String transcript = "[00:00] **Спикер 1:** Привет всем.\n\n[00:05] **Анна:** Добрый день.";
        Harness h = new Harness(sampleEntry(
                transcript, "",
                SpeakerMatcher.encodeRecordingSpeakers(Arrays.asList(s1, s2)), ""));

        List<TranscriptTurns.Turn> turns = TranscriptTurns.parse(transcript, 120_000L);
        assertEquals(2, turns.size());

        // 1. Merge all turns of "Спикер 1" into existing "Анна" with rememberVoice = true:
        //    saves S1 embedding to Анна's profile (77L) and removes S1 cluster.
        RecordingDocumentSession.SpeakerAssignmentResult merged = h.session.applySpeakerAssignment(
                turns.get(0), transcript, "Анна", -1L, true, true);
        assertNotNull(merged);
        assertTrue(merged.canRenameAll);
        assertFalse(merged.needAsyncSliceEmbedding);
        assertTrue(merged.updatedTranscript.contains("**Анна:** Привет всем."));
        assertEquals(1, h.store.profileUpsertCalls);
        assertEquals("Анна", h.store.lastUpsertedProfileName);
        List<SpeakerMatcher.RecordingSpeaker> afterMerge =
                SpeakerMatcher.decodeRecordingSpeakers(h.session.getEntry().speakersJson);
        assertEquals("Merged speaker cluster must be deduplicated", 1, afterMerge.size());
        assertEquals("Анна", afterMerge.get(0).name);

        // 2. Single-turn reassignment to a new named speaker with rememberVoice = true requests slice embedding.
        List<TranscriptTurns.Turn> postMergeTurns = TranscriptTurns.parse(merged.updatedTranscript, 120_000L);
        RecordingDocumentSession.SpeakerAssignmentResult single = h.session.applySpeakerAssignment(
                postMergeTurns.get(1), merged.updatedTranscript, "Борис", -1L, false, true);
        assertNotNull(single);
        assertFalse(single.canRenameAll);
        assertTrue("Single-turn new speaker must request async slice embedding",
                single.needAsyncSliceEmbedding);
        assertTrue(single.updatedTranscript.contains("**Борис:** Добрый день."));

        // 3. Slice voiceprint callback enriches Борис in speakersJson and saves profile.
        assertTrue(h.session.applyExtractedSliceVoiceprint("Борис", -1L, new float[]{0.9f, 0.8f}));
        List<SpeakerMatcher.RecordingSpeaker> afterSlice =
                SpeakerMatcher.decodeRecordingSpeakers(h.session.getEntry().speakersJson);
        SpeakerMatcher.RecordingSpeaker boris = null;
        for (SpeakerMatcher.RecordingSpeaker sp : afterSlice) {
            if ("Борис".equals(sp.name)) boris = sp;
        }
        assertNotNull(boris);
        assertTrue(boris.confirmed);
        assertTrue(boris.embedding.length == 2);
        assertTrue(boris.matchedProfileId >= 500L);

        // 4. Resetting Анна back to generic unlinks profile and renames transcript cleanly.
        int annaIdx = -1;
        for (int i = 0; i < afterSlice.size(); i++) {
            if ("Анна".equals(afterSlice.get(i).name)) annaIdx = i;
        }
        assertTrue(annaIdx >= 0);
        RecordingDocumentSession.SpeakerResetResult reset = h.session.resetSpeakerToGeneric(
                afterSlice,
                TranscriptTurns.parse(single.updatedTranscript, 120_000L),
                annaIdx,
                single.updatedTranscript,
                "Спикер");
        assertNotNull(reset);
        assertEquals("Анна", reset.oldName);
        assertTrue(reset.genericLabel.startsWith("Спикер "));
        assertFalse(reset.updatedTranscript.contains("**Анна:**"));
        List<SpeakerMatcher.RecordingSpeaker> afterReset =
                SpeakerMatcher.decodeRecordingSpeakers(h.session.getEntry().speakersJson);
        SpeakerMatcher.RecordingSpeaker resetSpk = null;
        for (SpeakerMatcher.RecordingSpeaker sp : afterReset) {
            if (reset.genericLabel.equals(sp.name)) resetSpk = sp;
        }
        assertNotNull(resetSpk);
        assertFalse("Reset speaker must not be confirmed", resetSpk.confirmed);
        assertFalse("Reset speaker must not be autoMatched", resetSpk.autoMatched);
        assertEquals("Reset speaker must unlink Voice DB profile", -1L, resetSpk.matchedProfileId);
        assertEquals("", resetSpk.suggestedName);
        assertEquals(0f, resetSpk.matchConfidence, 0.0001f);

        // 5. Atomic write failure (speakerWriteSucceeds = false) leaves BOTH body and speakersJson
        //    unchanged in DB AND leaves caller's speaker list unmutated; retry succeeds cleanly (R2-1).
        String bodyBeforeFail = h.store.entry.body;
        String speakersBeforeFail = h.store.entry.speakersJson;
        String persistedBeforeFail = h.session.getLastPersistedTranscript();
        List<SpeakerMatcher.RecordingSpeaker> resetCandidateList =
                SpeakerMatcher.decodeRecordingSpeakers(speakersBeforeFail);
        String originalFirstSpeaker = resetCandidateList.get(0).name;
        h.store.speakerWriteSucceeds = false;
        assertNull("Failed atomic write on resetSpeakerToGeneric must return null",
                h.session.resetSpeakerToGeneric(
                        resetCandidateList,
                        TranscriptTurns.parse(reset.updatedTranscript, 120_000L),
                        0, reset.updatedTranscript, "Спикер"));
        assertEquals("Caller speaker list must not be mutated on failed reset",
                originalFirstSpeaker, resetCandidateList.get(0).name);
        assertEquals("Store body must stay unchanged on atomic write failure",
                bodyBeforeFail, h.store.entry.body);
        assertEquals("Store speakersJson must stay unchanged on atomic write failure",
                speakersBeforeFail, h.store.entry.speakersJson);
        assertEquals("lastPersistedTranscript must stay unchanged on atomic write failure",
                persistedBeforeFail, h.session.getLastPersistedTranscript());

        List<SpeakerMatcher.RecordingSpeaker> failedCopy =
                SpeakerMatcher.decodeRecordingSpeakers(speakersBeforeFail);
        failedCopy.get(0).name = "Елена";
        assertFalse(h.session.applySpeakerRename(
                SpeakerMatcher.renameSpeakerInTranscript(reset.updatedTranscript, originalFirstSpeaker, "Елена"),
                failedCopy));
        assertEquals(bodyBeforeFail, h.store.entry.body);
        assertEquals(speakersBeforeFail, h.store.entry.speakersJson);
        assertEquals(persistedBeforeFail, h.session.getLastPersistedTranscript());

        h.store.speakerWriteSucceeds = true;
        List<SpeakerMatcher.RecordingSpeaker> reloadedAfterFail =
                SpeakerMatcher.decodeRecordingSpeakers(h.session.getEntry().speakersJson);
        assertEquals(originalFirstSpeaker, reloadedAfterFail.get(0).name);
        reloadedAfterFail.get(0).name = "Елена";
        String retryTranscript = SpeakerMatcher.renameSpeakerInTranscript(
                reset.updatedTranscript, originalFirstSpeaker, "Елена");
        assertTrue(h.session.applySpeakerRename(retryTranscript, reloadedAfterFail));
        assertTrue(h.session.getEntry().body.contains("**Елена:**"));
        assertTrue(h.session.getEntry().speakersJson.contains("Елена"));

        // 6. Active background ASR job blocks ALL THREE speaker mutations (R2-1).
        h.session.enqueueTranscription(TEST_MODEL, retryTranscript, "");
        List<TranscriptTurns.Turn> lockedTurns = TranscriptTurns.parse(retryTranscript, 120_000L);
        assertNull("Active ASR job must block applySpeakerAssignment",
                h.session.applySpeakerAssignment(lockedTurns.get(0), retryTranscript, "Ольга", -1L, true, false));
        assertFalse("Active ASR job must block applySpeakerRename",
                h.session.applySpeakerRename(retryTranscript, reloadedAfterFail));
        assertNull("Active ASR job must block resetSpeakerToGeneric",
                h.session.resetSpeakerToGeneric(reloadedAfterFail, lockedTurns, 0, retryTranscript, "Спикер"));
    }

    @Test
    public void aiSummaryConsentConflictOverwriteRevisionCheckAndStaleCancellation() {
        Harness h = new Harness(sampleEntry("Текст совещания", "", "", ""));

        // 1. NOT_CONFIGURED takes priority even if transcript is empty
        h.configured = false;
        assertEquals(RecordingDocumentSession.AiPrepareStatus.NOT_CONFIGURED,
                h.session.prepareAiSummary("Сделай итоги", "", "").status);

        // 2. Configured + empty transcript -> NEED_TRANSCRIPT
        h.configured = true;
        assertEquals(RecordingDocumentSession.AiPrepareStatus.NEED_TRANSCRIPT,
                h.session.prepareAiSummary("Сделай итоги", "   ", "").status);

        // 3. No consent yet -> NEEDS_CONSENT; confirming authorizes
        h.hasRecordingConsent = false;
        RecordingDocumentSession.AiPrepareResult needConsent =
                h.session.prepareAiSummary("Сделай итоги", "Текст совещания", "");
        assertEquals(RecordingDocumentSession.AiPrepareStatus.NEEDS_CONSENT, needConsent.status);
        assertNotNull(needConsent.consentCheck);
        PostProcessor.Config config = h.session.confirmAiConsent(needConsent.consentCheck);
        assertNotNull(config);

        // 4. Happy path with empty prior summary -> applies directly and extracts tasks
        List<String> events = new ArrayList<>();
        String[] liveEditorSummary = {""};
        RecordingDocumentSession.AiCallbacks cb = new RecordingDocumentSession.AiCallbacks() {
            @Override public boolean isUiDestroyed() { return false; }
            @Override public String getLiveSummaryEditorText() { return liveEditorSummary[0]; }
            @Override public void onAiStarted() { events.add("started"); }
            @Override public void onAiFinishedUi() { events.add("finishedUi"); }
            @Override public void onAiError(String error, int timeoutMs) { events.add("error:" + error); }
            @Override public void onAiConflict(String cur, String ai, String tpl) { events.add("conflict"); }
            @Override public void onAiConfirmOverwrite(String prior, String ai, String tpl, int rev) {
                events.add("confirmOverwrite:" + rev);
            }
            @Override public void onAiApplied(String synced) {
                liveEditorSummary[0] = synced;
                events.add("applied");
            }
            @Override public void onAiSaveFailed() { events.add("saveFailed"); }
            @Override public void onAiConsentAborted() { events.add("consentAborted"); }
        };

        h.session.executeAiSummary("Встреча", "Текст совещания", "", config, cb);
        assertTrue(h.session.isAiRunning());
        h.drainGatewayWork();
        assertFalse(h.session.isAiRunning());
        assertTrue(events.contains("applied"));
        assertTrue(h.session.getEntry().tasksJson.contains("Отправить макет"));

        // 5. Existing non-empty summary triggers overwrite confirmation instead of silent overwrite
        events.clear();
        h.nextAiResult = OpenAiCompatibleClient.Result.ok("Совершенно новая сводка");
        RecordingDocumentSession.AiPrepareResult prep2 =
                h.session.prepareAiSummary("Сделай итоги", "Текст совещания", liveEditorSummary[0]);
        assertEquals(RecordingDocumentSession.AiPrepareStatus.AUTHORIZED, prep2.status);
        h.session.executeAiSummary("Встреча", "Текст совещания", liveEditorSummary[0], prep2.authorizedConfig, cb);
        h.drainGatewayWork();
        assertTrue(events.stream().anyMatch(e -> e.startsWith("confirmOverwrite:")));

        // 6. All three conflict conditions checked independently:
        //    (a) live editor summary changed during wait
        events.clear();
        RecordingDocumentSession.AiPrepareResult prep3 =
                h.session.prepareAiSummary("Сделай итоги", "Текст совещания", liveEditorSummary[0]);
        h.session.executeAiSummary("Встреча", "Текст совещания", liveEditorSummary[0], prep3.authorizedConfig, cb);
        liveEditorSummary[0] = "Пользователь вручную дописал итоги";
        h.drainGatewayWork();
        assertTrue("Manual summary edit during AI wait must trigger conflict",
                events.contains("conflict"));
        assertFalse(events.contains("applied"));

        //    (b) DB revision changed during wait (e.g. rename) while summary text stayed identical
        events.clear();
        RecordingDocumentSession.AiPrepareResult prepRev =
                h.session.prepareAiSummary("Сделай итоги", "Текст совещания", liveEditorSummary[0]);
        h.session.executeAiSummary("Встреча", "Текст совещания", liveEditorSummary[0], prepRev.authorizedConfig, cb);
        h.store.updateTitle(42L, "Новое название");
        h.drainGatewayWork();
        assertTrue("DB revision change during AI wait must trigger conflict",
                events.contains("conflict"));

        //    (c) DB body changed during wait WHILE revision stayed identical (R2-3)
        events.clear();
        RecordingDocumentSession.AiPrepareResult prepBody =
                h.session.prepareAiSummary("Сделай итоги", "Текст совещания", liveEditorSummary[0]);
        h.session.executeAiSummary("Встреча", "Текст совещания", liveEditorSummary[0], prepBody.authorizedConfig, cb);
        JournalEntry curBeforeBodySwap = h.store.entry;
        h.store.entry = new JournalEntry(
                curBeforeBodySwap.id, curBeforeBodySwap.kind, curBeforeBodySwap.title,
                "Другая расшифровка", curBeforeBodySwap.summary, curBeforeBodySwap.summaryTemplate,
                curBeforeBodySwap.audioPath, curBeforeBodySwap.audioSizeBytes, curBeforeBodySwap.durationMs,
                curBeforeBodySwap.langA, curBeforeBodySwap.langB, curBeforeBodySwap.modelName,
                curBeforeBodySwap.turnCount, curBeforeBodySwap.turnsJson,
                curBeforeBodySwap.marksJson, curBeforeBodySwap.speakersJson,
                curBeforeBodySwap.createdAt, curBeforeBodySwap.updatedAt,
                curBeforeBodySwap.revision, curBeforeBodySwap.hasExplicitTitle,
                curBeforeBodySwap.deletedAt, curBeforeBodySwap.deleteDeadlineAt,
                curBeforeBodySwap.tasksJson, curBeforeBodySwap.peaksJson);
        h.drainGatewayWork();
        assertTrue("Transcript body change with unchanged revision must still trigger conflict",
                events.contains("conflict"));

        //    (d) Consent withdrawn in flight drops response silently without conflict or apply
        events.clear();
        RecordingDocumentSession.AiPrepareResult prepRevoke =
                h.session.prepareAiSummary("Сделай итоги", "Другая расшифровка", liveEditorSummary[0]);
        h.session.executeAiSummary("Встреча", "Другая расшифровка", liveEditorSummary[0], prepRevoke.authorizedConfig, cb);
        h.globalRevocationEpoch = 2L;
        h.drainGatewayWork();
        assertFalse("Withdrawn consent in flight must never apply summary", events.contains("applied"));
        assertFalse("Withdrawn consent in flight must never show conflict", events.contains("conflict"));
        assertFalse("Withdrawn consent in flight must never ask overwrite",
                events.stream().anyMatch(e -> e.startsWith("confirmOverwrite:")));

        // 7. Cancel request #A + start request #B with direct callback capture (F3):
        //    invoking the REAL production callback of A after B started must NOT clear B's aiTask!
        h.globalRevocationEpoch = 1L;
        List<PostProcessor.Callback> capturedCallbacks = new ArrayList<>();
        AiExecutionGateway gwForRace = new AiExecutionGateway(
                new AiExecutionGateway.Transport() {
                    @Override public OpenAiCompatibleClient.Result complete(
                            String e, String m, String k, String p, int t, ModelParams mp,
                            boolean r, boolean o, OpenAiCompatibleClient.ConnectionSink s) {
                        return OpenAiCompatibleClient.Result.ok("unused");
                    }
                    @Override public OpenAiCompatibleClient.Models listModels(
                            String e, String k, int t, OpenAiCompatibleClient.ConnectionSink s) {
                        return OpenAiCompatibleClient.Models.ok(Collections.emptyList());
                    }
                    @Override public void abortAsync(java.net.HttpURLConnection c) {}
                },
                new AiExecutionGateway.SettingsStore() {
                    @Override public boolean isConfigured() { return true; }
                    @Override public String getEndpoint() { return "https://example.invalid/v1/chat/completions"; }
                    @Override public String getModel() { return "model"; }
                    @Override public String getDisplayHost() { return "example.invalid"; }
                    @Override public String getRecipientKey() { return "example.invalid|model"; }
                    @Override public String getApiKeyFor(String e) { return "key"; }
                    @Override public int getTimeoutMs() { return 15_000; }
                    @Override public ModelParams getModelParams(String e, String m) { return new ModelParams(); }
                    @Override public String getDefaultPrompt() { return "p ${output}"; }
                    @Override public String getPromptForVariantIndex(int v) { return "p ${output}"; }
                    @Override public String getGlossaryPrefix() { return ""; }
                    @Override public int getGlossaryCount() { return 0; }
                    @Override public boolean isRevocationUnsettled() { return false; }
                    @Override public long getGlobalRevocationEpoch() { return 1L; }
                    @Override public long getConsentEpoch() { return 1L; }
                    @Override public boolean isKeyboardProcessingEnabled() { return true; }
                    @Override public boolean isTranslationFeatureEnabled() { return false; }
                    @Override public long getTranslationEpoch() { return 1L; }
                    @Override public String getSelectedTranslationLanguage() { return ""; }
                    @Override public boolean hasScopeConsent(AiExecutionGateway.ConsentScope sc, String rk) {
                        return sc == AiExecutionGateway.ConsentScope.RECORDING_AI && "example.invalid|model".equals(rk);
                    }
                    @Override public boolean recordScopeConsent(AiExecutionGateway.ConsentScope sc, String rk) {
                        return true;
                    }
                },
                Runnable::run, watchdog, Runnable::run, System::currentTimeMillis);
        FakeDocumentStore raceStore = new FakeDocumentStore(sampleEntry("Текст", "", "", ""));
        RecordingDocumentSession raceSession = new RecordingDocumentSession(
                42L, raceStore, new FakeJobBridge(), gwForRace,
                (text, cfg, force, tr, callback) -> {
                    capturedCallbacks.add(callback);
                    return new PostProcessor.Task();
                });
        raceSession.reload();
        List<String> raceEvents = new ArrayList<>();
        RecordingDocumentSession.AiCallbacks raceCb = new RecordingDocumentSession.AiCallbacks() {
            @Override public boolean isUiDestroyed() { return false; }
            @Override public String getLiveSummaryEditorText() { return ""; }
            @Override public void onAiStarted() { raceEvents.add("started"); }
            @Override public void onAiFinishedUi() { raceEvents.add("finishedUi"); }
            @Override public void onAiError(String error, int timeoutMs) { raceEvents.add("error"); }
            @Override public void onAiConflict(String cur, String ai, String tpl) { raceEvents.add("conflict"); }
            @Override public void onAiConfirmOverwrite(String p, String a, String t, int r) { raceEvents.add("confirm"); }
            @Override public void onAiApplied(String synced) { raceEvents.add("applied:" + synced); }
            @Override public void onAiSaveFailed() { raceEvents.add("saveFailed"); }
            @Override public void onAiConsentAborted() { raceEvents.add("aborted"); }
        };

        RecordingDocumentSession.AiPrepareResult pA = raceSession.prepareAiSummary("Инструкция", "Текст", "");
        raceSession.executeAiSummary("A", "Текст", "", pA.authorizedConfig, raceCb);
        assertTrue(raceSession.cancelAiSummary());
        RecordingDocumentSession.AiPrepareResult pB = raceSession.prepareAiSummary("Инструкция", "Текст", "");
        raceSession.executeAiSummary("B", "Текст", "", pB.authorizedConfig, raceCb);
        assertEquals(2, capturedCallbacks.size());
        raceEvents.clear();

        // Invoke production callback of cancelled request A while B is still in flight
        capturedCallbacks.get(0).onResult("Устаревший ответ A", null);
        assertTrue("Late production callback of cancelled A must NOT clear B's aiTask",
                raceSession.isAiRunning());
        assertTrue("Cancelled A must emit zero UI events", raceEvents.isEmpty());

        // Now B completes cleanly
        capturedCallbacks.get(1).onResult("Актуальный ответ B", null);
        assertFalse(raceSession.isAiRunning());
        assertTrue(raceEvents.contains("applied:Актуальный ответ B"));

        // 8. Revision mismatch on applyAiSummaryResult fails cleanly without updating lastPersistedSummary
        String beforeMismatch = h.session.getLastPersistedSummary();
        assertNull(h.session.applyAiSummaryResult("Не применится", "Встреча", 999));
        assertEquals(beforeMismatch, h.session.getLastPersistedSummary());
    }

    @Test
    public void taskToggleStructuredPreviewSearchIndexAndSelectiveExport() {
        String marksJson = RecorderMark.encodeList(Collections.singletonList(
                new RecorderMark(18_000L, "Важное решение")));
        String transcript = "[00:00] **Анна:** Проверим смету.\n\n[00:18] **Борис:** Отправлю отчёт.";
        String summary = "## Итоги\nСогласовали план.\n\n## Задачи\n- [ ] [00:18] Отправить отчёт";

        JournalEntry e = new JournalEntry(
                42L, JournalEntry.KIND_RECORDING, "Планёрка",
                transcript, summary, "Встреча",
                "rec_42.wav", 2048L, 60_000L,
                "", "", "GigaAM",
                0, "", marksJson, "",
                1000L, 2000L, 1, true, 0L, 0L, "", "");
        Harness h = new Harness(e);

        // Structured preview strips checklist when prose exists, preserves checklist-only summary
        String strippedPreview = h.session.summaryForStructuredPreview(summary);
        assertTrue(strippedPreview.contains("Согласовали план."));
        assertFalse(strippedPreview.contains("Отправить отчёт"));
        String checklistOnly = "## Задачи\n- [ ] Одна задача";
        assertEquals(checklistOnly, h.session.summaryForStructuredPreview(checklistOnly));

        // Task toggle updates tasksJson and syncs checkmark in Markdown
        List<RecordingTasks.TaskItem> tasks = h.session.resolveEffectiveTasks(summary);
        assertEquals(1, tasks.size());
        RecordingDocumentSession.TaskToggleResult toggle =
                h.session.toggleTask(tasks, tasks.get(0).id, summary);
        assertTrue(toggle.saved);
        assertTrue(toggle.syncedSummary.contains("- [x]"));

        // Cross-section search finds matches in turns (body), summary, and tasks
        List<TranscriptTurns.Turn> turns = TranscriptTurns.parse(transcript, 60_000L);
        RecordingDocumentSession.SearchIndex idx = h.session.buildSearchIndex(
                "отчёт", false, turns, true, transcript, strippedPreview, toggle.syncedSummary);
        assertEquals(1, idx.transcriptMatches);
        assertEquals(0, idx.summaryMatches);
        assertEquals(1, idx.taskMatches);
        assertEquals(2, idx.hits.size());

        // Selective export: with marks vs without marks
        RecordingDocumentSession.ExportLabels labels = new RecordingDocumentSession.ExportLabels(
                "Сводка", "Задачи", "Метки", "Текст");
        String withMarks = h.session.composeSelectiveExport(
                "Планёрка", transcript, toggle.syncedSummary, true, true, true, true, labels);
        assertTrue(withMarks.contains("# Планёрка"));
        assertTrue(withMarks.contains("## Метки"));
        assertTrue(withMarks.contains("Важное решение"));
        assertTrue(withMarks.contains("**Анна:**"));
        assertTrue(withMarks.contains("[00:18] Отправить отчёт"));

        String withoutMarks = h.session.composeSelectiveExport(
                "Планёрка", transcript, toggle.syncedSummary, true, true, true, false, labels);
        assertFalse(withoutMarks.contains("## Метки"));
        assertFalse(withoutMarks.contains("**Анна:**"));
        assertFalse(withoutMarks.contains("[00:18]"));
        assertTrue(withoutMarks.contains("Проверим смету."));
        assertTrue(withoutMarks.contains("- [x] Отправить отчёт"));

        // Active-tab export formats title + current tab body across all 3 tabs
        assertEquals("Планёрка\n\n" + transcript,
                h.session.composeActiveExportText("Планёрка", RecordingDocumentSession.TAB_TEXT,
                        transcript, toggle.syncedSummary));
        assertEquals("Планёрка\n\n" + toggle.syncedSummary,
                h.session.composeActiveExportText("Планёрка", RecordingDocumentSession.TAB_SUMMARY,
                        transcript, toggle.syncedSummary));
        assertEquals("Планёрка\n\n- [x] [00:18] Отправить отчёт",
                h.session.composeActiveExportText("Планёрка", RecordingDocumentSession.TAB_TASKS,
                        transcript, toggle.syncedSummary));
    }
}
