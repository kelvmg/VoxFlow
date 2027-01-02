package dev.voxflow.app;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Detail viewer for a saved dialogue translator session stored in {@link JournalStore}.
 *
 * <p>VoxFlow 0.40.0 capabilities:
 * <ul>
 *   <li>Single-phrase translation retry for untranslated non-local turns with explicit
 *       per-action consent, zero conversation context ({@code includeContext = false}),
 *       in-place update without duplicates, and cancellation on exit/delete.</li>
 *   <li>15-second Undo whole-dialogue deletion via {@link DeletionFinalizer}.</li>
 *   <li>TTS voice re-check in {@code onResume()} after visiting Android TTS settings.</li>
 * </ul>
 */
public class DialogueDetailActivity extends AppCompatActivity
        implements DialogueTts.Listener, DialogueFullscreenDialog.SpeakHost {
    public static final String EXTRA_ENTRY_ID = "entry_id";

    private JournalStore store;
    private long entryId = -1L;
    private JournalEntry entry;
    private List<DialogueTurn> turns = new ArrayList<>();
    private boolean deleted = false;
    private boolean pendingTtsReinit = false;

    private TextView titleView;
    private TextView metaView;
    private LinearLayout turnsContainer;

    private DialogueTts tts;
    private int speakingTurnId = DialogueTts.TURN_NONE;
    private PostProcessor.Task singleRetryTask;
    private long singleRetrySeq = 0L;
    private int retryingTurnId = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_dialogue_detail);
        store = JournalStore.get(this);
        entryId = getIntent().getLongExtra(EXTRA_ENTRY_ID, -1L);

        titleView = findViewById(R.id.txt_dialogue_detail_title);
        metaView = findViewById(R.id.txt_dialogue_detail_meta);
        turnsContainer = findViewById(R.id.dialogue_detail_turns_container);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        titleView.setOnClickListener(v -> promptRename());
        findViewById(R.id.btn_dialogue_detail_share).setOnClickListener(v -> shareAll());
        findViewById(R.id.btn_dialogue_detail_more).setOnClickListener(this::showOverflowMenu);
        findViewById(R.id.btn_dialogue_detail_continue).setOnClickListener(v -> continueDialogue());

        tts = new DialogueTts(this, this);
    }

    private void showOverflowMenu(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, R.string.dialogue_detail_rename);
        menu.getMenu().add(0, 2, 1, R.string.dialogue_detail_copy_all);
        menu.getMenu().add(0, 3, 2, R.string.journal_delete);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                promptRename();
                return true;
            }
            if (item.getItemId() == 2) {
                copyAll();
                return true;
            }
            if (item.getItemId() == 3) {
                confirmDelete();
                return true;
            }
            return false;
        });
        menu.show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingTtsReinit && tts != null) {
            pendingTtsReinit = false;
            tts.reinitialize();
        }
        reload();
    }

    @Override
    protected void onPause() {
        super.onPause();
        cancelSingleRetry();
        if (tts != null) tts.stop();
    }

    @Override
    protected void onDestroy() {
        cancelSingleRetry();
        if (tts != null) {
            tts.shutdown();
            tts = null;
        }
        super.onDestroy();
    }

    private void reload() {
        entry = store.getById(entryId);
        if (entry == null) {
            finish();
            return;
        }
        turns = entry.parseTurns();
        List<String> langTags = JournalEntry.distinctLanguageTags(entry.langA, entry.langB, turns);
        String titleText = entry.title == null ? "" : entry.title.trim();
        titleView.setText(JournalEntry.isAutoDialogueTitle(titleText, entry.langA, entry.langB)
                ? getString(R.string.nav_dialogues) : titleText);

        StringBuilder langMeta = new StringBuilder();
        int shown = Math.min(2, langTags.size());
        for (int i = 0; i < shown; i++) {
            if (i > 0) langMeta.append(" \u21C4 ");
            langMeta.append(getString(DialogueSettings.languageFor(langTags.get(i)).ruNameRes));
        }
        if (langTags.size() > 2) {
            langMeta.append(" · ").append(getString(R.string.dialogue_more_langs, langTags.size() - 2));
        }
        String turnsLabel = getResources().getQuantityString(
                R.plurals.dialogue_turns_count, turns.size(), turns.size());
        SimpleDateFormat fmt = new SimpleDateFormat("d MMM, HH:mm", Locale.getDefault());
        StringBuilder meta = new StringBuilder();
        if (langMeta.length() > 0) {
            meta.append(langMeta).append(" · ");
        }
        meta.append(turnsLabel).append(" · ").append(fmt.format(new Date(entry.updatedAt)));
        metaView.setText(meta.toString());

        renderTurns();
    }

    private void renderTurns() {
        turnsContainer.removeAllViews();
        int maxBubbleWidth = Math.round(getResources().getDisplayMetrics().widthPixels * 0.84f);
        for (DialogueTurn turn : turns) {
            View row = getLayoutInflater().inflate(R.layout.item_dialogue_turn, turnsContainer, false);
            LinearLayout rowRoot = (LinearLayout) row;
            rowRoot.setGravity(turn.fromSideA ? Gravity.END : Gravity.START);

            LinearLayout bubble = row.findViewById(R.id.turn_bubble);
            bubble.setBackgroundResource(turn.fromSideA
                    ? R.drawable.bg_dialogue_bubble_a : R.drawable.bg_dialogue_bubble_b);

            TextView original = row.findViewById(R.id.turn_original);
            TextView translated = row.findViewById(R.id.turn_translated);
            TextView errorView = row.findViewById(R.id.turn_error);
            View retryBtn = row.findViewById(R.id.btn_turn_retry);
            ImageView speakBtn = row.findViewById(R.id.btn_turn_speak);
            View expandIcon = row.findViewById(R.id.icon_turn_expand);

            original.setMaxWidth(maxBubbleWidth);
            translated.setMaxWidth(maxBubbleWidth);
            original.setText(turn.originalText);

            if (turn.hasTranslation()) {
                translated.setVisibility(View.VISIBLE);
                translated.setText(turn.translatedText);
                speakBtn.setVisibility(View.VISIBLE);
                speakBtn.setTag(turn.id);
                applySpeakTint(speakBtn, speakingTurnId == turn.id);
                speakBtn.setOnClickListener(v -> onToggleSpeakTurn(
                        turn.translatedText, turn.targetLang, turn.id));
                errorView.setVisibility(View.GONE);
                retryBtn.setVisibility(View.GONE);
            } else if (!turn.localOnly) {
                translated.setVisibility(View.GONE);
                speakBtn.setVisibility(View.GONE);
                errorView.setVisibility(View.VISIBLE);
                if (retryingTurnId == turn.id) {
                    errorView.setText(R.string.dialogue_translating);
                    retryBtn.setVisibility(View.GONE);
                } else {
                    errorView.setText(turn.translationError != null && !turn.translationError.isEmpty()
                            ? turn.translationError
                            : getString(R.string.ime_failed));
                    retryBtn.setVisibility(View.VISIBLE);
                    retryBtn.setOnClickListener(v -> confirmSingleTurnRetry(turn));
                }
            } else {
                translated.setVisibility(View.GONE);
                speakBtn.setVisibility(View.GONE);
                errorView.setVisibility(View.GONE);
                retryBtn.setVisibility(View.GONE);
            }
            expandIcon.setVisibility(View.VISIBLE);

            bubble.setOnClickListener(v -> openFullscreen(turn));
            turnsContainer.addView(row);
        }
    }

    private void confirmSingleTurnRetry(DialogueTurn turn) {
        if (turn == null || entry == null || turn.localOnly || turn.hasTranslation() || singleRetryTask != null) return;
        if (!PostProcessingSettings.isConfigured(this)) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.ai_setup_needed_title)
                    .setMessage(R.string.ai_setup_needed_body_dialogue)
                    .setNegativeButton(R.string.variant_cancel, null)
                    .setPositiveButton(R.string.ai_setup_open, (d, w) ->
                            startActivity(new Intent(this, ConnectionActivity.class)))
                    .show();
            return;
        }
        final String consentedRecipient = PostProcessingSettings.recipientKey(this);
        final long currentRevocationEpoch = PostProcessingSettings.getGlobalRevocationEpoch(this);
        final int expectedRevision = entry.revision;
        String host = PostProcessingSettings.displayHost(this);
        String model = PostProcessingSettings.getModel(this);
        String glossary = VariantStore.glossaryPrefix(this);
        int glossaryCount = VariantStore.glossaryCount(this);
        // Zero conversation context for single-phrase retry from saved history;
        // always asks explicit single-phrase confirmation even when live-dialogue consent exists.
        String template = DialoguePrompt.buildTemplate(
                turn.sourceLang, turn.targetLang, Collections.emptyList(), glossary, false);
        final PostProcessor.Config consentedConfig = PostProcessor.Config.forDialogue(this, template);
        String body = glossaryCount > 0
                ? getString(R.string.dialogue_single_retry_body_glossary, host, model, glossaryCount)
                : getString(R.string.dialogue_single_retry_body, host, model);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialogue_single_retry_title)
                .setMessage(body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.dialogue_single_retry_btn, (d, w) -> {
                    if (!consentedRecipient.equals(PostProcessingSettings.recipientKey(this))
                            || currentRevocationEpoch != PostProcessingSettings.getGlobalRevocationEpoch(this)) {
                        Snackbar.make(turnsContainer, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                        return;
                    }
                    // Single-phrase approval stays one-shot and does NOT grant persistent
                    // live-dialogue consent with conversation context.
                    executeSingleTurnRetry(turn, consentedRecipient, expectedRevision, consentedConfig);
                })
                .show();
    }

    private void executeSingleTurnRetry(DialogueTurn turn, String expectedRecipient,
                                        int expectedRevision, PostProcessor.Config config) {
        if (entry == null || singleRetryTask != null) return;
        if (!expectedRecipient.equals(PostProcessingSettings.recipientKey(this))) {
            Snackbar.make(turnsContainer, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
            return;
        }
        final long reqSeq = ++singleRetrySeq;
        final int targetTurnId = turn.id;
        retryingTurnId = targetTurnId;
        renderTurns();

        String quoted = DialoguePrompt.quoteUtterance(turn.originalText);

        singleRetryTask = PostProcessor.run(quoted, config, true, (resultText, error) -> {
            singleRetryTask = null;
            retryingTurnId = -1;
            if (isFinishing() || isDestroyed() || deleted || reqSeq != singleRetrySeq) return;
            if (!expectedRecipient.equals(PostProcessingSettings.recipientKey(this))) {
                renderTurns();
                return;
            }
            String cleaned = DialoguePrompt.cleanTranslation(resultText);
            if (error == null && !cleaned.isEmpty()) {
                for (DialogueTurn t : turns) {
                    if (t.id == targetTurnId) {
                        t.translatedText = cleaned;
                        t.translationError = null;
                        break;
                    }
                }
                JournalStore.SaveDialogueResult saveRes = store.saveDialogueIfRevisionMatches(
                        entryId, expectedRevision, entry.title, entry.langA, entry.langB, turns);
                if (saveRes.isOk()) {
                    reload();
                    return;
                }
                if (saveRes.status == JournalStore.SaveDialogueStatus.REVISION_CONFLICT) {
                    reload();
                    Snackbar.make(turnsContainer, R.string.dialogue_revision_conflict_notice,
                            Snackbar.LENGTH_LONG).show();
                    return;
                }
                if (saveRes.status == JournalStore.SaveDialogueStatus.MISSING_ORIGINAL) {
                    promptSaveAsNewCopy();
                    return;
                }
            } else {
                String friendly = PostProcessingFailure.describe(
                        this, error, config.timeoutMs);
                Snackbar.make(turnsContainer,
                        friendly == null || friendly.isEmpty() ? getString(R.string.ime_failed) : friendly,
                        Snackbar.LENGTH_LONG).show();
            }
            renderTurns();
        });
    }

    private void promptSaveAsNewCopy() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialogue_missing_original_title)
                .setMessage(R.string.dialogue_missing_original_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.dialogue_save_as_new, (d, w) -> {
                    JournalStore.SaveDialogueResult res = store.saveDialogueChecked(
                            0L, entry == null ? "" : entry.title,
                            entry == null ? DialogueSettings.DEFAULT_LANG_A : entry.langA,
                            entry == null ? DialogueSettings.DEFAULT_LANG_B : entry.langB,
                            turns, true);
                    if (res.isOk()) {
                        entryId = res.entryId;
                        reload();
                    }
                })
                .show();
    }

    private void cancelSingleRetry() {
        singleRetrySeq++;
        retryingTurnId = -1;
        if (singleRetryTask != null) {
            singleRetryTask.cancel();
            singleRetryTask = null;
        }
    }

    private void openFullscreen(DialogueTurn turn) {
        if (turn == null) return;
        if (getSupportFragmentManager().findFragmentByTag(DialogueFullscreenDialog.TAG) == null) {
            String speakLang = turn.hasTranslation() ? turn.targetLang : turn.sourceLang;
            DialogueFullscreenDialog.create(turn.originalText, turn.translatedText, speakLang, turn.id)
                    .show(getSupportFragmentManager(), DialogueFullscreenDialog.TAG);
        }
    }

    private void promptRename() {
        if (entry == null) return;
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(R.string.dialogue_detail_rename_hint);
        input.setText(titleView.getText());
        input.setSelection(input.getText().length());

        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input);

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialogue_detail_rename)
                .setView(wrap)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_save, (d, w) -> {
                    String next = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!next.isEmpty()) {
                        store.updateTitle(entryId, next);
                        reload();
                    }
                })
                .show();
    }

    private void copyAll() {
        if (entry == null) return;
        String text = JournalEntry.formatDialoguePlainText(titleView.getText().toString(), turns);
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null && !text.isEmpty()) {
            cm.setPrimaryClip(ClipData.newPlainText("VoxFlow dialogue", text));
            Snackbar.make(turnsContainer, R.string.dialogue_detail_copied, Snackbar.LENGTH_SHORT).show();
        }
    }

    private void shareAll() {
        if (entry == null) return;
        String text = JournalEntry.formatDialoguePlainText(titleView.getText().toString(), turns);
        if (text.isEmpty()) return;
        CharSequence[] items = {
                getString(R.string.md_share_text),
                getString(R.string.md_share_file)
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.md_share_title)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType("text/plain");
                        send.putExtra(Intent.EXTRA_TEXT, text);
                        startActivity(Intent.createChooser(send, getString(R.string.note_share)));
                    } else {
                        boolean ok = VoxFlowMarkdown.shareAsMarkdownFile(
                                this, entry, getString(R.string.note_share));
                        if (!ok) {
                            Snackbar.make(turnsContainer, R.string.md_share_failed, Snackbar.LENGTH_SHORT).show();
                        }
                    }
                })
                .show();
    }

    private void confirmDelete() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialogue_detail_delete_title)
                .setMessage(R.string.dialogue_detail_delete_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.journal_delete, (d, w) -> {
                    cancelSingleRetry();
                    if (tts != null) tts.stop();
                    long timeoutMs = DeletionFinalizer.softDeleteWithUndo(this, entryId, null);
                    if (timeoutMs <= 0) return;
                    deleted = true;
                    Snackbar snackbar = Snackbar.make(turnsContainer, R.string.undo_deleted_dialogue,
                            (int) Math.min(Integer.MAX_VALUE, timeoutMs));
                    snackbar.setAction(R.string.undo_delete_action, v -> {
                        if (DeletionFinalizer.undoDelete(this, entryId)) {
                            deleted = false;
                            reload();
                            Snackbar.make(turnsContainer, R.string.undo_restored, Snackbar.LENGTH_SHORT).show();
                        }
                    });
                    snackbar.addCallback(new Snackbar.Callback() {
                        @Override
                        public void onDismissed(Snackbar transientBottomBar, int event) {
                            if (deleted && !isFinishing() && !isDestroyed()) {
                                finish();
                            }
                        }
                    });
                    snackbar.show();
                })
                .show();
    }

    private void continueDialogue() {
        cancelSingleRetry();
        Intent intent = new Intent(this, DialogueActivity.class);
        intent.putExtra(DialogueActivity.EXTRA_ENTRY_ID, entryId);
        startActivity(intent);
    }

    @Override
    public void onToggleSpeakTurn(String text, String langTag, int turnId) {
        if (MicrophoneArbiter.isPlaybackBlockedByRecorder()) {
            String msg = MicrophoneArbiter.conflictMessage(this,
                    MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.DIALOGUE_TTS));
            if (msg != null) Snackbar.make(turnsContainer, msg, Snackbar.LENGTH_LONG).show();
            return;
        }
        if (tts != null) tts.toggleSpeak(text, langTag, turnId);
    }

    @Override
    public void onSpeakingTurnChanged(int turnId) {
        speakingTurnId = turnId;
        for (int i = 0; i < turnsContainer.getChildCount(); i++) {
            ImageView btn = turnsContainer.getChildAt(i).findViewById(R.id.btn_turn_speak);
            if (btn != null && btn.getTag() instanceof Integer) {
                applySpeakTint(btn, speakingTurnId == (Integer) btn.getTag());
            }
        }
    }

    @Override
    public void onTtsLanguageMissing(String langTag) {
        String langName = DialogueSettings.buttonLabel(this, langTag);
        Snackbar.make(turnsContainer,
                        getString(R.string.dialogue_tts_missing_voice, langName),
                        Snackbar.LENGTH_LONG)
                .setAction(R.string.dialogue_tts_install, v -> openTtsVoiceInstaller())
                .show();
    }

    @Override
    public void onTtsUnavailable() {
        Snackbar.make(turnsContainer, R.string.dialogue_tts_unavailable, Snackbar.LENGTH_SHORT).show();
    }

    private void openTtsVoiceInstaller() {
        pendingTtsReinit = true;
        try {
            startActivity(new Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent("com.android.settings.TTS_SETTINGS"));
            } catch (ActivityNotFoundException ignored) {
                pendingTtsReinit = false;
                Snackbar.make(turnsContainer, R.string.dialogue_tts_unavailable, Snackbar.LENGTH_SHORT).show();
            }
        }
    }

    private void applySpeakTint(ImageView icon, boolean active) {
        int color = active
                ? getColor(R.color.md_primary)
                : MaterialColors.getColor(icon,
                        com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        icon.setImageTintList(ColorStateList.valueOf(color));
        icon.setContentDescription(getString(
                active ? R.string.dialogue_stop_speaking : R.string.dialogue_speak));
    }
}
