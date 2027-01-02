package dev.voxflow.app;

import android.text.InputType;
import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Safety-net and regression tests for the behavior-preserving refactoring:
 * <ul>
 *   <li>Initial Phase 3 characterization tests (added before Batches 3, 4, 6a):
 *       {@link JournalStore} value types/pending-recovery JSON/job flags,
 *       {@link RecordingDetailActivity} selective-export sanitization helpers,
 *       {@link DeleteSlideController} and {@link EditorTarget} contracts.</li>
 *   <li>Direct JVM controller tests (added in Batch 6a and post-review hardening):
 *       {@link ImeVoiceBackspaceController} and {@link ImeEditActionExecutor}.</li>
 * </ul>
 */
public class RefactoringSafetyNetTest {

    @Test
    public void journalStorePendingRecordingSanitizesFileNameClampsNumbersAndRoundTripsJson() {
        JournalStore.PendingRecording item = new JournalStore.PendingRecording(
                "../../nested/rec_123.m4a",
                "  Запись встречи  ",
                -50L,
                -10L,
                "  GigaAM v4  ",
                "[{\"timeMs\":1000}]",
                "[0.1,0.5]");
        assertEquals("rec_123.m4a", item.audioFileName);
        assertEquals("Запись встречи", item.title);
        assertEquals(0L, item.audioSizeBytes);
        assertEquals(0L, item.durationMs);
        assertEquals("GigaAM v4", item.modelName);

        JournalStore.PendingRecording emptyFile = new JournalStore.PendingRecording(
                null, "ignored", 10L, 20L, "m", "", "");
        assertEquals("", emptyFile.audioFileName);

        String json = JournalStore.encodePendingRecordings(Arrays.asList(item, emptyFile, null));
        List<JournalStore.PendingRecording> decoded = JournalStore.decodePendingRecordings(json);
        assertEquals(1, decoded.size());
        assertEquals("rec_123.m4a", decoded.get(0).audioFileName);
        assertEquals("Запись встречи", decoded.get(0).title);
        assertEquals("GigaAM v4", decoded.get(0).modelName);
        assertEquals("[{\"timeMs\":1000}]", decoded.get(0).marksJson);
        assertEquals("[0.1,0.5]", decoded.get(0).peaksJson);

        assertTrue(JournalStore.decodePendingRecordings(null).isEmpty());
        assertTrue(JournalStore.decodePendingRecordings("   ").isEmpty());
        assertTrue(JournalStore.decodePendingRecordings("{broken json").isEmpty());
        assertEquals("[]", JournalStore.encodePendingRecordings(Collections.emptyList()));
    }

    @Test
    public void journalStoreBackgroundJobActiveInterruptedAndSaveDialogueResultContracts() {
        JournalStore.BackgroundJob queued = new JournalStore.BackgroundJob(
                "j1", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_QUEUED, 0, 1, "", "", 10L, 20L);
        JournalStore.BackgroundJob diarizing = new JournalStore.BackgroundJob(
                "j2", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_DIARIZING, 0, 1, "", "", 10L, 20L);
        JournalStore.BackgroundJob running = new JournalStore.BackgroundJob(
                "j3", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_RUNNING, 1, 2, "", "", 10L, 20L);
        JournalStore.BackgroundJob interrupted = new JournalStore.BackgroundJob(
                "j4", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_INTERRUPTED, 1, 2, "", "", 10L, 20L);
        JournalStore.BackgroundJob completed = new JournalStore.BackgroundJob(
                "j5", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_COMPLETED, 2, 2, "", "", 10L, 20L);
        JournalStore.BackgroundJob failed = new JournalStore.BackgroundJob(
                "j6", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_FAILED, 1, 2, "err", "", 10L, 20L);
        JournalStore.BackgroundJob cancelled = new JournalStore.BackgroundJob(
                "j7", JournalStore.BackgroundJob.KIND_TRANSCRIBE, 1L, "", 1, "",
                JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 2, "", "", 10L, 20L);

        assertTrue(queued.isActive());
        assertTrue(diarizing.isActive());
        assertTrue(running.isActive());
        assertFalse(interrupted.isActive());
        assertTrue(interrupted.isInterrupted());
        assertFalse(completed.isActive());
        assertFalse(failed.isActive());
        assertFalse(cancelled.isActive());

        assertTrue(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.SAVED, 5L).isOk());
        assertTrue(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.UPDATED, 5L).isOk());
        assertFalse(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.MISSING_ORIGINAL, -1L).isOk());
        assertFalse(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.REVISION_CONFLICT, -1L).isOk());
        assertFalse(new JournalStore.SaveDialogueResult(JournalStore.SaveDialogueStatus.WRITE_FAILED, -1L).isOk());
    }

    @Test
    public void recordingDetailStripChecklistPreservesFencesAndDropsEmptyTasksHeadings() {
        String input = "## Итоги\n"
                + "Договорились о релизе.\n\n"
                + "```markdown\n"
                + "- [ ] Не удалять чекбокс внутри блока кода\n"
                + "## Задачи\n"
                + "```\n\n"
                + "## Задачи\n"
                + "- [ ] Подготовить отчёт\n"
                + "- [x] Проверить тесты\n";
        String stripped = RecordingDetailActivity.stripChecklistFromSummary(input);
        assertTrue(stripped.contains("Договорились о релизе."));
        assertTrue(stripped.contains("- [ ] Не удалять чекбокс внутри блока кода"));
        assertFalse(stripped.contains("Подготовить отчёт"));
        assertFalse(stripped.contains("Проверить тесты"));
        // The trailing empty "## Задачи" heading outside the code fence must be removed
        assertFalse(stripped.endsWith("## Задачи"));

        // Non-empty Tasks heading (with non-checkbox prose) must be preserved
        String mixed = "## Tasks\nОбщий комментарий\n- [ ] Сделать X\n";
        String strippedMixed = RecordingDetailActivity.stripChecklistFromSummary(mixed);
        assertTrue(strippedMixed.contains("## Tasks"));
        assertTrue(strippedMixed.contains("Общий комментарий"));
        assertFalse(strippedMixed.contains("Сделать X"));

        assertEquals("", RecordingDetailActivity.stripChecklistFromSummary(null));
        assertEquals("", RecordingDetailActivity.stripChecklistFromSummary("   "));
    }

    @Test
    public void recordingDetailStripMarksAndSpeakersPreservesBoldEmphasisAndProseColons() {
        String transcript = "[00:05] **Анна:** Привет, начнём встречу.\n"
                + "[01:12:30] **Борис**: Сумма: 500 рублей.\n"
                + "[00:18] Виктор: Проверь https://example.org сегодня.\n"
                + "**Не** переносить дедлайн.\n"
                + "Итог: оставляем план как есть.";
        String stripped = RecordingDetailActivity.stripMarksAndSpeakers(transcript);
        String[] lines = stripped.split("\n");
        assertEquals(5, lines.length);
        assertEquals("Привет, начнём встречу.", lines[0]);
        assertEquals("Сумма: 500 рублей.", lines[1]);
        assertEquals("Проверь https://example.org сегодня.", lines[2]);
        assertEquals("**Не** переносить дедлайн.", lines[3]);
        assertEquals("Итог: оставляем план как есть.", lines[4]);

        assertEquals("", RecordingDetailActivity.stripMarksAndSpeakers(null));
    }

    @Test
    public void deleteSlideAndPasswordInputTypeContractsForImeControllers() {
        DeleteSlideController ctrl = new DeleteSlideController(20f, 28f, 14f, 10f);
        ctrl.onDown(300f, 500f);
        assertTrue(ctrl.isStill());
        assertTrue(ctrl.isTap());

        // Small jitter stays tap and 0 words
        assertEquals(0, ctrl.onMove(295f, 502f));
        assertTrue(ctrl.isTap());

        // Dragging left selects words monotonically; dragging back right cancels to 0
        int w1 = ctrl.onMove(270f, 500f);
        assertTrue("Dragging left past slop must select at least 1 word", w1 >= 1);
        assertFalse(ctrl.isStill());
        int w2 = ctrl.onMove(210f, 500f);
        assertTrue("Dragging further left must select more words", w2 > w1);
        assertEquals(0, ctrl.onMove(300f, 500f));

        // Password bitmask characterization
        assertTrue(EditorTarget.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
        assertTrue(EditorTarget.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        assertTrue(EditorTarget.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD));
        assertTrue(EditorTarget.isPasswordInputType(
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD));
        assertFalse(EditorTarget.isPasswordInputType(InputType.TYPE_CLASS_TEXT));
        assertFalse(EditorTarget.isPasswordInputType(InputType.TYPE_CLASS_NUMBER));
    }

    @Test
    public void voiceBackspaceControllerHandlesTapHoldRepeatSlideSessionAndCancel() {
        final List<String> events = new ArrayList<>();
        final List<Runnable> scheduled = new ArrayList<>();
        final boolean[] locked = { false };
        final boolean[] active = { true };
        final int[] session = { 10 };
        final boolean[] pressed = { false };

        ImeVoiceBackspaceController.Host host = new ImeVoiceBackspaceController.Host() {
            @Override public boolean isBottomBarLocked() { return locked[0]; }
            @Override public boolean isInputActive() { return active[0]; }
            @Override public int currentSession() { return session[0]; }
            @Override public void onNonSpaceInput() { events.add("nonSpace"); }
            @Override public void cancelBatchPostProcessingOnManualEdit() { events.add("cancelPost"); }
            @Override public void deleteBackward() { events.add("del"); }
            @Override public void onDeleteSlideSelect(int words) { events.add("select:" + words); }
            @Override public void onDeleteSlideCommit(int words) { events.add("commit:" + words); }
            @Override public void onDeleteSlideCancel() { events.add("slideCancel"); }
            @Override public void resetDeleteSlideState() { events.add("slideReset"); }
            @Override public void postDelayed(Runnable r, long delayMs) { scheduled.add(r); }
            @Override public void removeCallbacks(Runnable r) { scheduled.remove(r); }
            @Override public void hapticKeyTap() { }
            @Override public void hapticCursorTick() { }
            @Override public void setButtonPressed(boolean p) { pressed[0] = p; }
            @Override public boolean isButtonPressed() { return pressed[0]; }
            @Override public void paintDangerVisual() { events.add("danger"); }
            @Override public void resetNormalVisual() { events.add("normal"); }
        };

        ImeVoiceBackspaceController ctrl = new ImeVoiceBackspaceController(
                host, new DeleteSlideController(20f, 28f, 14f, 10f), 400L);

        // 1. Simple tap deletes one char
        ctrl.onDown(300f, 500f);
        assertEquals(1, scheduled.size());
        ctrl.onUp();
        assertTrue(events.contains("cancelPost"));
        assertTrue(events.contains("del"));
        assertTrue(scheduled.isEmpty());

        // 2. Hold timeout fires repeat, and subsequent onUp does NOT double-delete
        events.clear();
        ctrl.onDown(300f, 500f);
        Runnable hold = scheduled.remove(0);
        hold.run();
        assertEquals(1, scheduled.size());
        Runnable repeat = scheduled.remove(0);
        repeat.run();
        int delBeforeUp = Collections.frequency(events, "del");
        assertEquals(2, delBeforeUp);
        ctrl.onUp();
        assertEquals(2, Collections.frequency(events, "del"));

        // 3. Slide left selects words and commits on release
        events.clear();
        scheduled.clear();
        ctrl.onDown(300f, 500f);
        ctrl.onMove(250f, 500f);
        assertTrue(events.contains("danger"));
        assertTrue(events.stream().anyMatch(e -> e.startsWith("select:")));
        ctrl.onUp();
        assertTrue(events.stream().anyMatch(e -> e.startsWith("commit:")));

        // 4. Session switch mid-slide cancels without committing
        events.clear();
        ctrl.onDown(300f, 500f);
        ctrl.onMove(250f, 500f);
        session[0] = 11;
        ctrl.onUp();
        assertFalse(events.stream().anyMatch(e -> e.startsWith("commit:")));
        assertTrue(events.contains("slideCancel"));

        // 5. cancel(false) resets delete slide state without restoring old editor cursor
        events.clear();
        ctrl.onDown(300f, 500f);
        ctrl.onMove(250f, 500f);
        ctrl.cancel(false);
        assertTrue(events.contains("slideReset"));
        assertFalse(events.contains("slideCancel"));

        // 6. Bottom-bar lock aborts pending hold timeout, accessible click, and active repeat tick
        events.clear();
        scheduled.clear();
        ctrl.onDown(300f, 500f);
        Runnable lockedHold = scheduled.remove(0);
        locked[0] = true;
        lockedHold.run();
        assertFalse(events.contains("del"));
        ctrl.onAccessibleClick();
        assertFalse(events.contains("del"));
        ctrl.cancel(true);

        locked[0] = false;
        events.clear();
        scheduled.clear();
        ctrl.onDown(300f, 500f);
        scheduled.remove(0).run(); // starts repeat, 1st delete
        assertEquals(1, Collections.frequency(events, "del"));
        locked[0] = true;
        scheduled.remove(0).run(); // repeat tick sees isBottomBarLocked and cancels
        assertEquals(1, Collections.frequency(events, "del"));
        assertTrue(scheduled.isEmpty());

        // 7. Losing inputActive during repeat cancels the repeat loop
        locked[0] = false;
        events.clear();
        scheduled.clear();
        ctrl.onDown(300f, 500f);
        scheduled.remove(0).run(); // starts repeat, 1st delete
        assertEquals(1, Collections.frequency(events, "del"));
        active[0] = false;
        scheduled.remove(0).run(); // repeat tick sees !isInputActive and cancels
        assertEquals(1, Collections.frequency(events, "del"));
        assertTrue(scheduled.isEmpty());
        ctrl.onAccessibleClick();
        assertEquals(1, Collections.frequency(events, "del"));
    }

    @Test
    public void editActionExecutorEnforcesSessionPrivacySelectionAndDeleteWordFallback() {
        final List<String> opsLog = new ArrayList<>();
        final int[] session = { 7 };
        final boolean[] inputActive = { true };
        final boolean[] clipboardAllowed = { true };
        final CharSequence[] selectedText = { "" };
        final int[][] currentSelection = { new int[] { 5, 5 } };
        final ImeDeleteSlideSession.DeleteWordResult[] deleteWordResult = {
                ImeDeleteSlideSession.DeleteWordResult.DELETED
        };

        ImeEditActionExecutor.Host host = new ImeEditActionExecutor.Host() {
            @Override public int currentSession() { return session[0]; }
            @Override public boolean isInputActive() { return inputActive[0]; }
            @Override public boolean isClipboardAllowed() { return clipboardAllowed[0]; }
            @Override public void prepareForManualEdit() { opsLog.add("prepare"); }
            @Override public InputConnection getInputConnection() { return null; }
            @Override public void onClipboardMutated() { opsLog.add("clipRefresh"); }
            @Override public ImeDeleteSlideSession.DeleteWordResult deleteOneWord(InputConnection ic, int s) {
                opsLog.add("deleteOneWord:" + s);
                return deleteWordResult[0];
            }
            @Override public void deleteBackward() { opsLog.add("deleteBackward"); }
        };

        ImeEditActionExecutor.NavOps ops = new ImeEditActionExecutor.NavOps() {
            @Override public int[] readAbsoluteSelection() { return currentSelection[0]; }
            @Override public CharSequence getTextBeforeCursor(int n) { return "hello"; }
            @Override public CharSequence getSelectedText() { return selectedText[0]; }
            @Override public CharSequence getTextAfterCursor(int n) { return "world"; }
            @Override public boolean setSelection(int start, int end) {
                currentSelection[0] = new int[] { start, end };
                opsLog.add("setSel:" + start + "," + end);
                return true;
            }
            @Override public void dispatchNavKey(int keyCode, boolean withShift) {
                opsLog.add("key:" + keyCode + ":" + withShift);
            }
            @Override public void performContextMenuAction(int id) {
                opsLog.add("ctx:" + id);
            }
        };

        ImeEditActionExecutor executor = new ImeEditActionExecutor();

        // 1. Stale session is completely ignored
        executor.executeWithOps(ImeSheetController.EditAction.LEFT, false, 6, host, null, ops);
        assertTrue(opsLog.isEmpty());

        // 2. Empty selection skips both COPY and CUT
        executor.executeWithOps(ImeSheetController.EditAction.COPY, false, 7, host, null, ops);
        executor.executeWithOps(ImeSheetController.EditAction.CUT, false, 7, host, null, ops);
        assertFalse(opsLog.contains("ctx:" + android.R.id.copy));
        assertFalse(opsLog.contains("ctx:" + android.R.id.cut));
        assertFalse(opsLog.contains("clipRefresh"));

        // 3. Privacy mode blocks COPY/CUT/PASTE even when selection exists
        opsLog.clear();
        selectedText[0] = "secret";
        clipboardAllowed[0] = false;
        executor.executeWithOps(ImeSheetController.EditAction.COPY, false, 7, host, null, ops);
        executor.executeWithOps(ImeSheetController.EditAction.CUT, false, 7, host, null, ops);
        executor.executeWithOps(ImeSheetController.EditAction.PASTE, false, 7, host, null, ops);
        assertFalse(opsLog.stream().anyMatch(s -> s.startsWith("ctx:")));

        // 4. Allowed COPY refreshes clipboard
        opsLog.clear();
        clipboardAllowed[0] = true;
        executor.executeWithOps(ImeSheetController.EditAction.COPY, false, 7, host, null, ops);
        assertTrue(opsLog.contains("ctx:" + android.R.id.copy));
        assertTrue(opsLog.contains("clipRefresh"));

        // 5. Horizontal selection extends deterministically and preserves anchor
        opsLog.clear();
        selectedText[0] = "";
        currentSelection[0] = new int[] { 5, 5 };
        executor.executeWithOps(ImeSheetController.EditAction.RIGHT, true, 7, host, null, ops);
        assertArrayEquals(new int[] { 5, 6 }, currentSelection[0]);
        executor.executeWithOps(ImeSheetController.EditAction.RIGHT, true, 7, host, null, ops);
        assertArrayEquals(new int[] { 5, 7 }, currentSelection[0]);

        // 6. Vertical navigation uses Shift-bracketed DPAD key
        opsLog.clear();
        executor.executeWithOps(ImeSheetController.EditAction.DOWN, true, 7, host, null, ops);
        assertTrue(opsLog.contains("key:" + KeyEvent.KEYCODE_DPAD_DOWN + ":true"));

        // 7. DELETE_WORD falls back to deleteBackward ONLY on UNSUPPORTED, not ABORTED_MISMATCH
        opsLog.clear();
        deleteWordResult[0] = ImeDeleteSlideSession.DeleteWordResult.ABORTED_MISMATCH;
        executor.executeWithOps(ImeSheetController.EditAction.DELETE_WORD, false, 7, host, null, ops);
        assertTrue(opsLog.contains("deleteOneWord:7"));
        assertFalse(opsLog.contains("deleteBackward"));

        opsLog.clear();
        deleteWordResult[0] = ImeDeleteSlideSession.DeleteWordResult.UNSUPPORTED;
        executor.executeWithOps(ImeSheetController.EditAction.DELETE_WORD, false, 7, host, null, ops);
        assertTrue(opsLog.contains("deleteOneWord:7"));
        assertTrue(opsLog.contains("deleteBackward"));
    }

    @Test
    public void editActionExecutorCapturesInputConnectionOnceAndAbortsOnSessionChangeDuringPrepare() {
        InputConnection icFirst = (InputConnection) Proxy.newProxyInstance(
                InputConnection.class.getClassLoader(),
                new Class<?>[] { InputConnection.class },
                (proxy, method, args) -> {
                    Class<?> ret = method.getReturnType();
                    if (ret == boolean.class) return false;
                    if (ret == int.class) return 0;
                    return null;
                });
        InputConnection icSecond = (InputConnection) Proxy.newProxyInstance(
                InputConnection.class.getClassLoader(),
                new Class<?>[] { InputConnection.class },
                (proxy, method, args) -> {
                    Class<?> ret = method.getReturnType();
                    if (ret == boolean.class) return false;
                    if (ret == int.class) return 0;
                    return null;
                });

        final int[] session = { 12 };
        final boolean[] active = { true };
        final int[] icReadCount = { 0 };
        final InputConnection[] currentIc = { icFirst };
        final InputConnection[] capturedForDelete = { null };
        final int[] capturedSessionForDelete = { -1 };
        final boolean[] bumpSessionInPrepare = { false };
        final boolean[] swapIcInPrepare = { true };

        ImeEditActionExecutor.Host host = new ImeEditActionExecutor.Host() {
            @Override public int currentSession() { return session[0]; }
            @Override public boolean isInputActive() { return active[0]; }
            @Override public boolean isClipboardAllowed() { return true; }
            @Override public void prepareForManualEdit() {
                if (swapIcInPrepare[0]) {
                    currentIc[0] = icSecond;
                }
                if (bumpSessionInPrepare[0]) {
                    session[0]++;
                }
            }
            @Override public InputConnection getInputConnection() {
                icReadCount[0]++;
                return currentIc[0];
            }
            @Override public void onClipboardMutated() { }
            @Override public ImeDeleteSlideSession.DeleteWordResult deleteOneWord(InputConnection ic, int s) {
                capturedForDelete[0] = ic;
                capturedSessionForDelete[0] = s;
                return ImeDeleteSlideSession.DeleteWordResult.DELETED;
            }
            @Override public void deleteBackward() { }
        };

        ImeEditActionExecutor executor = new ImeEditActionExecutor();

        // 1. Production execute() reads InputConnection once and passes that exact instance to deleteOneWord
        executor.execute(ImeSheetController.EditAction.DELETE_WORD, false, 12, host);
        assertEquals(1, icReadCount[0]);
        assertSame(icFirst, capturedForDelete[0]);
        assertEquals(12, capturedSessionForDelete[0]);

        // 2. If editor session changes during prepareForManualEdit(), deleteOneWord is NOT invoked
        capturedForDelete[0] = null;
        capturedSessionForDelete[0] = -1;
        currentIc[0] = icFirst;
        bumpSessionInPrepare[0] = true;
        executor.execute(ImeSheetController.EditAction.DELETE_WORD, false, 12, host);
        assertEquals(null, capturedForDelete[0]);
        assertEquals(-1, capturedSessionForDelete[0]);
    }

    @Test
    public void postProcessingControllerEnforcesConsentStaleSeqRetryAndTranslationTransitions() {
        final List<String> log = new ArrayList<>();
        final int[] seq = { 1 };
        final int[] inputSession = { 3 };
        final int[] targetSession = { 3 };
        final boolean[] sensitive = { false };
        final boolean[] windowVisible = { true };
        final boolean[] consentWithdrawn = { false };
        final boolean[] retryServerAllowed = { true };
        final boolean[] batchValid = { true };
        final String[] committedText = { null };
        final PostProcessor.Config[] dictationConfig = { null };
        final List<Runnable> pendingWork = new ArrayList<>();
        final OpenAiCompatibleClient.Result[] nextStyleResult = { OpenAiCompatibleClient.Result.ok("ok") };
        final OpenAiCompatibleClient.Result[] nextTransResult = { OpenAiCompatibleClient.Result.ok("ok") };
        final int[] transportCalls = { 0 };

        InputConnection dummyIc = (InputConnection) Proxy.newProxyInstance(
                InputConnection.class.getClassLoader(),
                new Class<?>[] { InputConnection.class },
                (proxy, method, args) -> {
                    Class<?> ret = method.getReturnType();
                    if (ret == boolean.class) return false;
                    if (ret == int.class) return 0;
                    return null;
                });

        AiExecutionGateway.SettingsStore fakeStore = new AiExecutionGateway.SettingsStore() {
            @Override public boolean isConfigured() { return retryServerAllowed[0]; }
            @Override public String getEndpoint() { return "https://example.invalid/v1/chat/completions"; }
            @Override public String getModel() { return "model"; }
            @Override public String getDisplayHost() { return "example.invalid"; }
            @Override public String getRecipientKey() { return "example.invalid|model"; }
            @Override public String getApiKeyFor(String endpoint) { return "key"; }
            @Override public int getTimeoutMs() { return 15_000; }
            @Override public ModelParams getModelParams(String endpoint, String model) { return new ModelParams(); }
            @Override public String getDefaultPrompt() { return "prompt ${output}"; }
            @Override public String getPromptForVariantIndex(int variantIndex) { return "prompt ${output}"; }
            @Override public String getGlossaryPrefix() { return ""; }
            @Override public int getGlossaryCount() { return 0; }
            @Override public boolean isRevocationUnsettled() { return false; }
            @Override public long getGlobalRevocationEpoch() { return 1L; }
            @Override public long getConsentEpoch() { return 1L; }
            @Override public boolean isKeyboardProcessingEnabled() { return !consentWithdrawn[0] && retryServerAllowed[0]; }
            @Override public boolean isTranslationFeatureEnabled() { return !consentWithdrawn[0] && retryServerAllowed[0]; }
            @Override public long getTranslationEpoch() { return 1L; }
            @Override public String getSelectedTranslationLanguage() { return "en"; }
            @Override public boolean hasScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
                return !consentWithdrawn[0] && retryServerAllowed[0] && "example.invalid|model".equals(expectedRecipient);
            }
            @Override public boolean recordScopeConsent(AiExecutionGateway.ConsentScope scope, String expectedRecipient) {
                return true;
            }
        };

        AiExecutionGateway.Transport fakeTransport = new AiExecutionGateway.Transport() {
            @Override
            public OpenAiCompatibleClient.Result complete(String endpoint, String model, String apiKey,
                                                          String prompt, int timeoutMs, ModelParams params,
                                                          boolean withReasoning, boolean withOptional,
                                                          OpenAiCompatibleClient.ConnectionSink sink) {
                transportCalls[0]++;
                if (sink != null && sink.isCancelled()) {
                    return OpenAiCompatibleClient.Result.cancelled();
                }
                boolean isTranslationPrompt = prompt != null && prompt.contains("Translate");
                log.add(isTranslationPrompt ? "transport:translate" : "transport:style");
                return isTranslationPrompt ? nextTransResult[0] : nextStyleResult[0];
            }

            @Override
            public OpenAiCompatibleClient.Models listModels(String endpoint, String apiKey,
                                                            int timeoutMs,
                                                            OpenAiCompatibleClient.ConnectionSink sink) {
                return OpenAiCompatibleClient.Models.ok(Collections.emptyList());
            }

            @Override
            public void abortAsync(java.net.HttpURLConnection connection) {}
        };

        java.util.concurrent.ScheduledExecutorService watchdog =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        AiExecutionGateway gateway = new AiExecutionGateway(
                fakeTransport,
                fakeStore,
                pendingWork::add,
                watchdog,
                Runnable::run,
                System::currentTimeMillis);

        PostProcessor.Config baseCfg = new PostProcessor.Config(
                null, true, "https://example.invalid/v1/chat/completions", "model", "key",
                "prompt ${output}", 15_000, null, 1L, 1L, 0L, "", "",
                AiExecutionGateway.ConsentScope.KEYBOARD_STYLE, null);
        PostProcessor.Config trCfg = new PostProcessor.Config(
                null, true, "https://example.invalid/v1/chat/completions", "model", "key",
                "prompt ${output}", 15_000, null, 1L, 1L, 1L, "en", "",
                AiExecutionGateway.ConsentScope.KEYBOARD_STYLE, null);

        ImePostProcessingController.Host host = new ImePostProcessingController.Host() {
            @Override public int currentDictationSeq() { return seq[0]; }
            @Override public int currentInputSession() { return inputSession[0]; }
            @Override public int currentTargetInputSession() { return targetSession[0]; }
            @Override public boolean isDictationSensitiveOrPassword() { return sensitive[0]; }
            @Override public boolean isEffectiveProcessingEnabled() { return true; }
            @Override public boolean isWindowVisible() { return windowVisible[0]; }
            @Override public PostProcessor.Config getDictationConfig() { return dictationConfig[0]; }
            @Override public void setDictationConfig(PostProcessor.Config c) { dictationConfig[0] = c; }
            @Override public String getCommittedText() { return committedText[0]; }
            @Override public InputConnection getInputConnection() { return dummyIc; }
            @Override public boolean isCommittedBatchValid(InputConnection ic, int s) { return batchValid[0]; }
            @Override public boolean editorStillSame(EditorTarget t, int s) { return true; }
            @Override public boolean deliverDictationText(String text, int s, EditorTarget t, String rawFallback) {
                log.add("deliver:" + text);
                committedText[0] = text;
                return true;
            }
            @Override public boolean replaceDictationText(String text, int s, EditorTarget t,
                                                          String inserted,
                                                          StreamingComposition.CommittedText st) {
                log.add("replace:" + inserted + "->" + text);
                committedText[0] = text;
                return true;
            }
            @Override public void handleNoSpeech() { log.add("noSpeech"); }
            @Override public void finishDictationUi() { log.add("finishUi"); }
            @Override public void updateUiState() { }
            @Override public void clearNotice() { }
            @Override public void showSuccessNotice() { log.add("success"); }
            @Override public void clearCommittedGuard() { log.add("clearGuard"); }
            @Override public String describeFailure(String error, int timeoutMs) { return "err:" + error; }
            @Override public String emptyResultMessage() { return "empty"; }
            @Override public void presentIssue(ImeSheetController.SheetKind kind, String reason) {
                log.add("issue:" + kind.name());
            }
            @Override public void presentFailure(boolean translationFailed, String reason) {
                log.add("failure:" + translationFailed + ":" + reason);
            }
            @Override public void showTranslationFailedBackgroundToast() { log.add("bgToast"); }
        };

        try {
            ImePostProcessingController ctrl = new ImePostProcessingController(gateway);

            // 1. Consent withdrawn delivers raw directly without opening a network request
            consentWithdrawn[0] = true;
            ctrl.start("привет мир", 1, null, null, baseCfg, null, host);
            assertFalse(ctrl.isActive());
            assertTrue(log.contains("deliver:привет мир"));
            assertTrue(pendingWork.isEmpty());
            assertEquals(0, transportCalls[0]);

            // 2. Server failure delivers raw, arms RETRY_PROCESSING + RECOVERY_RAW_IN_FIELD; retry replaces in place
            consentWithdrawn[0] = false;
            log.clear();
            nextStyleResult[0] = OpenAiCompatibleClient.Result.error("timeout");
            ctrl.start("привет мир", 1, null, null, baseCfg, null, host);
            assertTrue(ctrl.isActive());
            pendingWork.remove(0).run();
            assertFalse(ctrl.isActive());
            assertTrue(ctrl.isRetryAvailable());
            assertEquals(ImePostProcessingController.RETRY_PROCESSING, ctrl.getRetryKind());
            assertEquals(ImePostProcessingController.RECOVERY_RAW_IN_FIELD, ctrl.getRecoveryKind());
            assertEquals(ImeSheetController.SheetKind.ERROR, ctrl.resolveRecoverySheet(false));
            assertTrue(log.contains("deliver:привет мир"));
            assertTrue(log.contains("failure:false:err:timeout"));

            log.clear();
            nextStyleResult[0] = OpenAiCompatibleClient.Result.ok("Привет, мир!");
            ctrl.onRetryRequested(host);
            assertTrue(ctrl.isActive());
            assertTrue(ctrl.isInPlace());
            pendingWork.remove(0).run();
            assertFalse(ctrl.isActive());
            assertFalse(ctrl.isRetryAvailable());
            assertEquals(ImePostProcessingController.RECOVERY_NONE, ctrl.getRecoveryKind());
            assertTrue(log.contains("replace:привет мир->Привет, мир!"));
            assertTrue(log.contains("success"));

            // 3. Stale task from dictation 1 does NOT disturb an active dictation 2
            log.clear();
            ctrl.start("первый", 1, null, null, baseCfg, null, host);
            Runnable staleJob = pendingWork.remove(0);
            ctrl.resetForNewDictation();
            seq[0] = 2;
            nextStyleResult[0] = OpenAiCompatibleClient.Result.ok("Второй!");
            ctrl.start("второй", 2, null, null, baseCfg, null, host);
            Runnable secondJob = pendingWork.remove(0);
            staleJob.run();
            assertTrue("Cancelled stale job must not clear active flag of dictation 2", ctrl.isActive());
            secondJob.run();
            assertFalse(ctrl.isActive());
            assertTrue(log.contains("deliver:Второй!"));
            assertTrue(log.contains("success"));

            // 4. Filler-only raw + filler response triggers noSpeech without retry
            log.clear();
            nextStyleResult[0] = OpenAiCompatibleClient.Result.ok("эээ");
            ctrl.start("эээ ммм", 2, null, null, baseCfg, null, host);
            pendingWork.remove(0).run();
            assertTrue(log.contains("noSpeech"));
            assertFalse(ctrl.isRetryAvailable());

            // 5. Partial translation failure delivers styled, arms RETRY_TRANSLATION, respects background toast
            log.clear();
            windowVisible[0] = false;
            nextStyleResult[0] = OpenAiCompatibleClient.Result.ok("Сырой текст.");
            nextTransResult[0] = OpenAiCompatibleClient.Result.error("http 502", 502);
            ctrl.start("сырой текст", 2, null, null, trCfg, null, host);
            pendingWork.remove(0).run();
            assertTrue(ctrl.isRetryAvailable());
            assertEquals(ImePostProcessingController.RETRY_TRANSLATION, ctrl.getRetryKind());
            assertEquals(ImePostProcessingController.RECOVERY_STYLED_IN_FIELD, ctrl.getRecoveryKind());
            assertEquals(ImeSheetController.SheetKind.FAILED, ctrl.resolveRecoverySheet(false));
            assertTrue(log.contains("bgToast"));

            // 6. Translation retry succeeds in place
            log.clear();
            windowVisible[0] = true;
            nextTransResult[0] = OpenAiCompatibleClient.Result.ok("Raw text.");
            ctrl.onRetryRequested(host);
            pendingWork.remove(0).run();
            assertFalse(ctrl.isRetryAvailable());
            assertTrue(log.contains("replace:Сырой текст.->Raw text."));
            assertTrue(log.contains("success"));

            // 7. Retry is aborted with MOVED if editor guard is invalid
            log.clear();
            nextStyleResult[0] = OpenAiCompatibleClient.Result.error("network");
            ctrl.start("текст", 2, null, null, baseCfg, null, host);
            pendingWork.remove(0).run();
            assertTrue(ctrl.isRetryAvailable());
            assertEquals(ImeSheetController.SheetKind.ERROR, ctrl.resolveFailureSheet(false, false));
            batchValid[0] = false;
            log.clear();
            ctrl.onRetryRequested(host);
            assertFalse(ctrl.isRetryAvailable());
            assertEquals(ImePostProcessingController.RECOVERY_FIELD_CHANGED, ctrl.getRecoveryKind());
            assertEquals(ImeSheetController.SheetKind.MOVED, ctrl.resolveFailureSheet(false, false));
            assertTrue(log.contains("clearGuard"));
            assertTrue(log.contains("issue:MOVED"));

            // 8. Retry in a password/sensitive editor clears retry without network call
            batchValid[0] = true;
            log.clear();
            ctrl.start("секрет", 2, null, null, baseCfg, null, host);
            pendingWork.remove(0).run();
            assertTrue(ctrl.isRetryAvailable());
            sensitive[0] = true;
            log.clear();
            ctrl.onRetryRequested(host);
            assertFalse(ctrl.isRetryAvailable());
            assertEquals(ImePostProcessingController.RECOVERY_NONE, ctrl.getRecoveryKind());
            assertTrue(pendingWork.isEmpty());

            // 9. Retry when server/consent is no longer allowed presents NO_SERVER
            sensitive[0] = false;
            retryServerAllowed[0] = true;
            ctrl.start("фраза", 2, null, null, baseCfg, null, host);
            pendingWork.remove(0).run();
            retryServerAllowed[0] = false;
            log.clear();
            ctrl.onRetryRequested(host);
            assertFalse(ctrl.isRetryAvailable());
            assertTrue(log.contains("issue:NO_SERVER"));

            // 10. In-flight consent withdrawal on in-place retry finishes cleanly without re-arming retry
            retryServerAllowed[0] = true;
            ctrl.start("фраза", 2, null, null, baseCfg, null, host);
            pendingWork.remove(0).run();
            log.clear();
            ctrl.onRetryRequested(host);
            assertTrue(ctrl.isActive());
            consentWithdrawn[0] = true;
            pendingWork.remove(0).run();
            assertFalse(ctrl.isActive());
            assertFalse(ctrl.isRetryAvailable());
            assertFalse(log.stream().anyMatch(s -> s.startsWith("failure:")));

            // 11. resolveFailureSheet maps DEFERRED when pending commit is present
            ctrl.setRecoveryKind(ImePostProcessingController.RECOVERY_DEFERRED);
            assertEquals(ImeSheetController.SheetKind.DEFERRED, ctrl.resolveFailureSheet(false, true));
            assertEquals(ImeSheetController.SheetKind.MOVED, ctrl.resolveFailureSheet(false, false));
        } finally {
            watchdog.shutdownNow();
        }
    }
}
