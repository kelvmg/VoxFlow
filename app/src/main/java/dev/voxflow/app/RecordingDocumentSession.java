package dev.voxflow.app;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Deep, self-contained document session for a voice recording saved in
 * {@link JournalStore}.
 *
 * <p>Owns entry state, dirty-tracking and persistence for transcript, summary,
 * and structured tasks, background transcription snapshot reconciliation,
 * speaker diarization reassignment/merge/reset and voiceprint enrichment,
 * revision-checked AI summary workflows (consent, conflict detection,
 * overwrite confirmation), cross-section search indexing, and export
 * formatting behind narrow {@link DocumentStore} and {@link JobBridge}
 * adapters.
 */
final class RecordingDocumentSession {

    static final int TAB_TEXT = 0;
    static final int TAB_SUMMARY = 1;
    static final int TAB_TASKS = 2;

    static final int AI_SUMMARY_TIMEOUT_MS = 90_000;

    interface DocumentStore {
        @Nullable JournalEntry getById(long id);
        @Nullable File audioFileFor(JournalEntry entry);
        boolean updateRecordingTranscript(long id, @Nullable String title, String body, @Nullable String modelName);
        boolean updateRecordingSpeakers(long id, String speakersJson);
        boolean updateRecordingTranscriptAndSpeakers(long id, String body, String speakersJson);
        boolean updateSummaryWithTasks(long id, String summary, @Nullable String summaryTemplate, String tasksJson);
        boolean updateSummaryWithTasksIfRevisionMatches(long id, int expectedRevision,
                                                        String summary, @Nullable String summaryTemplate,
                                                        String tasksJson);
        boolean updateTitle(long id, String title);
        void deleteAudioOnly(long id);
        long upsertSpeakerProfile(long profileId, String name, float[] embedding);
    }

    interface JobBridge {
        @Nullable VoxFlowJobQueue.JobSnapshot getSnapshotForEntry(long entryId);
        String enqueueTranscription(long entryId, DialogueSettings.InstalledModel model, String languageTag);
        void cancelJob(String jobId);
        void cancelJobsForEntry(long entryId);
        void clearFinishedEntrySnapshot(long entryId);
    }

    interface AiRunner {
        PostProcessor.Task run(String text, PostProcessor.Config config,
                               boolean forceEnable, boolean allowTranslation,
                               PostProcessor.Callback callback);
    }

    interface AiCallbacks {
        boolean isUiDestroyed();
        String getLiveSummaryEditorText();
        void onAiStarted();
        void onAiFinishedUi();
        void onAiError(String error, int timeoutMs);
        void onAiConflict(String currentShown, String aiResult, String templateLabel);
        void onAiConfirmOverwrite(String priorSummary, String aiResult,
                                  String templateLabel, int expectedRevision);
        void onAiApplied(String syncedSummary);
        void onAiSaveFailed();
        void onAiConsentAborted();
    }

    static final class SearchHit {
        final int tab;
        final int itemIndex;
        final int charOffset;

        SearchHit(int tab, int itemIndex, int charOffset) {
            this.tab = tab;
            this.itemIndex = itemIndex;
            this.charOffset = charOffset;
        }
    }

    static final class SearchIndex {
        final List<SearchHit> hits;
        final int transcriptMatches;
        final int summaryMatches;
        final int taskMatches;

        SearchIndex(List<SearchHit> hits, int transcriptMatches, int summaryMatches, int taskMatches) {
            this.hits = hits;
            this.transcriptMatches = transcriptMatches;
            this.summaryMatches = summaryMatches;
            this.taskMatches = taskMatches;
        }
    }

    static final class ExportLabels {
        final String summaryHeader;
        final String tasksHeader;
        final String marksHeader;
        final String transcriptHeader;

        ExportLabels(String summaryHeader, String tasksHeader,
                     String marksHeader, String transcriptHeader) {
            this.summaryHeader = summaryHeader;
            this.tasksHeader = tasksHeader;
            this.marksHeader = marksHeader;
            this.transcriptHeader = transcriptHeader;
        }
    }

    enum JobOutcome {
        IGNORED,
        ACTIVE,
        INTERRUPTED,
        COMPLETED,
        CANCELLED,
        FAILED
    }

    static final class JobUpdateResult {
        final JobOutcome outcome;
        @Nullable final VoxFlowJobQueue.JobSnapshot snapshot;
        @Nullable final String preservedUnsavedSummary;
        final boolean summarySaveFailed;
        @Nullable final String restoredTranscript;
        final String errorMessage;

        private JobUpdateResult(JobOutcome outcome,
                                @Nullable VoxFlowJobQueue.JobSnapshot snapshot,
                                @Nullable String preservedUnsavedSummary,
                                boolean summarySaveFailed,
                                @Nullable String restoredTranscript,
                                @Nullable String errorMessage) {
            this.outcome = outcome;
            this.snapshot = snapshot;
            this.preservedUnsavedSummary = preservedUnsavedSummary;
            this.summarySaveFailed = summarySaveFailed;
            this.restoredTranscript = restoredTranscript;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
        }

        static JobUpdateResult ignored() {
            return new JobUpdateResult(JobOutcome.IGNORED, null, null, false, null, "");
        }

        static JobUpdateResult active(VoxFlowJobQueue.JobSnapshot snap) {
            return new JobUpdateResult(JobOutcome.ACTIVE, snap, null, false, null, "");
        }

        static JobUpdateResult interrupted(VoxFlowJobQueue.JobSnapshot snap) {
            return new JobUpdateResult(JobOutcome.INTERRUPTED, snap, null, false, null, "");
        }

        static JobUpdateResult completed(@Nullable String unsavedSummary, boolean summarySaveFailed) {
            return new JobUpdateResult(JobOutcome.COMPLETED, null, unsavedSummary, summarySaveFailed, null, "");
        }

        static JobUpdateResult cancelled(@Nullable String restoredTranscript) {
            return new JobUpdateResult(JobOutcome.CANCELLED, null, null, false, restoredTranscript, "");
        }

        static JobUpdateResult failed(@Nullable String restoredTranscript, String errorMessage) {
            return new JobUpdateResult(JobOutcome.FAILED, null, null, false, restoredTranscript, errorMessage);
        }
    }

    enum AiPrepareStatus {
        ALREADY_RUNNING,
        NOT_CONFIGURED,
        NEED_TRANSCRIPT,
        SAVE_FAILED,
        ENTRY_MISSING,
        AUTHORIZED,
        NEEDS_CONSENT
    }

    static final class AiPrepareResult {
        final AiPrepareStatus status;
        @Nullable final AiExecutionGateway.ConsentCheck consentCheck;
        @Nullable final PostProcessor.Config authorizedConfig;
        final String sourceText;
        final int marksCount;

        private AiPrepareResult(AiPrepareStatus status,
                                @Nullable AiExecutionGateway.ConsentCheck consentCheck,
                                @Nullable PostProcessor.Config authorizedConfig,
                                String sourceText,
                                int marksCount) {
            this.status = status;
            this.consentCheck = consentCheck;
            this.authorizedConfig = authorizedConfig;
            this.sourceText = sourceText;
            this.marksCount = marksCount;
        }

        static AiPrepareResult simple(AiPrepareStatus status) {
            return new AiPrepareResult(status, null, null, "", 0);
        }
    }

    static final class SpeakerAssignmentResult {
        final String updatedTranscript;
        final boolean canRenameAll;
        final String oldName;
        final String cleanName;
        final String timestampLabel;
        final boolean needAsyncSliceEmbedding;
        final long targetProfileId;

        SpeakerAssignmentResult(String updatedTranscript, boolean canRenameAll,
                                String oldName, String cleanName, String timestampLabel,
                                boolean needAsyncSliceEmbedding, long targetProfileId) {
            this.updatedTranscript = updatedTranscript;
            this.canRenameAll = canRenameAll;
            this.oldName = oldName;
            this.cleanName = cleanName;
            this.timestampLabel = timestampLabel;
            this.needAsyncSliceEmbedding = needAsyncSliceEmbedding;
            this.targetProfileId = targetProfileId;
        }
    }

    static final class SpeakerResetResult {
        final String oldName;
        final String genericLabel;
        final String updatedTranscript;

        SpeakerResetResult(String oldName, String genericLabel, String updatedTranscript) {
            this.oldName = oldName;
            this.genericLabel = genericLabel;
            this.updatedTranscript = updatedTranscript;
        }
    }

    static final class TaskToggleResult {
        final boolean saved;
        final String syncedSummary;

        TaskToggleResult(boolean saved, String syncedSummary) {
            this.saved = saved;
            this.syncedSummary = syncedSummary;
        }
    }

    private final long entryId;
    private final DocumentStore store;
    private final JobBridge jobs;
    private final AiExecutionGateway gateway;
    private final AiRunner aiRunner;

    @Nullable private JournalEntry entry;
    private boolean deleted = false;
    private String lastPersistedTranscript = "";
    private String lastPersistedSummary = "";

    @Nullable private String activeJobId = null;
    @Nullable private String interruptedJobId = null;
    @Nullable private String lastHandledTerminalJobId = null;
    @Nullable private String preRetranscribeTranscript = null;

    @Nullable private PostProcessor.Task aiTask = null;
    private long aiRequestSeq = 0L;

    RecordingDocumentSession(long entryId,
                             @NonNull DocumentStore store,
                             @NonNull JobBridge jobs,
                             @NonNull AiExecutionGateway gateway) {
        this(entryId, store, jobs, gateway, gateway::run);
    }

    RecordingDocumentSession(long entryId,
                             @NonNull DocumentStore store,
                             @NonNull JobBridge jobs,
                             @NonNull AiExecutionGateway gateway,
                             @NonNull AiRunner aiRunner) {
        this.entryId = entryId;
        this.store = store;
        this.jobs = jobs;
        this.gateway = gateway;
        this.aiRunner = aiRunner;
    }

    static RecordingDocumentSession createProduction(Context context, long entryId) {
        final Context appCtx = AiExecutionGateway.safeAppContext(context) != null
                ? AiExecutionGateway.safeAppContext(context) : context;
        DocumentStore prodStore = new DocumentStore() {
            @Override @Nullable public JournalEntry getById(long id) {
                return JournalStore.get(appCtx).getById(id);
            }
            @Override @Nullable public File audioFileFor(JournalEntry e) {
                return JournalStore.get(appCtx).audioFileFor(e);
            }
            @Override public boolean updateRecordingTranscript(long id, @Nullable String title,
                                                               String body, @Nullable String modelName) {
                return JournalStore.get(appCtx).updateRecordingTranscript(id, title, body, modelName);
            }
            @Override public boolean updateRecordingSpeakers(long id, String speakersJson) {
                return JournalStore.get(appCtx).updateRecordingSpeakers(id, speakersJson);
            }
            @Override public boolean updateRecordingTranscriptAndSpeakers(long id, String body, String speakersJson) {
                return JournalStore.get(appCtx).updateRecordingTranscriptAndSpeakers(id, body, speakersJson);
            }
            @Override public boolean updateSummaryWithTasks(long id, String summary,
                                                            @Nullable String summaryTemplate, String tasksJson) {
                return JournalStore.get(appCtx).updateSummaryWithTasks(id, summary, summaryTemplate, tasksJson);
            }
            @Override public boolean updateSummaryWithTasksIfRevisionMatches(
                    long id, int expectedRevision, String summary,
                    @Nullable String summaryTemplate, String tasksJson) {
                return JournalStore.get(appCtx).updateSummaryWithTasksIfRevisionMatches(
                        id, expectedRevision, summary, summaryTemplate, tasksJson);
            }
            @Override public boolean updateTitle(long id, String title) {
                return JournalStore.get(appCtx).updateTitle(id, title);
            }
            @Override public void deleteAudioOnly(long id) {
                JournalStore.get(appCtx).deleteAudioOnly(id);
            }
            @Override public long upsertSpeakerProfile(long profileId, String name, float[] embedding) {
                return JournalStore.get(appCtx).upsertSpeakerProfile(profileId, name, embedding);
            }
        };

        JobBridge prodJobs = new JobBridge() {
            @Override @Nullable public VoxFlowJobQueue.JobSnapshot getSnapshotForEntry(long id) {
                return VoxFlowJobQueue.getSnapshotForEntry(appCtx, id);
            }
            @Override public String enqueueTranscription(long id, DialogueSettings.InstalledModel model,
                                                         String languageTag) {
                return VoxFlowJobQueue.enqueueTranscription(appCtx, id, model, languageTag);
            }
            @Override public void cancelJob(String jobId) {
                VoxFlowJobQueue.cancelJob(appCtx, jobId);
            }
            @Override public void cancelJobsForEntry(long id) {
                VoxFlowJobQueue.cancelJobsForEntry(appCtx, id);
            }
            @Override public void clearFinishedEntrySnapshot(long id) {
                VoxFlowJobQueue.clearFinishedEntrySnapshot(id);
            }
        };

        return new RecordingDocumentSession(entryId, prodStore, prodJobs, AiExecutionGateway.forApp(appCtx));
    }

    // ---- Read-only state queries ----

    long getEntryId() { return entryId; }
    @Nullable JournalEntry getEntry() { return entry; }
    boolean isDeleted() { return deleted; }
    void setDeleted(boolean deleted) { this.deleted = deleted; }
    String getLastPersistedTranscript() { return lastPersistedTranscript; }
    String getLastPersistedSummary() { return lastPersistedSummary; }
    @Nullable String getActiveJobId() { return activeJobId; }
    @Nullable String getInterruptedJobId() { return interruptedJobId; }
    boolean isTranscriptionRunning() { return activeJobId != null; }
    boolean isAiRunning() { return aiTask != null; }

    boolean hasAudioFile() {
        File f = getAudioFile();
        return f != null && f.exists() && f.length() > 0L;
    }

    @Nullable
    File getAudioFile() {
        return entry == null ? null : store.audioFileFor(entry);
    }

    // ---- Reload & Persistence ----

    @Nullable
    JournalEntry reload() {
        entry = store.getById(entryId);
        if (entry != null) {
            lastPersistedTranscript = entry.body;
            lastPersistedSummary = entry.summary;
        }
        return entry;
    }

    @Nullable
    JournalEntry refreshEntry() {
        entry = store.getById(entryId);
        return entry;
    }

    boolean renameTitle(String nextTitle) {
        if (entry == null || nextTitle == null) return false;
        String clean = nextTitle.trim();
        if (clean.isEmpty()) return false;
        if (!store.updateTitle(entryId, clean)) return false;
        entry = store.getById(entryId);
        return true;
    }

    void deleteAudioOnly(String liveTranscript, String liveSummary) {
        cancelTranscription();
        persistEditsIfChanged(liveTranscript, liveSummary);
        store.deleteAudioOnly(entryId);
        entry = store.getById(entryId);
    }

    String syncTasksJsonForSummary(String summaryText) {
        long dur = entry == null ? 0L : entry.durationMs;
        List<RecordingTasks.TaskItem> parsed = RecordingTasks.parseFromMarkdown(summaryText, dur, null);
        if (!parsed.isEmpty()) {
            return RecordingTasks.encode(parsed);
        }
        // Distinguish explicit deletion of checklist items that previously existed in the summary
        // from manual edits of a summary that never contained checklist items (where prior tasksJson is preserved).
        List<RecordingTasks.TaskItem> prevParsed =
                RecordingTasks.parseFromMarkdown(lastPersistedSummary, dur, null);
        if (!prevParsed.isEmpty()) {
            return "[]";
        }
        return entry == null ? "" : entry.tasksJson;
    }

    boolean persistSummaryEditsOnly(String liveSummary) {
        if (deleted || entryId <= 0) return true;
        String currentSummary = liveSummary == null ? "" : liveSummary;
        if (!currentSummary.equals(lastPersistedSummary)) {
            String encodedTasks = syncTasksJsonForSummary(currentSummary);
            if (!store.updateSummaryWithTasks(entryId, currentSummary, null, encodedTasks)) {
                return false;
            }
            lastPersistedSummary = currentSummary;
            entry = store.getById(entryId);
        }
        return true;
    }

    boolean persistEditsIfChanged(String liveTranscript, String liveSummary) {
        if (deleted || entryId <= 0) return true;
        boolean changed = false;
        if (activeJobId == null) {
            String currentTranscript = liveTranscript == null ? "" : liveTranscript;
            if (!currentTranscript.equals(lastPersistedTranscript)) {
                if (!store.updateRecordingTranscript(entryId, null, currentTranscript, null)) {
                    return false;
                }
                lastPersistedTranscript = currentTranscript;
                changed = true;
            }
        }
        String currentSummary = liveSummary == null ? "" : liveSummary;
        if (!currentSummary.equals(lastPersistedSummary)) {
            String encodedTasks = syncTasksJsonForSummary(currentSummary);
            if (!store.updateSummaryWithTasks(entryId, currentSummary, null, encodedTasks)) {
                return false;
            }
            lastPersistedSummary = currentSummary;
            changed = true;
        }
        if (changed) {
            entry = store.getById(entryId);
        }
        return true;
    }

    // ---- Background transcription job reconciliation ----

    /**
     * Pulls the authoritative latest snapshot from the queue/SQLite (e.g. on
     * {@code onStart}/{@code onResume}). Unlike listener notifications, an
     * authoritative queue snapshot always reconciles a stale {@code activeJobId}
     * even if the job was superseded while the screen was stopped.
     */
    JobUpdateResult syncJobSnapshot(String liveSummary) {
        VoxFlowJobQueue.JobSnapshot snap = jobs.getSnapshotForEntry(entryId);
        if (snap == null) return JobUpdateResult.ignored();
        return applyAuthoritativeJobSnapshot(snap, liveSummary);
    }

    /**
     * Handles an asynchronous listener push notification, ignoring late
     * terminal events from superseded jobs while a newer job is active.
     */
    JobUpdateResult handleJobSnapshot(@Nullable VoxFlowJobQueue.JobSnapshot snap, String liveSummary) {
        if (snap == null || snap.entryId != entryId) {
            return JobUpdateResult.ignored();
        }
        if (activeJobId != null && !activeJobId.equals(snap.jobId) && !snap.isActive()) {
            return JobUpdateResult.ignored();
        }
        return applyAuthoritativeJobSnapshot(snap, liveSummary);
    }

    private JobUpdateResult applyAuthoritativeJobSnapshot(@Nullable VoxFlowJobQueue.JobSnapshot snap,
                                                          String liveSummary) {
        if (snap == null || snap.entryId != entryId) {
            return JobUpdateResult.ignored();
        }
        // Once a jobId reaches a terminal state (COMPLETED / CANCELLED / FAILED), ignore
        // ANY subsequent snapshot for that same jobId — including late queued/running
        // notifications or duplicate terminal deliveries — so a finished job can never
        // re-lock the editor or overwrite a restored unsaved draft.
        if (snap.jobId != null && snap.jobId.equals(lastHandledTerminalJobId)) {
            return JobUpdateResult.ignored();
        }

        if (snap.isActive()) {
            activeJobId = snap.jobId;
            interruptedJobId = null;
            return JobUpdateResult.active(snap);
        }

        if (JournalStore.BackgroundJob.STATUS_INTERRUPTED.equals(snap.status)) {
            // Interrupted job is NOT active: keep activeJobId null so manual edits remain saveable.
            activeJobId = null;
            interruptedJobId = snap.jobId;
            return JobUpdateResult.interrupted(snap);
        }

        lastHandledTerminalJobId = snap.jobId;
        activeJobId = null;
        interruptedJobId = null;

        if (JournalStore.BackgroundJob.STATUS_COMPLETED.equals(snap.status)) {
            preRetranscribeTranscript = null;
            jobs.clearFinishedEntrySnapshot(entryId);
            boolean summarySaved = persistSummaryEditsOnly(liveSummary);
            String unsavedSummary = summarySaved ? null : (liveSummary == null ? "" : liveSummary);
            reload();
            return JobUpdateResult.completed(unsavedSummary, !summarySaved);
        }
        if (JournalStore.BackgroundJob.STATUS_CANCELLED.equals(snap.status)) {
            jobs.clearFinishedEntrySnapshot(entryId);
            String restored = resolveRestoredPreRetranscribeTranscript();
            return JobUpdateResult.cancelled(restored);
        }
        if (JournalStore.BackgroundJob.STATUS_FAILED.equals(snap.status)) {
            jobs.clearFinishedEntrySnapshot(entryId);
            String restored = resolveRestoredPreRetranscribeTranscript();
            return JobUpdateResult.failed(restored, snap.errorMessage);
        }
        return JobUpdateResult.ignored();
    }

    String enqueueTranscription(DialogueSettings.InstalledModel model,
                                String liveTranscript, String liveSummary) {
        persistEditsIfChanged(liveTranscript, liveSummary);
        preRetranscribeTranscript = liveTranscript != null ? liveTranscript : lastPersistedTranscript;
        activeJobId = jobs.enqueueTranscription(entryId, model, "");
        return activeJobId;
    }

    void cancelTranscription() {
        if (activeJobId != null) {
            jobs.cancelJob(activeJobId);
        } else {
            jobs.cancelJobsForEntry(entryId);
        }
    }

    @Nullable
    private String resolveRestoredPreRetranscribeTranscript() {
        String restored = preRetranscribeTranscript;
        preRetranscribeTranscript = null;
        if (restored != null) {
            // Keep lastPersistedTranscript aligned with what is actually stored in SQLite
            // so an unsaved manual draft restored after a failed pre-enqueue save stays dirty.
            return restored;
        }
        JournalEntry live = store.getById(entryId);
        if (live != null) {
            lastPersistedTranscript = live.body;
            return live.body;
        }
        return null;
    }

    // ---- Tasks & Summary Markdown sync ----

    List<RecordingTasks.TaskItem> resolveEffectiveTasks(@Nullable String liveSummary) {
        List<RecordingTasks.TaskItem> structured = RecordingTasks.decode(entry == null ? "" : entry.tasksJson);
        if (!structured.isEmpty()) return structured;
        if (liveSummary == null || liveSummary.trim().isEmpty()) return Collections.emptyList();
        long dur = entry == null ? 0L : entry.durationMs;
        return RecordingTasks.parseFromMarkdown(liveSummary, dur, null);
    }

    TaskToggleResult toggleTask(List<RecordingTasks.TaskItem> allTasks, String taskId,
                                @Nullable String liveSummary) {
        List<RecordingTasks.TaskItem> updated = RecordingTasks.toggleById(allTasks, taskId);
        String encoded = RecordingTasks.encode(updated);
        String currentSummary = liveSummary != null
                ? liveSummary : (entry == null ? "" : entry.summary);
        String syncedSummary = RecordingTasks.syncCheckmarksIntoMarkdown(currentSummary, updated);
        if (store.updateSummaryWithTasks(entryId, syncedSummary, null, encoded)) {
            lastPersistedSummary = syncedSummary;
            entry = store.getById(entryId);
            return new TaskToggleResult(true, syncedSummary);
        }
        return new TaskToggleResult(false, currentSummary);
    }

    boolean applySummaryPreviewCheckboxEdit(String updatedSummary) {
        long dur = entry == null ? 0L : entry.durationMs;
        List<RecordingTasks.TaskItem> syncedTasks =
                RecordingTasks.parseFromMarkdown(updatedSummary, dur, null);
        String encodedTasks = syncedTasks.isEmpty()
                ? (entry == null ? "" : entry.tasksJson)
                : RecordingTasks.encode(syncedTasks);
        if (store.updateSummaryWithTasks(entryId, updatedSummary, null, encodedTasks)) {
            lastPersistedSummary = updatedSummary;
            entry = store.getById(entryId);
            return true;
        }
        return false;
    }

    String summaryForStructuredPreview(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        long dur = entry == null ? 0L : entry.durationMs;
        List<RecordingTasks.TaskItem> tasks = RecordingTasks.parseFromMarkdown(raw, dur, null);
        if (tasks.isEmpty()) return raw;
        String stripped = RecordingExportDialog.stripChecklistFromSummary(raw).trim();
        return hasNonHeadingContent(stripped) ? stripped : raw;
    }

    static boolean hasNonHeadingContent(@Nullable String text) {
        if (text == null || text.isEmpty()) return false;
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                return true;
            }
        }
        return false;
    }

    // ---- Speaker reassignment, rename, reset, and slice voiceprint enrichment ----

    @Nullable
    SpeakerAssignmentResult applySpeakerAssignment(
            TranscriptTurns.Turn turn,
            String currentTranscript,
            String newSpeakerName,
            long matchedProfileId,
            boolean applyToAllOfOldSpeaker,
            boolean rememberVoice) {
        if (entry == null || activeJobId != null
                || newSpeakerName == null || newSpeakerName.trim().isEmpty()) return null;
        String cleanName = newSpeakerName.trim();
        boolean isGenericTarget = SpeakerMatcher.isGenericSpeakerName(cleanName);
        boolean effectiveRemember = rememberVoice && !isGenericTarget;
        String baseTranscript = currentTranscript == null ? "" : currentTranscript;
        String oldName = turn.hasSpeaker() ? turn.speakerName : "";
        boolean canRenameAll = applyToAllOfOldSpeaker && !oldName.isEmpty();

        String updatedTranscript = canRenameAll
                ? SpeakerMatcher.renameSpeakerInTranscript(baseTranscript, oldName, cleanName)
                : TranscriptTurns.replaceTurnSpeaker(baseTranscript, turn.index, cleanName);
        if (updatedTranscript.equals(baseTranscript)) return null;

        List<SpeakerMatcher.RecordingSpeaker> speakers =
                SpeakerMatcher.decodeRecordingSpeakers(entry.speakersJson);
        String normOld = TranscriptTurns.normalizeSpeakerKey(oldName);
        String normNew = TranscriptTurns.normalizeSpeakerKey(cleanName);
        boolean needAsyncSliceEmbedding = false;
        long targetProfileId = matchedProfileId;

        if (canRenameAll) {
            SpeakerMatcher.RecordingSpeaker oldSpk = null;
            SpeakerMatcher.RecordingSpeaker existingTargetSpk = null;
            for (SpeakerMatcher.RecordingSpeaker s : speakers) {
                if (s == null) continue;
                String k = TranscriptTurns.normalizeSpeakerKey(s.name);
                if (k.equals(normOld)) oldSpk = s;
                if (k.equals(normNew)) existingTargetSpk = s;
            }
            if (oldSpk != null) {
                float[] embToSave = oldSpk.embedding;
                if (existingTargetSpk != null && existingTargetSpk != oldSpk) {
                    if (targetProfileId <= 0L && existingTargetSpk.matchedProfileId > 0L) {
                        targetProfileId = existingTargetSpk.matchedProfileId;
                    }
                    if (effectiveRemember && embToSave.length > 0) {
                        long savedId = store.upsertSpeakerProfile(targetProfileId, cleanName, embToSave);
                        if (savedId > 0L) existingTargetSpk.matchedProfileId = savedId;
                    }
                    speakers.remove(oldSpk);
                } else {
                    oldSpk.name = cleanName;
                    oldSpk.confirmed = !isGenericTarget;
                    oldSpk.autoMatched = false;
                    if (isGenericTarget) {
                        oldSpk.matchedProfileId = -1L;
                        oldSpk.suggestedName = "";
                        oldSpk.matchConfidence = 0f;
                    }
                    if (targetProfileId <= 0L && cleanName.equalsIgnoreCase(oldSpk.suggestedName)) {
                        targetProfileId = oldSpk.matchedProfileId;
                    }
                    if (effectiveRemember) {
                        if (embToSave.length > 0) {
                            long savedId = store.upsertSpeakerProfile(targetProfileId, cleanName, embToSave);
                            if (savedId > 0L) oldSpk.matchedProfileId = savedId;
                        } else {
                            needAsyncSliceEmbedding = true;
                        }
                    } else if (targetProfileId > 0L) {
                        oldSpk.matchedProfileId = targetProfileId;
                    }
                }
            } else {
                SpeakerMatcher.RecordingSpeaker added =
                        new SpeakerMatcher.RecordingSpeaker(speakers.size(), cleanName, new float[0]);
                added.confirmed = !isGenericTarget;
                if (targetProfileId > 0L) added.matchedProfileId = targetProfileId;
                speakers.add(added);
                if (effectiveRemember) needAsyncSliceEmbedding = true;
            }
        } else {
            SpeakerMatcher.RecordingSpeaker targetSpk = null;
            for (SpeakerMatcher.RecordingSpeaker s : speakers) {
                if (s != null && TranscriptTurns.normalizeSpeakerKey(s.name).equals(normNew)) {
                    targetSpk = s;
                    break;
                }
            }
            if (targetSpk == null) {
                SpeakerMatcher.RecordingSpeaker added =
                        new SpeakerMatcher.RecordingSpeaker(speakers.size(), cleanName, new float[0]);
                added.confirmed = !isGenericTarget;
                if (targetProfileId > 0L) added.matchedProfileId = targetProfileId;
                speakers.add(added);
            } else {
                if (!isGenericTarget) {
                    targetSpk.confirmed = true;
                }
                if (targetProfileId > 0L && targetSpk.matchedProfileId <= 0L) {
                    targetSpk.matchedProfileId = targetProfileId;
                }
            }
            if (effectiveRemember) {
                needAsyncSliceEmbedding = true;
            }
        }

        if (!store.updateRecordingTranscriptAndSpeakers(
                entryId, updatedTranscript, SpeakerMatcher.encodeRecordingSpeakers(speakers))) {
            return null;
        }
        lastPersistedTranscript = updatedTranscript;
        entry = store.getById(entryId);
        String tsLabel = turn.hasTimestamp() ? turn.timestampLabel : "#" + (turn.index + 1);
        return new SpeakerAssignmentResult(
                updatedTranscript, canRenameAll, oldName, cleanName,
                tsLabel, needAsyncSliceEmbedding, targetProfileId);
    }

    boolean applySpeakerRename(String updatedTranscript,
                               List<SpeakerMatcher.RecordingSpeaker> updatedSpeakers) {
        if (activeJobId != null) return false;
        if (!store.updateRecordingTranscriptAndSpeakers(
                entryId, updatedTranscript, SpeakerMatcher.encodeRecordingSpeakers(updatedSpeakers))) {
            return false;
        }
        lastPersistedTranscript = updatedTranscript;
        entry = store.getById(entryId);
        return true;
    }

    @Nullable
    SpeakerResetResult resetSpeakerToGeneric(List<SpeakerMatcher.RecordingSpeaker> speakers,
                                             List<TranscriptTurns.Turn> parsedTurns,
                                             int pos,
                                             String currentTranscript,
                                             String defaultSpeakerPrefix) {
        if (entry == null || activeJobId != null || pos < 0 || pos >= speakers.size()) return null;
        SpeakerMatcher.RecordingSpeaker original = speakers.get(pos);
        String oldName = original.name;
        String genericLabel = SpeakerMatcher.nextAvailableGenericName(
                speakers, parsedTurns, defaultSpeakerPrefix, original.index);

        String base = currentTranscript == null ? "" : currentTranscript;
        String updatedTranscript = SpeakerMatcher.renameSpeakerInTranscript(base, oldName, genericLabel);

        // Build an isolated copy so a failed SQLite write never mutates the caller's list.
        List<SpeakerMatcher.RecordingSpeaker> nextSpeakers = new ArrayList<>(speakers.size());
        for (int i = 0; i < speakers.size(); i++) {
            SpeakerMatcher.RecordingSpeaker s = speakers.get(i);
            if (i == pos) {
                SpeakerMatcher.RecordingSpeaker reset =
                        new SpeakerMatcher.RecordingSpeaker(s.index, genericLabel, s.embedding);
                reset.confirmed = false;
                reset.autoMatched = false;
                reset.matchedProfileId = -1L;
                reset.suggestedName = "";
                reset.matchConfidence = 0f;
                nextSpeakers.add(reset);
            } else {
                nextSpeakers.add(s);
            }
        }
        if (!store.updateRecordingTranscriptAndSpeakers(
                entryId, updatedTranscript, SpeakerMatcher.encodeRecordingSpeakers(nextSpeakers))) {
            return null;
        }
        lastPersistedTranscript = updatedTranscript;
        entry = store.getById(entryId);
        return new SpeakerResetResult(oldName, genericLabel, updatedTranscript);
    }

    boolean applyExtractedSliceVoiceprint(String speakerName, long profileIdHint, float[] embedding) {
        if (deleted || embedding == null || embedding.length == 0) return false;
        long savedProfileId = store.upsertSpeakerProfile(profileIdHint, speakerName, embedding);
        JournalEntry latest = store.getById(entryId);
        if (latest == null) return false;
        List<SpeakerMatcher.RecordingSpeaker> list =
                SpeakerMatcher.decodeRecordingSpeakers(latest.speakersJson);
        String key = TranscriptTurns.normalizeSpeakerKey(speakerName);
        boolean updatedAny = false;
        for (int i = 0; i < list.size(); i++) {
            SpeakerMatcher.RecordingSpeaker s = list.get(i);
            if (s != null && TranscriptTurns.normalizeSpeakerKey(s.name).equals(key)) {
                SpeakerMatcher.RecordingSpeaker enriched = new SpeakerMatcher.RecordingSpeaker(
                        s.index, s.name, s.embedding.length > 0 ? s.embedding : embedding);
                enriched.confirmed = true;
                enriched.matchedProfileId = savedProfileId > 0L ? savedProfileId : s.matchedProfileId;
                enriched.suggestedName = s.suggestedName;
                enriched.matchConfidence = s.matchConfidence;
                list.set(i, enriched);
                updatedAny = true;
                break;
            }
        }
        if (updatedAny) {
            store.updateRecordingSpeakers(entryId, SpeakerMatcher.encodeRecordingSpeakers(list));
            entry = store.getById(entryId);
        }
        return true;
    }

    // ---- AI Summary workflow ----

    AiPrepareResult prepareAiSummary(String instruction, String liveTranscript, String liveSummary) {
        if (aiTask != null) {
            return AiPrepareResult.simple(AiPrepareStatus.ALREADY_RUNNING);
        }
        if (!gateway.isConfigured()) {
            return AiPrepareResult.simple(AiPrepareStatus.NOT_CONFIGURED);
        }
        String sourceText = liveTranscript == null ? "" : liveTranscript.trim();
        if (sourceText.isEmpty()) {
            return AiPrepareResult.simple(AiPrepareStatus.NEED_TRANSCRIPT);
        }
        if (!persistEditsIfChanged(liveTranscript, liveSummary)) {
            return AiPrepareResult.simple(AiPrepareStatus.SAVE_FAILED);
        }
        entry = store.getById(entryId);
        if (entry == null) {
            return AiPrepareResult.simple(AiPrepareStatus.ENTRY_MISSING);
        }

        List<RecorderMark> marks = RecorderMark.decodeList(entry.marksJson);
        String promptTemplate = JournalAiTemplates.buildPromptTemplate(instruction, marks);
        AiExecutionGateway.ConsentCheck check = gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.RECORDING_AI,
                promptTemplate, AI_SUMMARY_TIMEOUT_MS, true);
        if (check.isNotConfigured()) {
            return AiPrepareResult.simple(AiPrepareStatus.NOT_CONFIGURED);
        }
        if (check.isAuthorized()) {
            PostProcessor.Config config = gateway.authorizeExisting(check);
            return new AiPrepareResult(AiPrepareStatus.AUTHORIZED, check, config, sourceText, marks.size());
        }
        return new AiPrepareResult(AiPrepareStatus.NEEDS_CONSENT, check, null, sourceText, marks.size());
    }

    @Nullable
    PostProcessor.Config confirmAiConsent(AiExecutionGateway.ConsentCheck check) {
        return gateway.confirmAndAuthorize(check);
    }

    void executeAiSummary(String templateLabel,
                          String sourceText,
                          String priorSummaryRaw,
                          PostProcessor.Config config,
                          AiCallbacks callbacks) {
        if (aiTask != null || entry == null) return;
        if (gateway.isConsentWithdrawn(config)) {
            callbacks.onAiConsentAborted();
            return;
        }
        final int expectedRevision = entry.revision;
        final long reqId = ++aiRequestSeq;
        final String priorSummary = priorSummaryRaw == null ? "" : priorSummaryRaw.trim();

        callbacks.onAiStarted();
        aiTask = aiRunner.run(sourceText, config, true, true, (resultText, error) -> {
            if (reqId != aiRequestSeq) return;
            aiTask = null;
            if (callbacks.isUiDestroyed() || deleted) return;
            callbacks.onAiFinishedUi();

            JournalEntry live = store.getById(entryId);
            if (live == null || live.isDeleted() || gateway.isConsentWithdrawn(config)) {
                return;
            }
            if (error != null) {
                callbacks.onAiError(error, config.timeoutMs);
                return;
            }
            String cleaned = resultText == null ? "" : resultText.trim();
            String liveEditorSummary = callbacks.getLiveSummaryEditorText();
            if (liveEditorSummary == null) liveEditorSummary = "";
            liveEditorSummary = liveEditorSummary.trim();

            boolean changedDuringWait = (live.revision != expectedRevision)
                    || !liveEditorSummary.equals(priorSummary)
                    || !live.body.trim().equals(sourceText.trim());
            if (changedDuringWait) {
                String currentShown = !liveEditorSummary.isEmpty() ? liveEditorSummary : live.summary.trim();
                callbacks.onAiConflict(currentShown, cleaned, templateLabel);
                return;
            }
            if (!priorSummary.isEmpty() && !priorSummary.equals(cleaned)) {
                callbacks.onAiConfirmOverwrite(priorSummary, cleaned, templateLabel, expectedRevision);
            } else {
                String synced = applyAiSummaryResult(cleaned, templateLabel, expectedRevision);
                if (synced != null) {
                    callbacks.onAiApplied(synced);
                } else {
                    callbacks.onAiSaveFailed();
                }
            }
        });
    }

    @Nullable
    String applyAiSummaryResult(String cleaned, String templateLabel, int expectedRevision) {
        JournalEntry live = store.getById(entryId);
        if (live == null || live.isDeleted()) return null;
        List<RecordingTasks.TaskItem> existingTasks = RecordingTasks.decode(live.tasksJson);
        List<RecordingTasks.TaskItem> parsedTasks =
                RecordingTasks.parseFromMarkdown(cleaned, live.durationMs, existingTasks);
        String tasksJson = parsedTasks.isEmpty() ? live.tasksJson : RecordingTasks.encode(parsedTasks);
        String syncedSummary = parsedTasks.isEmpty()
                ? cleaned
                : RecordingTasks.syncCheckmarksIntoMarkdown(cleaned, parsedTasks);

        boolean ok = expectedRevision > 0
                ? store.updateSummaryWithTasksIfRevisionMatches(
                        entryId, expectedRevision, syncedSummary, templateLabel, tasksJson)
                : store.updateSummaryWithTasks(entryId, syncedSummary, templateLabel, tasksJson);
        if (!ok) {
            return null;
        }
        lastPersistedSummary = syncedSummary;
        entry = store.getById(entryId);
        return syncedSummary;
    }

    boolean cancelAiSummary() {
        if (aiTask != null) {
            aiRequestSeq++;
            aiTask.cancel();
            aiTask = null;
            return true;
        }
        return false;
    }

    // ---- Cross-section search indexing & export formatting ----

    SearchIndex buildSearchIndex(@Nullable String query,
                                 boolean editingTranscript,
                                 List<TranscriptTurns.Turn> parsedTurns,
                                 boolean hasCards,
                                 @Nullable String liveTranscript,
                                 @Nullable String visibleSummary,
                                 @Nullable String rawSummary) {
        if (query == null || query.trim().isEmpty()) {
            return new SearchIndex(Collections.emptyList(), 0, 0, 0);
        }
        String needle = query.trim().toLowerCase(Locale.ROOT);
        List<SearchHit> hits = new ArrayList<>();
        int trMatches = 0;

        if (!editingTranscript && parsedTurns != null && !parsedTurns.isEmpty() && hasCards) {
            for (int i = 0; i < parsedTurns.size(); i++) {
                TranscriptTurns.Turn t = parsedTurns.get(i);
                String timeHay = t.timestampLabel == null ? "" : t.timestampLabel.toLowerCase(Locale.ROOT);
                if (!timeHay.isEmpty() && timeHay.contains(needle)) {
                    hits.add(new SearchHit(TAB_TEXT, i, -1));
                    trMatches++;
                }
                String speakerHay = t.speakerName == null ? "" : t.speakerName.toLowerCase(Locale.ROOT);
                int spIdx = 0;
                while ((spIdx = speakerHay.indexOf(needle, spIdx)) >= 0) {
                    hits.add(new SearchHit(TAB_TEXT, i, -1));
                    trMatches++;
                    spIdx += needle.length();
                }
                String bodyHay = t.text == null ? "" : t.text.toLowerCase(Locale.ROOT);
                int idx = 0;
                while ((idx = bodyHay.indexOf(needle, idx)) >= 0) {
                    hits.add(new SearchHit(TAB_TEXT, i, idx));
                    trMatches++;
                    idx += needle.length();
                }
            }
        } else {
            String trText = liveTranscript == null ? "" : liveTranscript;
            String hay = trText.toLowerCase(Locale.ROOT);
            int idx = 0;
            while ((idx = hay.indexOf(needle, idx)) >= 0) {
                hits.add(new SearchHit(TAB_TEXT, -1, idx));
                trMatches++;
                idx += needle.length();
            }
        }

        String sumHay = (visibleSummary == null ? "" : visibleSummary).toLowerCase(Locale.ROOT);
        int sumMatches = 0;
        int sIdx = 0;
        while ((sIdx = sumHay.indexOf(needle, sIdx)) >= 0) {
            hits.add(new SearchHit(TAB_SUMMARY, -1, sIdx));
            sumMatches++;
            sIdx += needle.length();
        }

        List<RecordingTasks.TaskItem> tasks = resolveEffectiveTasks(rawSummary);
        int taskMatches = 0;
        for (int i = 0; i < tasks.size(); i++) {
            RecordingTasks.TaskItem taskItem = tasks.get(i);
            String display = taskItem.timeMs >= 0 ? cleanTaskText(taskItem.text) : taskItem.text;
            String hay = display.toLowerCase(Locale.ROOT);
            int tIdx = 0;
            boolean matchedTask = false;
            while ((tIdx = hay.indexOf(needle, tIdx)) >= 0) {
                hits.add(new SearchHit(TAB_TASKS, i, tIdx));
                taskMatches++;
                matchedTask = true;
                tIdx += needle.length();
            }
            if (!matchedTask && taskItem.timeMs >= 0) {
                String timeText = RecorderMark.formatTime(taskItem.timeMs).toLowerCase(Locale.ROOT);
                if (timeText.contains(needle)) {
                    hits.add(new SearchHit(TAB_TASKS, i, 0));
                    taskMatches++;
                }
            }
        }
        return new SearchIndex(hits, trMatches, sumMatches, taskMatches);
    }

    String composeActiveExportText(@Nullable String title, int activeTab,
                                   @Nullable String liveTranscript, @Nullable String liveSummary) {
        String cleanTitle = title == null ? "" : title.trim();
        String body;
        if (activeTab == TAB_SUMMARY) {
            body = liveSummary == null ? "" : liveSummary.trim();
        } else if (activeTab == TAB_TASKS) {
            body = formatTasksAsMarkdown(resolveEffectiveTasks(liveSummary), true);
        } else {
            body = liveTranscript == null ? "" : liveTranscript.trim();
        }
        if (body.isEmpty()) return cleanTitle;
        if (cleanTitle.isEmpty()) return body;
        return cleanTitle + "\n\n" + body;
    }

    String composeSelectiveExport(@Nullable String title,
                                  @Nullable String liveTranscript,
                                  @Nullable String liveSummary,
                                  boolean includeText,
                                  boolean includeSummary,
                                  boolean includeTasks,
                                  boolean includeMarks,
                                  ExportLabels labels) {
        StringBuilder sb = new StringBuilder();
        String cleanTitle = title == null ? "" : title.trim();
        if (!cleanTitle.isEmpty()) {
            sb.append("# ").append(cleanTitle).append("\n\n");
        }
        String rawSum = liveSummary == null ? "" : liveSummary.trim();
        if (includeSummary) {
            String sum = RecordingExportDialog.stripChecklistFromSummary(rawSum);
            if (!sum.isEmpty()) {
                sb.append("## ").append(labels.summaryHeader).append("\n\n")
                        .append(sum).append("\n\n");
            }
        }
        if (includeTasks) {
            List<RecordingTasks.TaskItem> tasks = resolveEffectiveTasks(rawSum);
            if (!tasks.isEmpty()) {
                sb.append("## ").append(labels.tasksHeader).append("\n\n")
                        .append(formatTasksAsMarkdown(tasks, includeMarks)).append("\n\n");
            }
        }
        if (includeMarks && entry != null) {
            List<RecorderMark> marks = RecorderMark.decodeList(entry.marksJson);
            if (!marks.isEmpty()) {
                sb.append("## ").append(labels.marksHeader).append("\n\n");
                for (RecorderMark m : marks) {
                    sb.append("- [").append(RecorderMark.formatTime(m.timeMs)).append("]");
                    if (m.label != null && !m.label.trim().isEmpty()) {
                        sb.append(' ').append(m.label.trim());
                    }
                    sb.append('\n');
                }
                sb.append('\n');
            }
        }
        if (includeText) {
            String tr = liveTranscript == null ? "" : liveTranscript.trim();
            if (!tr.isEmpty()) {
                if (!includeMarks) {
                    tr = RecordingExportDialog.stripMarksAndSpeakers(tr);
                }
                sb.append("## ").append(labels.transcriptHeader).append("\n\n")
                        .append(tr.trim()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    static String cleanTaskText(@Nullable String text) {
        if (text == null) return "";
        return text.replaceAll("\\s*\\[\\d{1,2}:\\d{2}(?::\\d{2})?]\\s*", " ")
                .replaceAll("\\s{2,}", " ")
                .trim();
    }

    static String formatTasksAsMarkdown(@Nullable List<RecordingTasks.TaskItem> tasks,
                                        boolean includeTimecodes) {
        StringBuilder sb = new StringBuilder();
        if (tasks == null) return "";
        for (RecordingTasks.TaskItem t : tasks) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(t.done ? "- [x]" : "- [ ]");
            String cleaned = cleanTaskText(t.text);
            if (includeTimecodes && t.timeMs >= 0) {
                sb.append(" [").append(RecorderMark.formatTime(t.timeMs)).append(']');
            }
            if (!cleaned.isEmpty()) {
                sb.append(' ').append(cleaned);
            }
        }
        return sb.toString();
    }
}
