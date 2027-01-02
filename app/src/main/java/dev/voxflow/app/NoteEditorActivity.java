package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.noties.markwon.Markwon;
import io.noties.markwon.core.spans.HeadingSpan;

/**
 * Markdown-native editor and viewer for local text/dictated notes in {@link JournalStore}.
 *
 * <p>VoxFlow 0.40.0 guarantees:
 * <ul>
 *   <li>Single source of truth across reader, editor, search, and export.</li>
 *   <li>Automatic local draft persistence in {@code note_drafts} across edits,
 *       pauses, and configuration changes ({@code fontScale}, {@code uiMode}, rotation).</li>
 *   <li>Explicit error protection when SQLite save fails (never closes editor or fakes success).</li>
 *   <li>Per-document AI consent disclosure with recipient and glossary count, no cross-document
 *       custom prompt leakage, line-by-line conflict view ("Sent" vs "Now") disallowing stale
 *       overwrite/append, and one-tap Undo for applied AI changes.</li>
 *   <li>15-second Undo whole-note deletion via {@link DeletionFinalizer}.</li>
 * </ul>
 */
public class NoteEditorActivity extends AppCompatActivity {
    public static final String EXTRA_ENTRY_ID = "entry_id";
    public static final String EXTRA_DRAFT_UUID = "draft_uuid";

    private static final String STATE_ENTRY_ID = "state_entry_id";
    private static final String STATE_DRAFT_UUID = "state_draft_uuid";
    private static final String STATE_EDIT_MODE = "state_edit_mode";
    private static final String STATE_HAS_EXPLICIT_TITLE = "state_explicit_title";
    private static final String STATE_TITLE = "state_title";
    private static final String STATE_BODY = "state_body";
    private static final String STATE_CURSOR_START = "state_cursor_start";
    private static final String STATE_CURSOR_END = "state_cursor_end";
    private static final String STATE_BASE_REV = "state_base_rev";

    private JournalStore store;
    private Markwon markwon;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private long entryId = -1L;
    private int baseRevision = 1;
    private String draftUuid = "";
    private boolean hasExplicitTitle = false;
    private boolean initialHasExplicitTitle = false;
    private boolean suppressTitleWatch = false;
    private boolean deleted = false;
    private boolean editMode = true;
    private String initialTitle = "";
    private String initialBody = "";
    private String lastPreAiBody = null;
    private long aiRequestSeq = 0L;
    private final Runnable draftSaveRunnable = this::saveDraftNow;

    private TextView screenTitle;
    private View noteSearchToggleBtn;
    private View noteMoreBtn;
    private View noteSearchRow;
    private View noteSearchPrevBtn;
    private View noteSearchNextBtn;
    private ScrollView contentScroll;
    private View previewContainer;
    private TextView previewTitleView;
    private View previewTitleDivider;
    private TextView previewBodyView;
    private LinearLayout previewSectionsContainer;
    private TextView outlineButton;
    private EditText noteSearchInput;
    private TextView noteSearchCount;
    private View noteSearchClearBtn;
    private View editContainer;
    private EditText titleInput;
    private EditText bodyInput;
    private View mdToolbar;
    private TextView statsText;
    private View bottomBar;
    private MaterialButton saveButton;
    private View aiProgressCard;
    private WaveformView aiWaveform;
    private PostProcessor.Task aiTask;
    private String noteSearchQuery = "";
    private int activeNoteSearchHit = 0;
    private final List<NoteSearchHit> noteSearchHits = new ArrayList<>();
    private final Set<Integer> collapsedH2Sections = new HashSet<>();
    private final List<View> renderedSectionViews = new ArrayList<>();
    private final List<TextView> renderedSectionBodies = new ArrayList<>();

    private static final class NoteSearchHit {
        final TextView targetView;
        final int charOffset;
        final int sectionIndex;

        NoteSearchHit(TextView targetView, int charOffset, int sectionIndex) {
            this.targetView = targetView;
            this.charOffset = charOffset;
            this.sectionIndex = sectionIndex;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_note_editor);
        store = JournalStore.get(this);
        markwon = VoxFlowMarkdown.create(this);

        screenTitle = findViewById(R.id.txt_note_screen_title);
        noteSearchToggleBtn = findViewById(R.id.btn_note_search);
        noteMoreBtn = findViewById(R.id.btn_note_more);
        noteSearchRow = findViewById(R.id.row_note_search);
        noteSearchPrevBtn = findViewById(R.id.btn_note_search_prev);
        noteSearchNextBtn = findViewById(R.id.btn_note_search_next);
        contentScroll = findViewById(R.id.note_content_scroll);
        previewContainer = findViewById(R.id.note_preview_container);
        previewTitleView = findViewById(R.id.txt_note_title_preview);
        previewTitleDivider = findViewById(R.id.divider_note_title_preview);
        previewBodyView = findViewById(R.id.txt_note_body_preview);
        previewSectionsContainer = findViewById(R.id.note_preview_sections_container);
        outlineButton = findViewById(R.id.btn_note_outline);
        noteSearchInput = findViewById(R.id.input_note_search);
        noteSearchCount = findViewById(R.id.txt_note_search_count);
        noteSearchClearBtn = findViewById(R.id.btn_clear_note_search);
        editContainer = findViewById(R.id.note_edit_container);
        titleInput = findViewById(R.id.input_note_title);
        bodyInput = findViewById(R.id.input_note_body);
        mdToolbar = findViewById(R.id.note_md_toolbar);
        statsText = findViewById(R.id.txt_note_stats);
        bottomBar = findViewById(R.id.note_bottom_bar);
        saveButton = findViewById(R.id.btn_note_save);
        aiProgressCard = findViewById(R.id.card_note_ai_progress);
        aiWaveform = findViewById(R.id.note_ai_waveform);

        MarkdownToolbarHelper.bind(mdToolbar, bodyInput);

        if (savedInstanceState != null) {
            entryId = savedInstanceState.getLong(STATE_ENTRY_ID, -1L);
            draftUuid = savedInstanceState.getString(STATE_DRAFT_UUID, UUID.randomUUID().toString());
            editMode = savedInstanceState.getBoolean(STATE_EDIT_MODE, true);
            hasExplicitTitle = savedInstanceState.getBoolean(STATE_HAS_EXPLICIT_TITLE, false);
            baseRevision = savedInstanceState.getInt(STATE_BASE_REV, 1);
            String savedTitle = savedInstanceState.getString(STATE_TITLE, "");
            String savedBody = savedInstanceState.getString(STATE_BODY, "");
            int cStart = savedInstanceState.getInt(STATE_CURSOR_START, 0);
            int cEnd = savedInstanceState.getInt(STATE_CURSOR_END, 0);

            if (entryId > 0) {
                JournalEntry stored = store.getById(entryId);
                if (stored != null) {
                    initialTitle = storedEditableTitle(stored);
                    initialHasExplicitTitle = stored.hasExplicitTitle;
                    initialBody = stored.body;
                    if (baseRevision <= 0) baseRevision = stored.revision;
                    screenTitle.setText("");
                }
            }
            noteSearchQuery = savedInstanceState.getString("note_search_query", "");
            int[] collapsedArr = savedInstanceState.getIntArray("collapsed_h2");
            if (collapsedArr != null) {
                for (int idx : collapsedArr) collapsedH2Sections.add(idx);
            }
            if (!noteSearchQuery.isEmpty() && noteSearchInput != null) {
                if (noteSearchRow != null) noteSearchRow.setVisibility(View.VISIBLE);
                noteSearchInput.setText(noteSearchQuery);
            }
            setTitleSilently(savedTitle);
            bodyInput.setText(savedBody);
            int safeStart = Math.max(0, Math.min(cStart, savedBody.length()));
            int safeEnd = Math.max(safeStart, Math.min(cEnd, savedBody.length()));
            bodyInput.setSelection(safeStart, safeEnd);
        } else {
            loadInitialDocument();
        }

        findViewById(R.id.btn_back).setOnClickListener(v -> handleExitRequest());
        saveButton.setOnClickListener(v -> {
            if (editMode) {
                saveExplicitly();
            } else {
                setEditMode(true);
            }
        });
        findViewById(R.id.btn_note_ai).setOnClickListener(v -> openAiPicker());
        findViewById(R.id.btn_note_ai_cancel).setOnClickListener(v -> confirmCancelAi());
        if (noteSearchToggleBtn != null) {
            noteSearchToggleBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                if (editMode) {
                    setEditMode(false);
                }
                if (noteSearchRow == null) return;
                boolean show = noteSearchRow.getVisibility() != View.VISIBLE;
                noteSearchRow.setVisibility(show ? View.VISIBLE : View.GONE);
                if (show && noteSearchInput != null) {
                    noteSearchInput.requestFocus();
                    InputMethodManager imm = getSystemService(InputMethodManager.class);
                    if (imm != null) imm.showSoftInput(noteSearchInput, InputMethodManager.SHOW_IMPLICIT);
                } else if (!show && noteSearchInput != null) {
                    noteSearchInput.setText("");
                    hideKeyboard();
                }
            });
        }
        if (noteMoreBtn != null) {
            noteMoreBtn.setOnClickListener(this::showOverflowMenu);
        }
        if (noteSearchPrevBtn != null) {
            noteSearchPrevBtn.setOnClickListener(v -> stepNoteSearchHit(-1));
        }
        if (noteSearchNextBtn != null) {
            noteSearchNextBtn.setOnClickListener(v -> stepNoteSearchHit(1));
        }
        if (outlineButton != null) {
            outlineButton.setOnClickListener(v -> showOutlineSheet());
        }
        if (noteSearchInput != null) {
            noteSearchInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    noteSearchQuery = s == null ? "" : s.toString().trim();
                    activeNoteSearchHit = 0;
                    if (noteSearchClearBtn != null) {
                        noteSearchClearBtn.setVisibility(noteSearchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                    }
                    if (!editMode) {
                        renderPreview();
                        if (!noteSearchHits.isEmpty()) {
                            scrollToNoteSearchHit(0);
                        }
                    }
                }
            });
        }
        if (noteSearchClearBtn != null) {
            noteSearchClearBtn.setOnClickListener(v -> {
                if (noteSearchInput != null) noteSearchInput.setText("");
            });
        }

        titleInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (!suppressTitleWatch) {
                    hasExplicitTitle = s != null && !s.toString().trim().isEmpty();
                    scheduleDraftSave();
                }
            }
        });

        bodyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                updateStats();
                scheduleDraftSave();
            }
        });

        applyModeUi(false);
        if (editMode && entryId <= 0 && savedInstanceState == null) {
            bodyInput.requestFocus();
        }
        updateStats();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                handleExitRequest();
            }
        });
    }

    private void loadInitialDocument() {
        String incomingDraftUuid = getIntent().getStringExtra(EXTRA_DRAFT_UUID);
        if (incomingDraftUuid != null && !incomingDraftUuid.isEmpty()) {
            JournalStore.NoteDraft draft = store.getDraftByUuid(incomingDraftUuid);
            if (draft != null) {
                draftUuid = draft.draftUuid;
                entryId = draft.entryId > 0 ? draft.entryId : -1L;
                baseRevision = Math.max(1, draft.baseRevision);
                hasExplicitTitle = draft.hasExplicitTitle;
                setTitleSilently(draft.title);
                bodyInput.setText(draft.body);
                int len = draft.body.length();
                bodyInput.setSelection(Math.min(draft.cursorStart, len), Math.min(draft.cursorEnd, len));
                if (entryId > 0) {
                    JournalEntry stored = store.getById(entryId);
                    if (stored != null) {
                        initialTitle = storedEditableTitle(stored);
                        initialHasExplicitTitle = stored.hasExplicitTitle;
                        initialBody = stored.body;
                        screenTitle.setText("");
                        if (!isDraftDifferentFromEntry(draft, stored)) {
                            store.deleteDraft(draft.draftUuid);
                            baseRevision = stored.revision;
                            hasExplicitTitle = stored.hasExplicitTitle;
                            setTitleSilently(initialTitle);
                            bodyInput.setText(stored.body);
                            editMode = stored.body.trim().isEmpty() && !stored.hasExplicitTitle;
                            return;
                        }
                    }
                }
                editMode = true;
                makeAnchoredSnackbar(R.string.note_draft_restored, Snackbar.LENGTH_SHORT).show();
                return;
            }
        }

        entryId = getIntent().getLongExtra(EXTRA_ENTRY_ID, -1L);
        draftUuid = UUID.randomUUID().toString();
        if (entryId > 0) {
            JournalEntry entry = store.getById(entryId);
            if (entry != null) {
                initialTitle = storedEditableTitle(entry);
                initialHasExplicitTitle = entry.hasExplicitTitle;
                initialBody = entry.body;
                baseRevision = entry.revision;
                hasExplicitTitle = entry.hasExplicitTitle;
                screenTitle.setText("");

                JournalStore.NoteDraft existingDraft = store.getDraftByEntryId(entryId);
                if (existingDraft != null && isDraftDifferentFromEntry(existingDraft, entry)) {
                    draftUuid = existingDraft.draftUuid;
                    // Preserve original draft revision so persist() detects concurrent DB edits!
                    baseRevision = existingDraft.baseRevision > 0 ? existingDraft.baseRevision : entry.revision;
                    hasExplicitTitle = existingDraft.hasExplicitTitle;
                    setTitleSilently(existingDraft.hasExplicitTitle ? existingDraft.title : "");
                    bodyInput.setText(existingDraft.body);
                    editMode = true;
                    makeAnchoredSnackbar(R.string.note_draft_restored, Snackbar.LENGTH_SHORT).show();
                } else {
                    if (existingDraft != null) {
                        // Clean up stale/false drafts that match the saved note canonically.
                        store.deleteDraft(existingDraft.draftUuid);
                    }
                    setTitleSilently(initialTitle);
                    bodyInput.setText(entry.body);
                    editMode = entry.body.trim().isEmpty() && !entry.hasExplicitTitle;
                }
                return;
            }
            entryId = -1L;
        }
        initialTitle = "";
        initialHasExplicitTitle = false;
        initialBody = "";
        hasExplicitTitle = false;
        editMode = true;
    }

    private void setTitleSilently(String value) {
        suppressTitleWatch = true;
        titleInput.setText(value == null ? "" : value);
        suppressTitleWatch = false;
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putLong(STATE_ENTRY_ID, entryId);
        outState.putString(STATE_DRAFT_UUID, draftUuid);
        outState.putBoolean(STATE_EDIT_MODE, editMode);
        outState.putBoolean(STATE_HAS_EXPLICIT_TITLE, hasExplicitTitle);
        outState.putInt(STATE_BASE_REV, baseRevision);
        outState.putString(STATE_TITLE, titleInput.getText() == null ? "" : titleInput.getText().toString());
        outState.putString(STATE_BODY, bodyInput.getText() == null ? "" : bodyInput.getText().toString());
        outState.putInt(STATE_CURSOR_START, Math.max(0, bodyInput.getSelectionStart()));
        outState.putInt(STATE_CURSOR_END, Math.max(0, bodyInput.getSelectionEnd()));
        outState.putString("note_search_query", noteSearchQuery);
        int[] arr = new int[collapsedH2Sections.size()];
        int k = 0;
        for (Integer idx : collapsedH2Sections) arr[k++] = idx;
        outState.putIntArray("collapsed_h2", arr);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(draftSaveRunnable);
        if (!deleted) {
            saveDraftNow();
        }
    }

    private void scheduleDraftSave() {
        mainHandler.removeCallbacks(draftSaveRunnable);
        mainHandler.postDelayed(draftSaveRunnable, 400L);
    }

    static String storedEditableTitle(JournalEntry entry) {
        if (entry == null || !entry.hasExplicitTitle || entry.title == null) return "";
        return entry.title.trim();
    }

    static boolean hasNoteEdits(String curTitleRaw, boolean curExplicit, String curBody,
                                String baseEditableTitle, boolean baseExplicit, String baseBody) {
        String normCurTitle = curExplicit && curTitleRaw != null ? curTitleRaw.trim() : "";
        String normBaseTitle = baseExplicit && baseEditableTitle != null ? baseEditableTitle.trim() : "";
        String normCurBody = curBody == null ? "" : curBody;
        String normBaseBody = baseBody == null ? "" : baseBody;
        return curExplicit != baseExplicit
                || !normCurTitle.equals(normBaseTitle)
                || !normCurBody.equals(normBaseBody);
    }

    static boolean isDraftDifferentFromEntry(JournalStore.NoteDraft draft, JournalEntry entry) {
        if (draft == null || entry == null) return false;
        return hasNoteEdits(
                draft.title, draft.hasExplicitTitle, draft.body,
                storedEditableTitle(entry), entry.hasExplicitTitle, entry.body);
    }

    private void saveDraftNow() {
        if (deleted || draftUuid == null || draftUuid.isEmpty()) return;
        String title = hasExplicitTitle && titleInput.getText() != null
                ? titleInput.getText().toString() : "";
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        boolean hasUnsavedChanges = hasNoteEdits(
                title, hasExplicitTitle, body,
                initialTitle, initialHasExplicitTitle, initialBody);
        if (!hasUnsavedChanges || (!hasExplicitTitle && body.trim().isEmpty())) {
            store.deleteDraft(draftUuid);
            return;
        }
        int s = Math.max(0, bodyInput.getSelectionStart());
        int e = Math.max(s, bodyInput.getSelectionEnd());
        store.upsertDraft(new JournalStore.NoteDraft(
                draftUuid,
                Math.max(0L, entryId),
                baseRevision,
                title,
                hasExplicitTitle,
                body,
                s,
                e,
                System.currentTimeMillis()));
    }

    private void handleExitRequest() {
        if (aiTask != null) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.note_ai_picker_title)
                    .setMessage(R.string.note_ai_edited_notice)
                    .setNegativeButton(R.string.variant_cancel, null)
                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                        cancelAiNow();
                        finishWithAutoSave();
                    })
                    .show();
            return;
        }
        finishWithAutoSave();
    }

    private void toggleEditMode() {
        if (editMode) {
            if (!persistIfChanged()) return;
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
            if (outlineButton != null) outlineButton.setVisibility(View.GONE);
            if (noteSearchRow != null) noteSearchRow.setVisibility(View.GONE);
            if (noteSearchToggleBtn != null) noteSearchToggleBtn.setVisibility(View.GONE);
            screenTitle.setText("");
            editContainer.setVisibility(View.VISIBLE);
            mdToolbar.setVisibility(View.VISIBLE);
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
            screenTitle.setText("");
            if (noteSearchToggleBtn != null) noteSearchToggleBtn.setVisibility(View.VISIBLE);
            saveButton.setText(R.string.md_mode_edit);
            renderPreview();
        }
    }

    private void showOverflowMenu(View anchor) {
        Haptics.keyTap(anchor);
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        final int ID_COPY = 1;
        final int ID_SHARE = 2;
        final int ID_INFO = 3;
        final int ID_DELETE = 4;
        menu.getMenu().add(0, ID_COPY, 0, R.string.journal_copy);
        menu.getMenu().add(0, ID_SHARE, 1, R.string.note_share);
        menu.getMenu().add(0, ID_INFO, 2, R.string.note_info_action);
        if (entryId > 0) {
            menu.getMenu().add(0, ID_DELETE, 3, R.string.journal_delete);
        }
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == ID_COPY) {
                copyNote();
                return true;
            } else if (id == ID_SHARE) {
                shareNote();
                return true;
            } else if (id == ID_INFO) {
                showNoteInfoDialog();
                return true;
            } else if (id == ID_DELETE) {
                confirmDelete();
                return true;
            }
            return false;
        });
        menu.show();
    }

    private void showNoteInfoDialog() {
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        int words = JournalActivity.countWords(body);
        int chars = body.length();
        JournalEntry stored = entryId > 0 ? store.getById(entryId) : null;
        java.text.DateFormat df = java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.SHORT, java.text.DateFormat.SHORT);
        String created = stored != null && stored.createdAt > 0
                ? df.format(new java.util.Date(stored.createdAt)) : "-";
        String updated = stored != null && stored.updatedAt > 0
                ? df.format(new java.util.Date(stored.updatedAt)) : "-";
        int rev = stored != null ? stored.revision : baseRevision;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.note_info_title)
                .setMessage(getString(R.string.note_info_body, words, chars, created, updated, rev))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private NoteOutlineHelper.VisibleTextExtractor markwonVisibleExtractor() {
        return md -> {
            if (md == null || md.isEmpty()) return "";
            return markwon != null ? markwon.toMarkdown(md).toString() : NoteOutlineHelper.visibleText(md);
        };
    }

    private void renderPreview() {
        String title = hasExplicitTitle && titleInput.getText() != null
                ? titleInput.getText().toString().trim() : "";
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        // Auto-derived title is only for the list; in reading mode show a title header ONLY
        // when the user provided an explicit title (or when body is empty), preventing duplicate first line.
        if (hasExplicitTitle && !title.isEmpty()) {
            previewTitleView.setText(title);
            previewTitleView.setVisibility(View.VISIBLE);
            if (previewTitleDivider != null) previewTitleDivider.setVisibility(View.VISIBLE);
        } else if (body.trim().isEmpty()) {
            previewTitleView.setText(R.string.journal_note_untitled);
            previewTitleView.setVisibility(View.VISIBLE);
            if (previewTitleDivider != null) previewTitleDivider.setVisibility(View.VISIBLE);
        } else {
            previewTitleView.setText("");
            previewTitleView.setVisibility(View.GONE);
            if (previewTitleDivider != null) previewTitleDivider.setVisibility(View.GONE);
        }

        NoteOutlineHelper.VisibleTextExtractor extractor = markwonVisibleExtractor();
        NoteOutlineHelper.Document doc = NoteOutlineHelper.parse(body, extractor);
        if (outlineButton != null) {
            outlineButton.setVisibility(doc.headings.isEmpty() ? View.GONE : View.VISIBLE);
        }

        renderedSectionViews.clear();
        renderedSectionBodies.clear();
        noteSearchHits.clear();
        int highlightBg = getColor(R.color.md_primary_container);
        int highlightInk = getColor(R.color.md_on_primary_container);
        int totalMatches = 0;

        if (doc.hasH2Sections && previewSectionsContainer != null) {
            previewBodyView.setVisibility(View.GONE);
            previewBodyView.setText(extractor.extract(body));
            previewSectionsContainer.setVisibility(View.VISIBLE);
            previewSectionsContainer.removeAllViews();

            float d = getResources().getDisplayMetrics().density;
            int onSurface = MaterialColors.getColor(previewSectionsContainer,
                    com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
            int muted = MaterialColors.getColor(previewSectionsContainer,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);

            for (NoteOutlineHelper.Section sec : doc.sections) {
                LinearLayout secBox = new LinearLayout(this);
                secBox.setOrientation(LinearLayout.VERTICAL);
                boolean collapsed = NoteOutlineHelper.isCollapsed(sec, collapsedH2Sections, noteSearchQuery, extractor);

                if (sec.isH2()) {
                    LinearLayout header = new LinearLayout(this);
                    header.setOrientation(LinearLayout.HORIZONTAL);
                    header.setGravity(Gravity.CENTER_VERTICAL);
                    header.setMinimumHeight(Math.round(44 * d));
                    header.setPadding(0, Math.round(10 * d), 0, Math.round(6 * d));
                    header.setClickable(true);
                    header.setFocusable(true);

                    TextView chevron = new TextView(this);
                    chevron.setText(collapsed ? "\u25B8" : "\u25BE");
                    chevron.setTextColor(muted);
                    chevron.setTextSize(16f);
                    chevron.setPadding(0, 0, Math.round(8 * d), 0);
                    header.addView(chevron);

                    TextView h2View = new TextView(this);
                    h2View.setLayoutParams(new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    String h2Visible = extractor.extract(sec.h2RawLine != null ? sec.h2RawLine : "## " + sec.h2Title).trim();
                    CharSequence h2Text = !noteSearchQuery.isEmpty()
                            ? JournalSearchMatch.highlightMatch(h2Visible, noteSearchQuery, highlightBg, highlightInk)
                            : h2Visible;
                    if (!noteSearchQuery.isEmpty()) {
                        totalMatches += collectSearchHits(h2View, h2Visible, noteSearchQuery, sec.index);
                    }
                    h2View.setText(h2Text);
                    h2View.setTextColor(onSurface);
                    h2View.setTextSize(18f);
                    h2View.setTypeface(null, android.graphics.Typeface.BOLD);
                    header.addView(h2View);

                    final int secIdx = sec.index;
                    header.setOnClickListener(v -> {
                        if (collapsedH2Sections.contains(secIdx)) {
                            collapsedH2Sections.remove(secIdx);
                        } else {
                            collapsedH2Sections.add(secIdx);
                        }
                        renderPreview();
                    });
                    secBox.addView(header);
                }

                TextView secBody = null;
                if (!collapsed && !sec.bodyMarkdown.trim().isEmpty()) {
                    secBody = new TextView(this);
                    secBody.setTextColor(onSurface);
                    secBody.setTextSize(16f);
                    secBody.setLineSpacing(0f, 1.25f);
                    secBody.setTextIsSelectable(true);
                    final int secIdx = sec.index;
                    final TextView boundSecBody = secBody;
                    VoxFlowMarkdown.render(markwon, secBody, sec.bodyMarkdown, updatedSec -> {
                        // Always re-parse live bodyInput so toggling tasks across different H2 sections
                        // never overwrites earlier checkmarks!
                        String liveBody = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
                        NoteOutlineHelper.Document freshDoc = NoteOutlineHelper.parse(liveBody, extractor);
                        if (secIdx >= 0 && secIdx < freshDoc.sections.size()) {
                            String fullUpdated = NoteOutlineHelper.replaceSectionBody(freshDoc, secIdx, updatedSec);
                            bodyInput.setText(fullUpdated);
                            persistIfChanged();
                            updateStats();
                        }
                        if (!noteSearchQuery.isEmpty()) {
                            applyVisibleSearchHighlight(boundSecBody, noteSearchQuery, highlightBg, highlightInk);
                        }
                    });
                    if (!noteSearchQuery.isEmpty()) {
                        totalMatches += collectSearchHits(
                                secBody, secBody.getText().toString(), noteSearchQuery, sec.index);
                        applyVisibleSearchHighlight(secBody, noteSearchQuery, highlightBg, highlightInk);
                    }
                    secBox.addView(secBody);
                }
                renderedSectionViews.add(secBox);
                renderedSectionBodies.add(secBody);
                previewSectionsContainer.addView(secBox);
            }
        } else {
            if (previewSectionsContainer != null) {
                previewSectionsContainer.setVisibility(View.GONE);
            }
            previewBodyView.setVisibility(View.VISIBLE);
            VoxFlowMarkdown.render(markwon, previewBodyView, body, updated -> {
                bodyInput.setText(updated);
                persistIfChanged();
                updateStats();
                if (!noteSearchQuery.isEmpty()) {
                    applyVisibleSearchHighlight(previewBodyView, noteSearchQuery, highlightBg, highlightInk);
                }
            });
            if (!noteSearchQuery.isEmpty()) {
                totalMatches = collectSearchHits(
                        previewBodyView, previewBodyView.getText().toString(), noteSearchQuery, -1);
                applyVisibleSearchHighlight(previewBodyView, noteSearchQuery, highlightBg, highlightInk);
            }
        }

        if (activeNoteSearchHit >= noteSearchHits.size()) {
            activeNoteSearchHit = 0;
        }
        updateNoteSearchNavUi(totalMatches);
    }

    private int collectSearchHits(TextView tv, String text, String query, int sectionIndex) {
        if (tv == null || text == null || query == null || query.isEmpty()) return 0;
        String hay = text.toLowerCase(java.util.Locale.ROOT);
        String needle = query.toLowerCase(java.util.Locale.ROOT);
        int count = 0;
        int idx = 0;
        while ((idx = hay.indexOf(needle, idx)) >= 0) {
            noteSearchHits.add(new NoteSearchHit(tv, idx, sectionIndex));
            count++;
            idx += needle.length();
        }
        return count;
    }

    private void updateNoteSearchNavUi(int totalMatches) {
        boolean hasQuery = !noteSearchQuery.isEmpty();
        if (noteSearchCount != null) {
            if (hasQuery) {
                noteSearchCount.setVisibility(View.VISIBLE);
                if (totalMatches > 0) {
                    noteSearchCount.setText(getString(
                            R.string.search_match_pos, activeNoteSearchHit + 1, totalMatches));
                } else {
                    noteSearchCount.setText(getString(R.string.note_search_matches, 0));
                }
            } else {
                noteSearchCount.setVisibility(View.GONE);
            }
        }
        int navVis = hasQuery && totalMatches > 0 ? View.VISIBLE : View.GONE;
        if (noteSearchPrevBtn != null) noteSearchPrevBtn.setVisibility(navVis);
        if (noteSearchNextBtn != null) noteSearchNextBtn.setVisibility(navVis);
    }

    private void stepNoteSearchHit(int delta) {
        if (noteSearchHits.isEmpty()) return;
        Haptics.keyTap(noteSearchNextBtn);
        activeNoteSearchHit = (activeNoteSearchHit + delta + noteSearchHits.size()) % noteSearchHits.size();
        updateNoteSearchNavUi(noteSearchHits.size());
        scrollToNoteSearchHit(activeNoteSearchHit);
    }

    private void scrollToNoteSearchHit(int index) {
        if (contentScroll == null || contentScroll.getChildCount() == 0
                || index < 0 || index >= noteSearchHits.size()) {
            return;
        }
        NoteSearchHit hit = noteSearchHits.get(index);
        View scrollRoot = contentScroll.getChildAt(0);
        contentScroll.post(() -> {
            int y = offsetTopRelativeTo(hit.targetView, scrollRoot);
            if (hit.targetView.getLayout() != null && hit.charOffset < hit.targetView.length()) {
                int line = hit.targetView.getLayout().getLineForOffset(hit.charOffset);
                y += hit.targetView.getLayout().getLineTop(line);
            }
            contentScroll.smoothScrollTo(0, Math.max(0, y - 48));
        });
    }

    /**
     * Highlights case-insensitive occurrences of {@code query} directly on the rendered
     * Markdown {@link android.text.Spannable}, preserving all formatting and interactive spans.
     */
    private static void applyVisibleSearchHighlight(TextView tv, String query,
                                                    int bgColor, int inkColor) {
        if (tv == null || query == null || query.trim().isEmpty()) return;
        CharSequence existing = tv.getText();
        if (existing == null || existing.length() == 0) return;
        String hay = existing.toString().toLowerCase(java.util.Locale.ROOT);
        String needle = query.trim().toLowerCase(java.util.Locale.ROOT);
        if (!hay.contains(needle)) return;

        SpannableStringBuilder ssb = new SpannableStringBuilder(existing);
        int idx = 0;
        while ((idx = hay.indexOf(needle, idx)) >= 0) {
            int end = idx + needle.length();
            ssb.setSpan(new BackgroundColorSpan(bgColor), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new android.text.style.ForegroundColorSpan(inkColor),
                    idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            idx = end;
        }
        tv.setText(ssb, TextView.BufferType.SPANNABLE);
    }

    private void showOutlineSheet() {
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        NoteOutlineHelper.Document doc = NoteOutlineHelper.parse(body, markwonVisibleExtractor());
        if (doc.headings.isEmpty()) return;
        String[] labels = new String[doc.headings.size()];
        for (int i = 0; i < doc.headings.size(); i++) {
            NoteOutlineHelper.HeadingItem h = doc.headings.get(i);
            String indent = h.level == 3 ? "    " : (h.level == 2 ? "  " : "");
            labels[i] = indent + h.visibleTitle;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.note_toc_title)
                .setItems(labels, (d, which) -> {
                    NoteOutlineHelper.HeadingItem item = doc.headings.get(which);
                    collapsedH2Sections.remove(item.sectionIndex);
                    renderPreview();
                    scrollToHeading(doc, item);
                })
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }

    private void scrollToHeading(NoteOutlineHelper.Document doc, NoteOutlineHelper.HeadingItem item) {
        if (contentScroll == null || contentScroll.getChildCount() == 0) return;
        View scrollRoot = contentScroll.getChildAt(0);
        contentScroll.post(() -> {
            if (doc.hasH2Sections
                    && item.sectionIndex >= 0
                    && item.sectionIndex < renderedSectionViews.size()) {
                View secView = renderedSectionViews.get(item.sectionIndex);
                int y = offsetTopRelativeTo(secView, scrollRoot);
                if (item.level != 2 && item.sectionIndex < renderedSectionBodies.size()) {
                    TextView secBody = renderedSectionBodies.get(item.sectionIndex);
                    if (secBody != null) {
                        int intraOffset = findHeadingOffsetInTextView(
                                secBody, item.level, item.visibleTitle, item.sectionOccurrenceIndex);
                        if (intraOffset >= 0) {
                            y = offsetTopRelativeTo(secBody, scrollRoot) + intraOffset;
                        }
                    }
                }
                contentScroll.smoothScrollTo(0, Math.max(0, y));
            } else if (previewBodyView != null) {
                int baseY = offsetTopRelativeTo(previewBodyView, scrollRoot);
                int intra = findHeadingOffsetInTextView(
                        previewBodyView, item.level, item.visibleTitle, item.occurrenceIndex);
                contentScroll.smoothScrollTo(0, Math.max(0, baseY + Math.max(0, intra)));
            }
        });
    }

    private static int offsetTopRelativeTo(View target, View ancestor) {
        int y = 0;
        View cur = target;
        while (cur != null && cur != ancestor) {
            y += cur.getTop();
            android.view.ViewParent parent = cur.getParent();
            cur = parent instanceof View ? (View) parent : null;
        }
        return y;
    }

    /**
     * Locates the exact line offset of a rendered {@link HeadingSpan} matching
     * {@code expectedLevel} and {@code headingText}, avoiding false matches in body paragraphs.
     */
    private static int findHeadingOffsetInTextView(TextView tv, int expectedLevel,
                                                   String headingText, int occurrence) {
        if (tv == null || tv.getLayout() == null || headingText == null || headingText.isEmpty()) return -1;
        CharSequence raw = tv.getText();
        if (!(raw instanceof Spanned)) return -1;
        Spanned spanned = (Spanned) raw;
        HeadingSpan[] spans = spanned.getSpans(0, spanned.length(), HeadingSpan.class);
        if (spans == null || spans.length == 0) return -1;
        java.util.Arrays.sort(spans, (a, b) -> Integer.compare(spanned.getSpanStart(a), spanned.getSpanStart(b)));
        String needle = headingText.trim().toLowerCase(java.util.Locale.ROOT);
        int seen = 0;
        for (HeadingSpan span : spans) {
            if (span.getLevel() != expectedLevel) continue;
            int start = spanned.getSpanStart(span);
            int end = spanned.getSpanEnd(span);
            if (start < 0 || end <= start) continue;
            String spanText = spanned.subSequence(start, end).toString().trim().toLowerCase(java.util.Locale.ROOT);
            if (spanText.equals(needle)) {
                if (seen == occurrence) {
                    int line = tv.getLayout().getLineForOffset(start);
                    return tv.getLayout().getLineTop(line);
                }
                seen++;
            }
        }
        return -1;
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
        String title = hasExplicitTitle && titleInput.getText() != null
                ? titleInput.getText().toString().trim() : "";
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        if (title.isEmpty() && body.trim().isEmpty()) {
            makeAnchoredSnackbar(R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        if (entryId > 0 && !hasNoteEdits(
                title, hasExplicitTitle, body,
                initialTitle, initialHasExplicitTitle, initialBody)) {
            store.deleteDraft(draftUuid);
            Haptics.keyTap(saveButton);
            setEditMode(false);
            return;
        }
        if (!persist(title, body)) {
            showSaveFailureBanner();
            return;
        }
        Haptics.keyTap(saveButton);
        setEditMode(false);
        makeAnchoredSnackbar(R.string.note_saved, Snackbar.LENGTH_SHORT).show();
    }

    private boolean persistIfChanged() {
        if (deleted) return true;
        String title = hasExplicitTitle && titleInput.getText() != null
                ? titleInput.getText().toString().trim() : "";
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        boolean changed = hasNoteEdits(
                title, hasExplicitTitle, body,
                initialTitle, initialHasExplicitTitle, initialBody);
        if (changed && (!title.isEmpty() || !body.trim().isEmpty())) {
            boolean ok = persist(title, body);
            if (!ok) {
                showSaveFailureBanner();
                return false;
            }
        }
        return true;
    }

    private void finishWithAutoSave() {
        if (!persistIfChanged()) {
            // SQLite failed: keep editor open so the user can copy their text!
            return;
        }
        finish();
    }

    private boolean persist(String explicitTitle, String body) {
        String resolvedTitle = JournalEntry.deriveNoteTitle(
                hasExplicitTitle ? explicitTitle : "",
                body,
                getString(R.string.journal_note_untitled));
        boolean ok;
        if (entryId > 0) {
            ok = baseRevision > 0
                    ? store.updateNoteBodyIfRevisionMatches(entryId, resolvedTitle, hasExplicitTitle, body, baseRevision)
                    : store.updateNote(entryId, resolvedTitle, hasExplicitTitle, body);
        } else {
            long id = store.insertNote(resolvedTitle, hasExplicitTitle, body);
            ok = id > 0;
            if (ok) {
                entryId = id;
                screenTitle.setText("");
            }
        }
        if (ok) {
            JournalEntry stored = store.getById(entryId);
            if (stored != null) baseRevision = stored.revision;
            initialTitle = hasExplicitTitle ? explicitTitle : "";
            initialHasExplicitTitle = hasExplicitTitle;
            initialBody = body;
            store.deleteDraft(draftUuid);
        }
        return ok;
    }

    private void showSaveFailureBanner() {
        JournalEntry live = entryId > 0 ? store.getById(entryId) : null;
        if (entryId > 0 && (live == null || live.revision != baseRevision)) {
            String title = hasExplicitTitle && titleInput.getText() != null
                    ? titleInput.getText().toString().trim() : "";
            String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.note_conflict_title)
                    .setMessage(R.string.note_revision_conflict_save_body)
                    .setNegativeButton(R.string.journal_copy, (d, w) -> copyNote())
                    .setPositiveButton(R.string.note_conflict_save_copy, (d, w) -> {
                        String copyTitle = JournalEntry.deriveNoteTitle(
                                title, body, getString(R.string.journal_note_untitled));
                        long copyId = store.insertNote(copyTitle, hasExplicitTitle, body);
                        if (copyId > 0) {
                            entryId = copyId;
                            JournalEntry created = store.getById(copyId);
                            baseRevision = created == null ? 1 : created.revision;
                            initialTitle = hasExplicitTitle ? title : "";
                            initialHasExplicitTitle = hasExplicitTitle;
                            initialBody = body;
                            store.deleteDraft(draftUuid);
                            makeAnchoredSnackbar(R.string.note_saved, Snackbar.LENGTH_SHORT).show();
                        } else {
                            makeAnchoredSnackbar(R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG)
                                    .setAction(R.string.journal_copy, v -> copyNote())
                                    .show();
                        }
                    })
                    .show();
            return;
        }
        makeAnchoredSnackbar(R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG)
                .setAction(R.string.journal_copy, v -> copyNote())
                .show();
    }

    private String composeExportText() {
        String title = hasExplicitTitle && titleInput.getText() != null
                ? titleInput.getText().toString().trim() : "";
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
        String title = hasExplicitTitle && titleInput.getText() != null
                ? titleInput.getText().toString().trim() : "";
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
            makeAnchoredSnackbar(R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("VoxFlow note", text));
            makeAnchoredSnackbar(R.string.note_copied, Snackbar.LENGTH_SHORT).show();
        }
    }

    private void shareNote() {
        String text = composeExportText();
        if (text.isEmpty()) {
            makeAnchoredSnackbar(R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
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
                            makeAnchoredSnackbar(R.string.md_share_failed, Snackbar.LENGTH_SHORT).show();
                        }
                    }
                })
                .show();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(draftSaveRunnable);
        cancelAiNow();
        super.onDestroy();
    }

    private void openAiPicker() {
        if (aiTask != null) return;
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString().trim();
        if (body.isEmpty()) {
            makeAnchoredSnackbar(R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        if (!PostProcessingSettings.isConfigured(this)) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.ai_setup_needed_title)
                    .setMessage(R.string.ai_setup_needed_body_note)
                    .setNegativeButton(R.string.variant_cancel, null)
                    .setPositiveButton(R.string.ai_setup_open, (d, w) ->
                            startActivity(new Intent(this, ConnectionActivity.class)))
                    .show();
            return;
        }
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        float d = getResources().getDisplayMetrics().density;
        int padH = Math.round(20 * d);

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

        String destination = PostProcessingSettings.displayHost(this) + " · " + PostProcessingSettings.getModel(this);
        TextView destView = new TextView(this);
        destView.setText(destination);
        destView.setTypeface(null, Typeface.BOLD);
        destView.setTextSize(13f);
        destView.setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface, 0xFF14161A));
        infoTextCol.addView(destView);

        int glossaryCount = VariantStore.glossaryCount(this);
        TextView discView = new TextView(this);
        discView.setText(glossaryCount > 0
                ? getString(R.string.note_ai_disclosure_glossary, glossaryCount)
                : getString(R.string.note_ai_disclosure));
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
                    confirmSendWholeNoteAndRun(getString(tpl.labelRes), tpl.instruction, body);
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

    /** Asks explicit confirmation once per server host+model; cleared on server/model change or consent reset. */
    private void confirmSendWholeNoteAndRun(String templateLabel, String instruction, String body) {
        final String consentedRecipient = PostProcessingSettings.recipientKey(this);
        final long currentRevocationEpoch = PostProcessingSettings.getGlobalRevocationEpoch(this);
        String promptTemplate = JournalAiTemplates.buildPromptTemplate(instruction, Collections.emptyList());
        final PostProcessor.Config consentedConfig = PostProcessor.Config.forJournalAnalysis(this, promptTemplate);
        if (PostProcessingSettings.isNoteAiDestinationConfirmedFor(this, consentedRecipient)) {
            runAiOnNote(templateLabel, instruction, body, consentedRecipient, consentedConfig);
            return;
        }
        String destination = PostProcessingSettings.displayHost(this) + " · " + PostProcessingSettings.getModel(this);
        int glossaryCount = VariantStore.glossaryCount(this);
        String disclosure = glossaryCount > 0
                ? getString(R.string.note_ai_disclosure_glossary, glossaryCount)
                : getString(R.string.note_ai_disclosure);
        new MaterialAlertDialogBuilder(this)
                .setTitle(templateLabel)
                .setMessage(destination + "\n\n" + disclosure + "\n\n" + getString(R.string.consent_remembered_hint))
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_ai_send_btn, (d, w) -> {
                    if (!consentedRecipient.equals(PostProcessingSettings.recipientKey(this))
                            || currentRevocationEpoch != PostProcessingSettings.getGlobalRevocationEpoch(this)) {
                        makeAnchoredSnackbar(R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                        return;
                    }
                    PostProcessingSettings.confirmNoteAiDestinationFor(this, consentedRecipient);
                    runAiOnNote(templateLabel, instruction, body, consentedRecipient, consentedConfig);
                })
                .show();
    }

    /** Custom prompt stays isolated per document (never prefilled from another note). */
    private void promptCustomAiOnNote(String body) {
        EditText input = new EditText(this);
        input.setHint(R.string.ai_custom_hint);
        input.setMinLines(2);

        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input);

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ai_custom_title)
                .setView(wrap)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_ai_send_btn, (d, w) -> {
                    String instr = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!instr.isEmpty()) {
                        confirmSendWholeNoteAndRun(
                                getString(R.string.ai_tpl_custom).replace("+ ", ""), instr, body);
                    }
                })
                .show();
    }

    private void runAiOnNote(String templateLabel, String instruction, String body,
                             String consentedRecipient, PostProcessor.Config config) {
        final String sentBody = body;
        final int sentRevision = baseRevision;
        final String sentRecipient = consentedRecipient;
        final long sentEntryId = entryId;
        final String sentDraftUuid = draftUuid;
        final long reqId = ++aiRequestSeq;

        if (!sentRecipient.equals(PostProcessingSettings.recipientKey(this))) {
            makeAnchoredSnackbar(R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
            return;
        }

        aiProgressCard.setVisibility(View.VISIBLE);
        aiWaveform.setWaveState(WaveformView.WaveState.POST_PROCESSING);

        aiTask = PostProcessor.run(body, config, true, (resultText, error) -> {
            aiTask = null;
            if (isFinishing() || isDestroyed() || deleted || reqId != aiRequestSeq) return;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);

            // Drop late response if document identity or recipient changed in flight.
            if (sentEntryId != entryId
                    || !sentDraftUuid.equals(draftUuid)
                    || !sentRecipient.equals(PostProcessingSettings.recipientKey(this))) {
                return;
            }
            if (error != null) {
                String friendly = PostProcessingFailure.describe(this, error, config.timeoutMs);
                makeAnchoredSnackbar(getString(R.string.ai_error_prefix, friendly), Snackbar.LENGTH_LONG).show();
                return;
            }
            String cleaned = resultText == null ? "" : resultText.trim();
            if (cleaned.isEmpty()) return;
            showAiResultDialog(templateLabel, instruction, sentBody, sentRevision, cleaned);
        });
    }

    /** Backwards-compatible entry point used by existing UI tests. */
    void showAiResultDialog(String templateLabel, String sentBody, String result) {
        showAiResultDialog(templateLabel, "", sentBody, baseRevision, result);
    }

    void showAiResultDialog(String templateLabel, String instruction,
                            String sentBody, int sentRevision, String result) {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        float d = getResources().getDisplayMetrics().density;
        int padH = Math.round(20 * d);
        String currentBody = bodyInput.getText() == null ? "" : bodyInput.getText().toString().trim();
        JournalEntry liveDb = entryId > 0 ? store.getById(entryId) : null;
        boolean dbRevisionChanged = entryId > 0
                && (liveDb == null || liveDb.isDeleted() || (sentRevision > 0 && liveDb.revision != sentRevision));
        if (dbRevisionChanged && liveDb != null && !liveDb.isDeleted() && !liveDb.body.trim().equals(currentBody)) {
            currentBody = liveDb.body.trim();
        }
        boolean editedWhileWaiting = (sentBody != null && !sentBody.trim().equals(currentBody))
                || (sentRevision != baseRevision)
                || dbRevisionChanged;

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

        int mutedColor = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int onSurface = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int tonalBg = MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFFEFEFE9);

        TextView title = new TextView(this);
        title.setText(editedWhileWaiting
                ? getString(R.string.note_conflict_title)
                : getString(R.string.note_ai_result_title, templateLabel));
        title.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge);
        title.setTextColor(onSurface);
        root.addView(title);

        if (editedWhileWaiting) {
            // Line-by-line comparison of full "Sent" and "Now" texts (Handoff.md §2).
            int highlightBg = (0x30 << 24) | (getColor(R.color.status_warn) & 0x00FFFFFF);
            addLabeledDiffBox(root, d, getString(R.string.note_conflict_sent_label),
                    buildHighlightedDiff(sentBody == null ? "" : sentBody, currentBody, highlightBg),
                    mutedColor, onSurface, tonalBg);
            addLabeledDiffBox(root, d, getString(R.string.note_conflict_now_label),
                    buildHighlightedDiff(currentBody, sentBody == null ? "" : sentBody, highlightBg),
                    mutedColor, onSurface, tonalBg);

            // Disallow replacing or prepending stale AI output; provide safe resolution actions.
            if (instruction != null && !instruction.isEmpty()) {
                MaterialButton retryBtn = new MaterialButton(this);
                retryBtn.setText(R.string.note_conflict_retry_ai);
                retryBtn.setMinimumHeight(Math.round(48 * d));
                retryBtn.setCornerRadius(Math.round(16 * d));
                retryBtn.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.md_primary_container)));
                retryBtn.setTextColor(getColor(R.color.md_on_primary_container));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = Math.round(14 * d);
                retryBtn.setLayoutParams(rlp);
                final String bodyToRetry = currentBody;
                retryBtn.setOnClickListener(v -> {
                    sheet.dismiss();
                    confirmSendWholeNoteAndRun(templateLabel, instruction, bodyToRetry);
                });
                root.addView(retryBtn);
            }

            MaterialButton saveCopyBtn = new MaterialButton(this);
            saveCopyBtn.setText(R.string.note_conflict_save_copy);
            saveCopyBtn.setMinimumHeight(Math.round(48 * d));
            saveCopyBtn.setCornerRadius(Math.round(16 * d));
            saveCopyBtn.setBackgroundTintList(ColorStateList.valueOf(tonalBg));
            saveCopyBtn.setTextColor(onSurface);
            LinearLayout.LayoutParams sclp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            sclp.topMargin = Math.round(8 * d);
            saveCopyBtn.setLayoutParams(sclp);
            saveCopyBtn.setOnClickListener(v -> {
                String copyTitle = JournalEntry.deriveNoteTitle("", result, templateLabel);
                long newId = store.insertNote(copyTitle, false, result);
                if (newId > 0) {
                    sheet.dismiss();
                    makeAnchoredSnackbar(R.string.note_saved, Snackbar.LENGTH_SHORT).show();
                } else {
                    Snackbar.make(root, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
                }
            });
            root.addView(saveCopyBtn);

            MaterialButton copyBtn = new MaterialButton(this);
            copyBtn.setText(R.string.note_conflict_copy_result);
            copyBtn.setMinimumHeight(Math.round(48 * d));
            copyBtn.setCornerRadius(Math.round(16 * d));
            copyBtn.setBackgroundTintList(ColorStateList.valueOf(tonalBg));
            copyBtn.setTextColor(onSurface);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.topMargin = Math.round(8 * d);
            copyBtn.setLayoutParams(clp);
            copyBtn.setOnClickListener(v -> {
                ClipboardManager cm = getSystemService(ClipboardManager.class);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("VoxFlow AI", result));
                    makeAnchoredSnackbar(R.string.ai_summary_copied, Snackbar.LENGTH_SHORT).show();
                }
                sheet.dismiss();
            });
            root.addView(copyBtn);
        } else {
            addLabeledDiffBox(root, d, getString(R.string.note_ai_source_label),
                    sentBody == null ? "" : sentBody, mutedColor, onSurface, tonalBg);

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
                lastPreAiBody = existing;
                String combined = result + "\n\n---\n\n" + existing;
                bodyInput.setText(combined);
                saveExplicitlyWithUndoAi();
                sheet.dismiss();
            });
            root.addView(prependBtn);

            LinearLayout secondaryRow = new LinearLayout(this);
            secondaryRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            srLp.topMargin = Math.round(8 * d);
            secondaryRow.setLayoutParams(srLp);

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
                    makeAnchoredSnackbar(R.string.ai_summary_copied, Snackbar.LENGTH_SHORT).show();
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
                new MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.note_ai_replace_confirm_title)
                        .setMessage(R.string.note_ai_replace_confirm_body)
                        .setNegativeButton(R.string.variant_cancel, null)
                        .setPositiveButton(R.string.note_ai_replace_confirm_action, (d2, w2) -> {
                            lastPreAiBody = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
                            bodyInput.setText(result);
                            bodyInput.setSelection(result.length());
                            saveExplicitlyWithUndoAi();
                            sheet.dismiss();
                        })
                        .show();
            });
            secondaryRow.addView(replaceBtn);
            root.addView(secondaryRow);
        }

        ScrollView sc = new ScrollView(this);
        sc.addView(root);
        sheet.setContentView(sc);
        sheet.show();
    }

    private void addLabeledDiffBox(LinearLayout root, float d, String label,
                                   CharSequence content, int mutedColor, int onSurface, int boxColor) {
        TextView lbl = new TextView(this);
        lbl.setText(label);
        lbl.setTextSize(12.5f);
        lbl.setTextColor(mutedColor);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        llp.topMargin = Math.round(12 * d);
        llp.bottomMargin = Math.round(6 * d);
        lbl.setLayoutParams(llp);
        root.addView(lbl);

        TextView box = new TextView(this);
        box.setText(content);
        box.setTextSize(13.5f);
        box.setTextColor(onSurface);
        box.setPadding(Math.round(12 * d), Math.round(10 * d), Math.round(12 * d), Math.round(10 * d));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(14 * d);
        bg.setColor(boxColor);
        box.setBackground(bg);
        root.addView(box);
    }

    /** Highlights lines in {@code primary} that do not appear in {@code counterpart}. */
    static CharSequence buildHighlightedDiff(String primary, String counterpart, int highlightColor) {
        Set<String> otherLines = new HashSet<>();
        if (counterpart != null) {
            for (String l : counterpart.split("\\r?\\n")) {
                otherLines.add(l.trim());
            }
        }
        SpannableStringBuilder sb = new SpannableStringBuilder();
        String[] lines = (primary == null ? "" : primary).split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int start = sb.length();
            sb.append(lines[i]);
            int end = sb.length();
            if (!lines[i].trim().isEmpty() && !otherLines.contains(lines[i].trim())) {
                sb.setSpan(new BackgroundColorSpan(highlightColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (i + 1 < lines.length) sb.append('\n');
        }
        return sb;
    }

    private void saveExplicitlyWithUndoAi() {
        String title = hasExplicitTitle && titleInput.getText() != null
                ? titleInput.getText().toString().trim() : "";
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        if (!persist(title, body)) {
            showSaveFailureBanner();
            return;
        }
        Haptics.keyTap(saveButton);
        setEditMode(false);
        final String revertTo = lastPreAiBody;
        Snackbar bar = makeAnchoredSnackbar(R.string.note_saved, Snackbar.LENGTH_LONG);
        if (revertTo != null) {
            bar.setAction(R.string.note_ai_undo_last, v -> {
                bodyInput.setText(revertTo);
                lastPreAiBody = null;
                persistIfChanged();
                renderPreview();
                updateStats();
            });
        }
        bar.show();
    }

    private void confirmCancelAi() {
        if (aiTask == null) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.note_ai_picker_title)
                .setMessage(R.string.recorder_cancel_confirm_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> cancelAiNow())
                .show();
    }

    private void cancelAiNow() {
        aiRequestSeq++;
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
        }
    }

    private Snackbar makeAnchoredSnackbar(int messageRes, int duration) {
        return makeAnchoredSnackbar(getString(messageRes), duration);
    }

    private Snackbar makeAnchoredSnackbar(CharSequence message, int duration) {
        Snackbar bar = Snackbar.make(saveButton, message, duration);
        if (bottomBar != null && bottomBar.getVisibility() == View.VISIBLE) {
            bar.setAnchorView(bottomBar);
        }
        return bar;
    }

    private void confirmDelete() {
        if (entryId <= 0) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.note_delete_title)
                .setMessage(R.string.note_delete_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.journal_delete, (d, w) -> {
                    cancelAiNow();
                    long timeoutMs = DeletionFinalizer.softDeleteWithUndo(this, entryId, null);
                    if (timeoutMs <= 0) return;
                    deleted = true;
                    store.deleteDraft(draftUuid);
                    DeletionFinalizer.setPendingUndoNotice(entryId, R.string.undo_deleted_note, timeoutMs);
                    finish();
                })
                .show();
    }
}
