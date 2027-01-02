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
            if (entry == null || entry.id != id) return false;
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
                    return hasRecordingConsent && recipientKey.equals(expectedRecipient);
                }
                @Override public boolean recordScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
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

        // 5. Soft-deleted recording skips all persistence
        h.session.setDeleted(true);
        assertTrue(h.session.persistEditsIfChanged("x", "y"));
        assertEquals(sumBefore + 1, h.store.summaryWriteCalls);
    }

    @Test
    public void jobSnapshotReconciliationHandlesSupersededInterruptedCompletedCancelledAndFailed() {
        Harness h = new Harness(sampleEntry("Старый текст", "Старая сводка", "", ""));

        String jobId = h.session.enqueueTranscription(TEST_MODEL, "Старый текст", "Старая сводка");
        assertEquals("job-1", jobId);
        assertTrue(h.session.isTranscriptionRunning());

        // Late terminal event from an older superseded job must be ignored while job-1 is active.
        RecordingDocumentSession.JobUpdateResult late = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-0", 42L, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", ""),
                "Старая сводка");
        assertEquals(RecordingDocumentSession.JobOutcome.IGNORED, late.outcome);
        assertEquals("job-1", h.session.getActiveJobId());

        // Interrupted status clears activeJobId so manual edits become saveable again.
        RecordingDocumentSession.JobUpdateResult interrupted = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-1", 42L, JournalStore.BackgroundJob.STATUS_INTERRUPTED, 0, 0, "", ""),
                "Старая сводка");
        assertEquals(RecordingDocumentSession.JobOutcome.INTERRUPTED, interrupted.outcome);
        assertFalse(h.session.isTranscriptionRunning());
        assertEquals("job-1", h.session.getInterruptedJobId());

        // Cancelled job restores pre-retranscribe transcript and clears finished snapshot.
        h.session.enqueueTranscription(TEST_MODEL, "Текст до повторной расшифровки", "Старая сводка");
        RecordingDocumentSession.JobUpdateResult cancelled = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-2", 42L, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "", ""),
                "Старая сводка");
        assertEquals(RecordingDocumentSession.JobOutcome.CANCELLED, cancelled.outcome);
        assertEquals("Текст до повторной расшифровки", cancelled.restoredTranscript);
        assertEquals(1, h.jobs.clearCalls);

        // Completed job preserves unsaved manual summary edit even when SQLite write fails!
        h.session.enqueueTranscription(TEST_MODEL, "Текст до повторной расшифровки", "Старая сводка");
        h.store.updateRecordingTranscript(42L, null, "Новая расшифровка от ASR", "GigaAM");
        h.store.summaryWriteSucceeds = false;
        RecordingDocumentSession.JobUpdateResult completed = h.session.handleJobSnapshot(
                new VoxFlowJobQueue.JobSnapshot("job-3", 42L, JournalStore.BackgroundJob.STATUS_COMPLETED, 1, 1, "", ""),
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

        // 6. Conflict detection when user edits summary while request is in flight
        events.clear();
        RecordingDocumentSession.AiPrepareResult prep3 =
                h.session.prepareAiSummary("Сделай итоги", "Текст совещания", liveEditorSummary[0]);
        h.session.executeAiSummary("Встреча", "Текст совещания", liveEditorSummary[0], prep3.authorizedConfig, cb);
        liveEditorSummary[0] = "Пользователь вручную дописал итоги";
        h.drainGatewayWork();
        assertTrue("Manual edit during AI wait must trigger conflict instead of overwrite",
                events.contains("conflict"));
        assertFalse(events.contains("applied"));

        // 7. Cancel request #A + start request #B: late callback of #A must NOT clear #B's aiTask!
        events.clear();
        RecordingDocumentSession.AiPrepareResult prepA =
                h.session.prepareAiSummary("Сделай итоги", "Текст совещания", liveEditorSummary[0]);
        h.session.executeAiSummary("Встреча", "Текст совещания", liveEditorSummary[0], prepA.authorizedConfig, cb);
        Runnable staleWorkA = h.gatewayWork.remove(0);
        assertTrue(h.session.cancelAiSummary());

        RecordingDocumentSession.AiPrepareResult prepB =
                h.session.prepareAiSummary("Сделай итоги", "Текст совещания", liveEditorSummary[0]);
        h.session.executeAiSummary("Встреча", "Текст совещания", liveEditorSummary[0], prepB.authorizedConfig, cb);
        assertTrue(h.session.isAiRunning());

        // Run stale work from cancelled request A while B is still pending
        staleWorkA.run();
        assertTrue("Stale cancelled callback must not clear newer aiTask", h.session.isAiRunning());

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
    }
}
