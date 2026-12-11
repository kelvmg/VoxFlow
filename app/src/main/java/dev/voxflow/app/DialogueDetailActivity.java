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
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Detail viewer for a saved dialogue translator session stored in {@link JournalStore}.
 * Supports re-reading, Android TTS playback, 1-tap fullscreen display, renaming,
 * Copy / Share, deletion, and resuming the conversation in {@link DialogueActivity}.
 */
public class DialogueDetailActivity extends AppCompatActivity
        implements DialogueTts.Listener, DialogueFullscreenDialog.SpeakHost {
    public static final String EXTRA_ENTRY_ID = "entry_id";

    private JournalStore store;
    private long entryId = -1L;
    private JournalEntry entry;
    private List<DialogueTurn> turns = new ArrayList<>();

    private TextView titleView;
    private TextView metaView;
    private LinearLayout turnsContainer;

    private DialogueTts tts;
    private int speakingTurnId = DialogueTts.TURN_NONE;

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
        findViewById(R.id.btn_dialogue_detail_rename).setOnClickListener(v -> promptRename());
        findViewById(R.id.btn_dialogue_detail_copy).setOnClickListener(v -> copyAll());
        findViewById(R.id.btn_dialogue_detail_share).setOnClickListener(v -> shareAll());
        findViewById(R.id.btn_dialogue_detail_delete).setOnClickListener(v -> confirmDelete());
        findViewById(R.id.btn_dialogue_detail_continue).setOnClickListener(v -> continueDialogue());

        tts = new DialogueTts(this, this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (tts != null) tts.stop();
    }

    @Override
    protected void onDestroy() {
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
        String fallbackTitle = getString(R.string.dialogue_default_title,
                DialogueSettings.shortCode(entry.langA),
                DialogueSettings.shortCode(entry.langB));
        titleView.setText(entry.title.isEmpty() ? fallbackTitle : entry.title);

        String langPair = DialogueSettings.buttonLabel(this, entry.langA)
                + " \u21C4 " + DialogueSettings.buttonLabel(this, entry.langB);
        String turnsLabel = getResources().getQuantityString(
                R.plurals.dialogue_turns_count, turns.size(), turns.size());
        SimpleDateFormat fmt = new SimpleDateFormat("d MMM, HH:mm", Locale.getDefault());
        metaView.setText(langPair + " · " + turnsLabel + " · " + fmt.format(new Date(entry.updatedAt)));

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
            View errorView = row.findViewById(R.id.turn_error);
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
            } else {
                translated.setVisibility(View.GONE);
                speakBtn.setVisibility(View.GONE);
            }
            expandIcon.setVisibility(View.VISIBLE);
            errorView.setVisibility(View.GONE);
            retryBtn.setVisibility(View.GONE);

            bubble.setOnClickListener(v -> openFullscreen(turn));
            turnsContainer.addView(row);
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
                    store.deleteEntry(entryId);
                    finish();
                })
                .show();
    }

    private void continueDialogue() {
        Intent intent = new Intent(this, DialogueActivity.class);
        intent.putExtra(DialogueActivity.EXTRA_ENTRY_ID, entryId);
        startActivity(intent);
    }

    @Override
    public void onToggleSpeakTurn(String text, String langTag, int turnId) {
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
        try {
            startActivity(new Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent("com.android.settings.TTS_SETTINGS"));
            } catch (ActivityNotFoundException ignored) {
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
