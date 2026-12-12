package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.util.Collections;

import io.noties.markwon.Markwon;

/**
 * Markdown-native editor and viewer for local text/dictated notes in {@link JournalStore}.
 * Existing notes open in rendered Markdown preview with interactive task checkboxes;
 * new notes open directly in edit mode with a Markdown formatting toolbar.
 */
public class NoteEditorActivity extends AppCompatActivity {
    public static final String EXTRA_ENTRY_ID = "entry_id";

    private JournalStore store;
    private Markwon markwon;
    private long entryId = -1L;
    private boolean deleted = false;
    private boolean editMode = true;
    private String initialTitle = "";
    private String initialBody = "";

    private TextView screenTitle;
    private ImageView modeToggleButton;
    private View previewContainer;
    private TextView previewTitleView;
    private TextView previewBodyView;
    private View editContainer;
    private EditText titleInput;
    private EditText bodyInput;
    private View mdToolbar;
    private TextView statsText;
    private MaterialButton saveButton;
    private View deleteButton;
    private View aiProgressCard;
    private WaveformView aiWaveform;
    private PostProcessor.Task aiTask;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_note_editor);
        store = JournalStore.get(this);
        markwon = VoxFlowMarkdown.create(this);

        screenTitle = findViewById(R.id.txt_note_screen_title);
        modeToggleButton = findViewById(R.id.btn_note_mode_toggle);
        previewContainer = findViewById(R.id.note_preview_container);
        previewTitleView = findViewById(R.id.txt_note_title_preview);
        previewBodyView = findViewById(R.id.txt_note_body_preview);
        editContainer = findViewById(R.id.note_edit_container);
        titleInput = findViewById(R.id.input_note_title);
        bodyInput = findViewById(R.id.input_note_body);
        mdToolbar = findViewById(R.id.note_md_toolbar);
        statsText = findViewById(R.id.txt_note_stats);
        saveButton = findViewById(R.id.btn_note_save);
        deleteButton = findViewById(R.id.btn_note_delete);
        aiProgressCard = findViewById(R.id.card_note_ai_progress);
        aiWaveform = findViewById(R.id.note_ai_waveform);

        MarkdownToolbarHelper.bind(mdToolbar, bodyInput);

        entryId = getIntent().getLongExtra(EXTRA_ENTRY_ID, -1L);
        if (entryId > 0) {
            JournalEntry entry = store.getById(entryId);
            if (entry != null) {
                initialTitle = entry.title;
                initialBody = entry.body;
                titleInput.setText(entry.title);
                bodyInput.setText(entry.body);
                screenTitle.setText(R.string.note_editor_title_edit);
                deleteButton.setVisibility(View.VISIBLE);
                // Existing notes open in rendered Markdown preview by default.
                editMode = entry.body.trim().isEmpty() && entry.title.trim().isEmpty();
            } else {
                entryId = -1L;
                editMode = true;
            }
        } else {
            editMode = true;
        }

        findViewById(R.id.btn_back).setOnClickListener(v -> finishWithAutoSave());
        modeToggleButton.setOnClickListener(v -> toggleEditMode());
        saveButton.setOnClickListener(v -> {
            if (editMode) {
                saveExplicitly();
            } else {
                setEditMode(true);
            }
        });
        findViewById(R.id.btn_note_ai).setOnClickListener(v -> openAiPicker());
        findViewById(R.id.btn_note_ai_cancel).setOnClickListener(v -> cancelAi());
        findViewById(R.id.btn_note_copy).setOnClickListener(v -> copyNote());
        findViewById(R.id.btn_note_share).setOnClickListener(v -> shareNote());
        deleteButton.setOnClickListener(v -> confirmDelete());

        bodyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                updateStats();
            }
        });

        applyModeUi(false);
        if (editMode && entryId <= 0) {
            bodyInput.requestFocus();
        }
        updateStats();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                finishWithAutoSave();
            }
        });
    }

    private void toggleEditMode() {
        if (editMode) {
            persistIfChanged();
            setEditMode(false);
        } else {
            setEditMode(true);
        }
    }

    private void setEditMode(boolean nextEdit) {
        if (editMode == nextEdit) return;
        editMode = nextEdit;
        applyModeUi(true);
    }

    private void applyModeUi(boolean adjustKeyboard) {
        if (editMode) {
            previewContainer.setVisibility(View.GONE);
            editContainer.setVisibility(View.VISIBLE);
            mdToolbar.setVisibility(View.VISIBLE);
            modeToggleButton.setImageResource(R.drawable.ic_visibility);
            modeToggleButton.setContentDescription(getString(R.string.md_mode_preview));
            saveButton.setText(R.string.note_save);
            if (adjustKeyboard) {
                bodyInput.requestFocus();
                bodyInput.setSelection(bodyInput.getText() == null ? 0 : bodyInput.getText().length());
                InputMethodManager imm = getSystemService(InputMethodManager.class);
                if (imm != null) imm.showSoftInput(bodyInput, InputMethodManager.SHOW_IMPLICIT);
            }
        } else {
            if (adjustKeyboard) {
                hideKeyboard();
            }
            editContainer.setVisibility(View.GONE);
            mdToolbar.setVisibility(View.GONE);
            previewContainer.setVisibility(View.VISIBLE);
            modeToggleButton.setImageResource(R.drawable.ic_edit);
            modeToggleButton.setContentDescription(getString(R.string.md_mode_edit));
            saveButton.setText(R.string.md_mode_edit);
            renderPreview();
        }
    }

    private void renderPreview() {
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        String resolvedTitle = JournalEntry.deriveNoteTitle(
                title, body, getString(R.string.journal_note_untitled));
        previewTitleView.setText(resolvedTitle);
        VoxFlowMarkdown.render(markwon, previewBodyView, body, updated -> {
            bodyInput.setText(updated);
            persistIfChanged();
            updateStats();
        });
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        }
    }

    private void updateStats() {
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        int words = JournalActivity.countWords(body);
        statsText.setText(words > 0
                ? getResources().getQuantityString(R.plurals.note_word_count, words, words)
                : "");
    }

    private void saveExplicitly() {
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        if (title.isEmpty() && body.trim().isEmpty()) {
            Snackbar.make(saveButton, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        persist(title, body);
        Haptics.keyTap(saveButton);
        setEditMode(false);
        Snackbar.make(saveButton, R.string.note_saved, Snackbar.LENGTH_SHORT).show();
    }

    private void persistIfChanged() {
        if (deleted) return;
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        boolean changed = !title.equals(initialTitle) || !body.equals(initialBody);
        if (changed && (!title.isEmpty() || !body.trim().isEmpty())) {
            persist(title, body);
        }
    }

    private void finishWithAutoSave() {
        persistIfChanged();
        finish();
    }

    private void persist(String title, String body) {
        String resolvedTitle = JournalEntry.deriveNoteTitle(
                title, body, getString(R.string.journal_note_untitled));
        if (entryId > 0) {
            store.updateNote(entryId, resolvedTitle, body);
        } else {
            entryId = store.insertNote(resolvedTitle, body);
            screenTitle.setText(R.string.note_editor_title_edit);
            deleteButton.setVisibility(View.VISIBLE);
        }
        initialTitle = resolvedTitle;
        initialBody = body;
    }

    private String composeExportText() {
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString().trim();
        if (title.isEmpty()) return body;
        if (body.isEmpty()) return title;
        return title + "\n\n" + body;
    }

    private JournalEntry buildCurrentEntrySnapshot() {
        persistIfChanged();
        if (entryId > 0) {
            JournalEntry stored = store.getById(entryId);
            if (stored != null) return stored;
        }
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        String resolved = JournalEntry.deriveNoteTitle(title, body, getString(R.string.journal_note_untitled));
        long now = System.currentTimeMillis();
        return new JournalEntry(
                Math.max(0L, entryId), JournalEntry.KIND_NOTE, resolved, body,
                "", "", null, 0L, 0L, "", "", "", 0, "", "", now, now);
    }

    private void copyNote() {
        String text = composeExportText();
        if (text.isEmpty()) {
            Snackbar.make(saveButton, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("VoxFlow note", text));
            Snackbar.make(saveButton, R.string.note_copied, Snackbar.LENGTH_SHORT).show();
        }
    }

    private void shareNote() {
        String text = composeExportText();
        if (text.isEmpty()) {
            Snackbar.make(saveButton, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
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
                                this, buildCurrentEntrySnapshot(), getString(R.string.note_share));
                        if (!ok) {
                            Snackbar.make(saveButton, R.string.md_share_failed, Snackbar.LENGTH_SHORT).show();
                        }
                    }
                })
                .show();
    }

    @Override
    protected void onDestroy() {
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        super.onDestroy();
    }

    private void openAiPicker() {
        if (aiTask != null) return;
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString().trim();
        if (body.isEmpty()) {
            Snackbar.make(saveButton, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        if (!PostProcessingSettings.isConfigured(this)) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.ai_setup_needed_title)
                    .setMessage(R.string.ai_setup_needed_body)
                    .setNegativeButton(R.string.variant_cancel, null)
                    .setPositiveButton(R.string.ai_setup_open, (d, w) ->
                            startActivity(new Intent(this, ConnectionActivity.class)))
                    .show();
            return;
        }
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        float d = getResources().getDisplayMetrics().density;
        int padH = Math.round(20 * d);
        int padV = Math.round(16 * d);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padH, Math.round(12 * d), padH, Math.round(24 * d));

        View handle = new View(this);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(Math.round(36 * d), Math.round(4 * d));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = Math.round(14 * d);
        handle.setLayoutParams(hLp);
        GradientDrawable hBg = new GradientDrawable();
        hBg.setCornerRadius(4 * d);
        hBg.setColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOutlineVariant, 0xFF888888));
        handle.setBackground(hBg);
        root.addView(handle);

        TextView header = new TextView(this);
        header.setText(R.string.note_ai_picker_title);
        header.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge);
        header.setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface, 0xFF14161A));
        root.addView(header);

        // Destination & sent data disclosure card (host, model, and glossary if non-empty)
        LinearLayout infoCard = new LinearLayout(this);
        infoCard.setOrientation(LinearLayout.HORIZONTAL);
        infoCard.setGravity(Gravity.TOP);
        infoCard.setPadding(Math.round(12 * d), Math.round(10 * d), Math.round(12 * d), Math.round(10 * d));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setCornerRadius(14 * d);
        cardBg.setColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFFEFEFE9));
        infoCard.setBackground(cardBg);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        infoLp.topMargin = Math.round(12 * d);
        infoLp.bottomMargin = Math.round(8 * d);
        infoCard.setLayoutParams(infoLp);

        ImageView shield = new ImageView(this);
        shield.setImageResource(R.drawable.ic_shield);
        shield.setImageTintList(ColorStateList.valueOf(getColor(R.color.md_primary)));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(Math.round(18 * d), Math.round(18 * d));
        sLp.topMargin = Math.round(2 * d);
        sLp.setMarginEnd(Math.round(10 * d));
        shield.setLayoutParams(sLp);
        infoCard.addView(shield);

        LinearLayout infoTextCol = new LinearLayout(this);
        infoTextCol.setOrientation(LinearLayout.VERTICAL);
        infoTextCol.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        String destination = PostProcessingSettings.noteAiDestinationSummary(this);
        TextView destView = new TextView(this);
        destView.setText(destination);
        destView.setTypeface(null, Typeface.BOLD);
        destView.setTextSize(13f);
        destView.setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface, 0xFF14161A));
        infoTextCol.addView(destView);

        int glossaryCount = VariantStore.glossaryCount(this);
        TextView discView = new TextView(this);
        discView.setText(glossaryCount > 0
                ? getString(R.string.note_ai_send_disclosure_glossary, glossaryCount)
                : getString(R.string.note_ai_send_disclosure));
        discView.setTextSize(12.5f);
        discView.setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158));
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dLp.topMargin = Math.round(2 * d);
        discView.setLayoutParams(dLp);
        infoTextCol.addView(discView);

        infoCard.addView(infoTextCol);
        root.addView(infoCard);

        int builtinCount = JournalAiTemplates.BUILTIN.size();
        int dividerColor = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOutlineVariant, 0x33888888);
        for (int i = 0; i <= builtinCount; i++) {
            final int idx = i;
            String label = idx < builtinCount
                    ? getString(JournalAiTemplates.BUILTIN.get(idx).labelRes)
                    : getString(R.string.ai_tpl_custom);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Math.round(52 * d));
            row.setPadding(Math.round(4 * d), Math.round(10 * d), Math.round(4 * d), Math.round(10 * d));
            row.setClickable(true);
            row.setFocusable(true);
            android.util.TypedValue outVal = new android.util.TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                row.setBackgroundResource(outVal.resourceId);
            }

            TextView tv = new TextView(this);
            tv.setText(label);
            tv.setTextSize(15.5f);
            tv.setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface, 0xFF14161A));
            tv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(tv);

            ImageView sendIcon = new ImageView(this);
            sendIcon.setImageResource(R.drawable.ic_send);
            sendIcon.setImageTintList(ColorStateList.valueOf(getColor(R.color.md_primary)));
            sendIcon.setLayoutParams(new LinearLayout.LayoutParams(Math.round(20 * d), Math.round(20 * d)));
            row.addView(sendIcon);

            row.setOnClickListener(v -> {
                sheet.dismiss();
                if (idx < builtinCount) {
                    JournalAiTemplates.Template tpl = JournalAiTemplates.BUILTIN.get(idx);
                    confirmIfFirstSendAndRun(getString(tpl.labelRes), tpl.instruction, body);
                } else {
                    promptCustomAiOnNote(body);
                }
            });
            root.addView(row);

            if (i < builtinCount) {
                View div = new View(this);
                div.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(d))));
                div.setBackgroundColor(dividerColor);
                root.addView(div);
            }
        }

        ScrollView sc = new ScrollView(this);
        sc.addView(root);
        sheet.setContentView(sc);
        sheet.show();
    }

    private void confirmIfFirstSendAndRun(String templateLabel, String instruction, String body) {
        if (PostProcessingSettings.isNoteAiDestinationConfirmed(this)) {
            runAiOnNote(templateLabel, instruction, body);
            return;
        }
        String destination = PostProcessingSettings.noteAiDestinationSummary(this);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.note_ai_confirm_first_title)
                .setMessage(getString(R.string.note_ai_confirm_first_body, destination))
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_ai_confirm_send, (d, w) -> {
                    PostProcessingSettings.confirmNoteAiDestination(this);
                    runAiOnNote(templateLabel, instruction, body);
                })
                .show();
    }

    private void promptCustomAiOnNote(String body) {
        EditText input = new EditText(this);
        input.setHint(R.string.ai_custom_hint);
        input.setMinLines(2);
        input.setText(JournalAiTemplates.getLastCustomInstruction(this));
        input.setSelection(input.getText().length());

        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input);

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ai_custom_title)
                .setView(wrap)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.ai_run_action, (d, w) -> {
                    String instr = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!instr.isEmpty()) {
                        JournalAiTemplates.saveLastCustomInstruction(this, instr);
                        confirmIfFirstSendAndRun(
                                getString(R.string.ai_tpl_custom).replace("+ ", ""), instr, body);
                    }
                })
                .show();
    }

    private void runAiOnNote(String templateLabel, String instruction, String body) {
        final String sentBody = body;
        String promptTemplate = JournalAiTemplates.buildPromptTemplate(instruction, Collections.emptyList());
        PostProcessor.Config config = PostProcessor.Config.forJournalAnalysis(this, promptTemplate);

        aiProgressCard.setVisibility(View.VISIBLE);
        aiWaveform.setWaveState(WaveformView.WaveState.POST_PROCESSING);

        aiTask = PostProcessor.run(body, config, true, (resultText, error) -> {
            aiTask = null;
            if (isFinishing()) return;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
            if (error != null) {
                String friendly = PostProcessingFailure.describe(this, error, config.timeoutMs);
                Snackbar.make(saveButton, getString(R.string.ai_error_prefix, friendly), Snackbar.LENGTH_LONG).show();
                return;
            }
            String cleaned = resultText == null ? "" : resultText.trim();
            if (cleaned.isEmpty()) return;
            showAiResultDialog(templateLabel, sentBody, cleaned);
        });
    }

    void showAiResultDialog(String templateLabel, String sentBody, String result) {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        float d = getResources().getDisplayMetrics().density;
        int padH = Math.round(20 * d);
        String currentBody = bodyInput.getText() == null ? "" : bodyInput.getText().toString().trim();
        boolean editedWhileWaiting = sentBody != null && !sentBody.trim().equals(currentBody);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padH, Math.round(12 * d), padH, Math.round(24 * d));

        View handle = new View(this);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(Math.round(36 * d), Math.round(4 * d));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = Math.round(14 * d);
        handle.setLayoutParams(hLp);
        GradientDrawable hBg = new GradientDrawable();
        hBg.setCornerRadius(4 * d);
        hBg.setColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOutlineVariant, 0xFF888888));
        handle.setBackground(hBg);
        root.addView(handle);

        TextView title = new TextView(this);
        title.setText(getString(R.string.note_ai_result_title, templateLabel));
        title.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge);
        title.setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface, 0xFF14161A));
        root.addView(title);

        if (editedWhileWaiting) {
            TextView warn = new TextView(this);
            warn.setText(R.string.note_ai_edited_notice);
            warn.setTextSize(13f);
            warn.setTextColor(getColor(R.color.status_warn));
            warn.setPadding(Math.round(12 * d), Math.round(8 * d), Math.round(12 * d), Math.round(8 * d));
            GradientDrawable warnBg = new GradientDrawable();
            warnBg.setCornerRadius(12 * d);
            warnBg.setColor((0x24 << 24) | (getColor(R.color.status_warn) & 0x00FFFFFF));
            warn.setBackground(warnBg);
            LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wLp.topMargin = Math.round(10 * d);
            warn.setLayoutParams(wLp);
            root.addView(warn);
        }

        int mutedColor = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int onSurface = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);

        TextView srcLabel = new TextView(this);
        srcLabel.setText(R.string.note_ai_source_label);
        srcLabel.setTextSize(12.5f);
        srcLabel.setTextColor(mutedColor);
        LinearLayout.LayoutParams slLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slLp.topMargin = Math.round(12 * d);
        slLp.bottomMargin = Math.round(6 * d);
        srcLabel.setLayoutParams(slLp);
        root.addView(srcLabel);

        TextView srcBox = new TextView(this);
        srcBox.setText(sentBody == null ? "" : sentBody);
        srcBox.setTextSize(13.5f);
        srcBox.setTextColor(onSurface);
        srcBox.setMaxLines(6);
        srcBox.setEllipsize(android.text.TextUtils.TruncateAt.END);
        srcBox.setPadding(Math.round(12 * d), Math.round(10 * d), Math.round(12 * d), Math.round(10 * d));
        GradientDrawable srcBg = new GradientDrawable();
        srcBg.setCornerRadius(14 * d);
        srcBg.setColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFFEFEFE9));
        srcBox.setBackground(srcBg);
        root.addView(srcBox);

        TextView propLabel = new TextView(this);
        propLabel.setText(R.string.note_ai_proposal_label);
        propLabel.setTextSize(12.5f);
        propLabel.setTextColor(mutedColor);
        LinearLayout.LayoutParams plLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        plLp.topMargin = Math.round(14 * d);
        plLp.bottomMargin = Math.round(6 * d);
        propLabel.setLayoutParams(plLp);
        root.addView(propLabel);

        TextView propBox = new TextView(this);
        propBox.setTextSize(15f);
        propBox.setTextColor(onSurface);
        if (markwon != null) {
            markwon.setMarkdown(propBox, result);
        } else {
            propBox.setText(result);
        }
        root.addView(propBox);

        // Primary action: preserve original (and any concurrent edits) by prepending above
        MaterialButton prependBtn = new MaterialButton(this);
        prependBtn.setText(R.string.note_ai_prepend);
        prependBtn.setMinimumHeight(Math.round(48 * d));
        prependBtn.setCornerRadius(Math.round(16 * d));
        prependBtn.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.md_primary_container)));
        prependBtn.setTextColor(getColor(R.color.md_on_primary_container));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pLp.topMargin = Math.round(16 * d);
        prependBtn.setLayoutParams(pLp);
        prependBtn.setOnClickListener(v -> {
            String existing = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
            String combined = result + "\n\n---\n\n" + existing;
            bodyInput.setText(combined);
            saveExplicitly();
            sheet.dismiss();
        });
        root.addView(prependBtn);

        LinearLayout secondaryRow = new LinearLayout(this);
        secondaryRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = Math.round(8 * d);
        secondaryRow.setLayoutParams(srLp);

        int tonalBg = MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFFEFEFE9);
        MaterialButton copyBtn = new MaterialButton(this);
        copyBtn.setText(R.string.dialogue_fullscreen_copy);
        copyBtn.setMinimumHeight(Math.round(48 * d));
        copyBtn.setCornerRadius(Math.round(16 * d));
        copyBtn.setBackgroundTintList(ColorStateList.valueOf(tonalBg));
        copyBtn.setTextColor(onSurface);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        cLp.setMarginEnd(Math.round(6 * d));
        copyBtn.setLayoutParams(cLp);
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("VoxFlow AI", result));
                Snackbar.make(saveButton, R.string.ai_summary_copied, Snackbar.LENGTH_SHORT).show();
            }
            sheet.dismiss();
        });
        secondaryRow.addView(copyBtn);

        MaterialButton replaceBtn = new MaterialButton(this);
        replaceBtn.setText(R.string.note_ai_replace);
        replaceBtn.setMinimumHeight(Math.round(48 * d));
        replaceBtn.setCornerRadius(Math.round(16 * d));
        replaceBtn.setBackgroundTintList(ColorStateList.valueOf(tonalBg));
        replaceBtn.setTextColor(onSurface);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        rLp.setMarginStart(Math.round(6 * d));
        replaceBtn.setLayoutParams(rLp);
        replaceBtn.setOnClickListener(v -> {
            String latest = bodyInput.getText() == null ? "" : bodyInput.getText().toString().trim();
            boolean changedNow = sentBody != null && !sentBody.trim().equals(latest);
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.note_ai_replace_confirm_title)
                    .setMessage(changedNow
                            ? R.string.note_ai_replace_confirm_edited
                            : R.string.note_ai_replace_confirm_body)
                    .setNegativeButton(R.string.variant_cancel, null)
                    .setPositiveButton(R.string.note_ai_replace_confirm_action, (d2, w2) -> {
                        bodyInput.setText(result);
                        bodyInput.setSelection(result.length());
                        saveExplicitly();
                        sheet.dismiss();
                    })
                    .show();
        });
        secondaryRow.addView(replaceBtn);
        root.addView(secondaryRow);

        ScrollView sc = new ScrollView(this);
        sc.addView(root);
        sheet.setContentView(sc);
        sheet.show();
    }

    private void cancelAi() {
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
        }
    }

    private void confirmDelete() {
        if (entryId <= 0) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.note_delete_title)
                .setMessage(R.string.note_delete_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.journal_delete, (d, w) -> {
                    store.deleteEntry(entryId);
                    deleted = true;
                    finish();
                })
                .show();
    }
}
