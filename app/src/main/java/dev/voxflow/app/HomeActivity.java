package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.content.ContextCompat;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * VoxFlow 0.40.0 main shell with 4 bottom navigation tabs:
 * Recordings (start tab), Notes, Dialogues, and Settings.
 *
 * <p>Preserves independent search, scroll position, and filters per tab,
 * hosts the global live recorder banner across all tabs, handles safe
 * Android launcher shortcut {@link #ACTION_NEW_NOTE}, audio import via SAF,
 * background transcription queue status, and 15-second undo whole-object deletion.
 */
public class HomeActivity extends AppCompatActivity
        implements RecorderService.Listener, VoxFlowJobQueue.Listener {

    /** Set by the keyboard when the microphone permission is missing. */
    public static final String EXTRA_REQUEST_MIC = "request_mic";
    /** Optional initial tab index (0=Recordings, 1=Notes, 2=Dialogues, 3=Settings). */
    public static final String EXTRA_TAB = "initial_tab";
    /** Safe launcher shortcut action routed through HomeActivity. */
    public static final String ACTION_NEW_NOTE = "dev.voxflow.app.action.NEW_NOTE";

    static final int TAB_RECORDINGS = 0;
    static final int TAB_NOTES = 1;
    static final int TAB_DIALOGUES = 2;
    static final int TAB_SETTINGS = 3;

    private static final int REQUEST_MIC = 41;
    private static final String STATE_TAB = "home_tab";
    private static final String STATE_Q_REC = "q_rec";
    private static final String STATE_Q_NOTES = "q_notes";
    private static final String STATE_Q_DLG = "q_dlg";
    private static final String STATE_SCROLL_REC = "scroll_rec";
    private static final String STATE_SCROLL_NOTES = "scroll_notes";
    private static final String STATE_SCROLL_DLG = "scroll_dlg";
    private static final String STATE_SPEAKER_ID = "speaker_id";
    private static final String STATE_SPEAKER_NAME = "speaker_name";

    private JournalStore store;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-home-io");
        t.setDaemon(true);
        return t;
    });

    private int activeTab = TAB_RECORDINGS;
    private String queryRecordings = "";
    private String queryNotes = "";
    private String queryDialogues = "";
    private long activeSpeakerProfileId = -1L;
    private String activeSpeakerName = "";

    // Inline list audio preview player
    private MediaPlayer listPlayer;
    private AudioFocusPauser listAudioFocus;
    private long playingEntryId = -1L;

    // Global banner
    private View homeRoot;
    private View recordingBanner;
    private View recordingBannerDot;
    private TextView recordingBannerText;

    // Tab pages
    private View pageRecordings;
    private View pageNotes;
    private View pageDialogues;
    private ScrollView pageSettings;
    private ScrollView scrollRecordings;
    private ScrollView scrollNotes;
    private ScrollView scrollDialogues;

    // Bottom nav items
    private View[] navPills;
    private ImageView[] navIcons;
    private TextView[] navLabels;

    // Recordings tab views
    private TextView recSubtitle;
    private ImageButton recVoicesBtn;
    private EditText searchRecInput;
    private View clearRecSearchBtn;
    private View recSpeakerFilterRow;
    private TextView recSpeakerFilterChip;
    private View cardRecQuickstart;
    private TextView txtRecQuickstartStep;
    private LinearLayout recJobsContainer;
    private LinearLayout listRecordingsContainer;
    private View emptyRecordings;

    // Notes tab views
    private TextView notesSubtitle;
    private EditText searchNotesInput;
    private View clearNotesSearchBtn;
    private LinearLayout notesDraftsContainer;
    private LinearLayout listNotesContainer;
    private View emptyNotes;

    // Dialogues tab views
    private TextView dialoguesSubtitle;
    private EditText searchDialoguesInput;
    private View clearDialoguesSearchBtn;
    private LinearLayout listDialoguesContainer;
    private View emptyDialogues;

    // Settings tab views
    private View rowSettingsQuickstart;
    private TextView txtSettingsQuickstartStep;
    private TextView keyboardStatus;
    private TextView modelStatus;
    private TextView processingStatus;
    private TextView aiServerStatus;
    private TextView markdownMirrorStatus;
    private TextView segThemeSystem;
    private TextView segThemeLight;
    private TextView segThemeDark;

    private final ContentObserver selectedKeyboardObserver = new ContentObserver(
            new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
            refreshSettingsTab();
            refreshQuickStartCards();
        }
    };

    private final ActivityResultLauncher<String[]> audioImportPicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(),
            this::handleAudioImportUri);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);
        store = JournalStore.get(this);
        listAudioFocus = new AudioFocusPauser();

        bindViews();
        wireListeners();

        if (savedInstanceState != null) {
            activeTab = savedInstanceState.getInt(STATE_TAB, TAB_RECORDINGS);
            queryRecordings = savedInstanceState.getString(STATE_Q_REC, "");
            queryNotes = savedInstanceState.getString(STATE_Q_NOTES, "");
            queryDialogues = savedInstanceState.getString(STATE_Q_DLG, "");
            activeSpeakerProfileId = savedInstanceState.getLong(STATE_SPEAKER_ID, -1L);
            activeSpeakerName = savedInstanceState.getString(STATE_SPEAKER_NAME, "");
            if (!queryRecordings.isEmpty()) searchRecInput.setText(queryRecordings);
            if (!queryNotes.isEmpty()) searchNotesInput.setText(queryNotes);
            if (!queryDialogues.isEmpty()) searchDialoguesInput.setText(queryDialogues);
            int sRec = savedInstanceState.getInt(STATE_SCROLL_REC, 0);
            int sNotes = savedInstanceState.getInt(STATE_SCROLL_NOTES, 0);
            int sDlg = savedInstanceState.getInt(STATE_SCROLL_DLG, 0);
            scrollRecordings.post(() -> scrollRecordings.scrollTo(0, sRec));
            scrollNotes.post(() -> scrollNotes.scrollTo(0, sNotes));
            scrollDialogues.post(() -> scrollDialogues.scrollTo(0, sDlg));
        } else if (getIntent() != null && getIntent().hasExtra(EXTRA_TAB)) {
            int req = getIntent().getIntExtra(EXTRA_TAB, TAB_RECORDINGS);
            if (req >= TAB_RECORDINGS && req <= TAB_SETTINGS) {
                activeTab = req;
            }
        }

        selectTab(activeTab, false);
        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        if (ACTION_NEW_NOTE.equals(intent.getAction())) {
            selectTab(TAB_NOTES, false);
            // Safe launcher shortcut: never passes external entry_id to NoteEditorActivity.
            startActivity(new Intent(this, NoteEditorActivity.class));
            return;
        }
        if (intent.hasExtra(EXTRA_TAB)) {
            int req = intent.getIntExtra(EXTRA_TAB, activeTab);
            if (req >= TAB_RECORDINGS && req <= TAB_SETTINGS) {
                selectTab(req, false);
            }
        }
        if (intent.getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            requestMic();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_TAB, activeTab);
        outState.putString(STATE_Q_REC, queryRecordings);
        outState.putString(STATE_Q_NOTES, queryNotes);
        outState.putString(STATE_Q_DLG, queryDialogues);
        outState.putLong(STATE_SPEAKER_ID, activeSpeakerProfileId);
        outState.putString(STATE_SPEAKER_NAME, activeSpeakerName);
        if (scrollRecordings != null) outState.putInt(STATE_SCROLL_REC, scrollRecordings.getScrollY());
        if (scrollNotes != null) outState.putInt(STATE_SCROLL_NOTES, scrollNotes.getScrollY());
        if (scrollDialogues != null) outState.putInt(STATE_SCROLL_DLG, scrollDialogues.getScrollY());
    }

    @Override
    protected void onStart() {
        super.onStart();
        RecorderService.addListener(this);
        VoxFlowJobQueue.addListener(this);
        getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD),
                false, selectedKeyboardObserver);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
    }

    @Override
    protected void onStop() {
        stopListPlayback();
        RecorderService.removeListener(this);
        VoxFlowJobQueue.removeListener(this);
        getContentResolver().unregisterContentObserver(selectedKeyboardObserver);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopListPlayback();
        bgExecutor.shutdownNow();
        super.onDestroy();
    }

    private void bindViews() {
        homeRoot = findViewById(R.id.home_root);
        recordingBanner = findViewById(R.id.banner_home_recording);
        recordingBannerDot = findViewById(R.id.dot_home_recording_banner);
        recordingBannerText = findViewById(R.id.txt_home_recording_banner);

        pageRecordings = findViewById(R.id.tab_page_recordings);
        pageNotes = findViewById(R.id.tab_page_notes);
        pageDialogues = findViewById(R.id.tab_page_dialogues);
        pageSettings = findViewById(R.id.tab_page_settings);

        scrollRecordings = findViewById(R.id.scroll_recordings);
        scrollNotes = findViewById(R.id.scroll_notes);
        scrollDialogues = findViewById(R.id.scroll_dialogues);

        navPills = new View[]{
                findViewById(R.id.nav_pill_recordings),
                findViewById(R.id.nav_pill_notes),
                findViewById(R.id.nav_pill_dialogues),
                findViewById(R.id.nav_pill_settings)
        };
        navIcons = new ImageView[]{
                findViewById(R.id.nav_icon_recordings),
                findViewById(R.id.nav_icon_notes),
                findViewById(R.id.nav_icon_dialogues),
                findViewById(R.id.nav_icon_settings)
        };
        navLabels = new TextView[]{
                findViewById(R.id.nav_label_recordings),
                findViewById(R.id.nav_label_notes),
                findViewById(R.id.nav_label_dialogues),
                findViewById(R.id.nav_label_settings)
        };

        recSubtitle = findViewById(R.id.txt_rec_subtitle);
        recVoicesBtn = findViewById(R.id.btn_rec_voices);
        searchRecInput = findViewById(R.id.input_search_recordings);
        clearRecSearchBtn = findViewById(R.id.btn_clear_search_recordings);
        recSpeakerFilterRow = findViewById(R.id.rec_speaker_filter_row);
        recSpeakerFilterChip = findViewById(R.id.txt_rec_speaker_filter);
        cardRecQuickstart = findViewById(R.id.card_rec_quickstart);
        txtRecQuickstartStep = findViewById(R.id.txt_rec_quickstart_step);
        recJobsContainer = findViewById(R.id.rec_jobs_container);
        listRecordingsContainer = findViewById(R.id.list_recordings_container);
        emptyRecordings = findViewById(R.id.empty_recordings);

        notesSubtitle = findViewById(R.id.txt_notes_subtitle);
        searchNotesInput = findViewById(R.id.input_search_notes);
        clearNotesSearchBtn = findViewById(R.id.btn_clear_search_notes);
        notesDraftsContainer = findViewById(R.id.notes_drafts_container);
        listNotesContainer = findViewById(R.id.list_notes_container);
        emptyNotes = findViewById(R.id.empty_notes);

        dialoguesSubtitle = findViewById(R.id.txt_dialogues_subtitle);
        searchDialoguesInput = findViewById(R.id.input_search_dialogues);
        clearDialoguesSearchBtn = findViewById(R.id.btn_clear_search_dialogues);
        listDialoguesContainer = findViewById(R.id.list_dialogues_container);
        emptyDialogues = findViewById(R.id.empty_dialogues);

        rowSettingsQuickstart = findViewById(R.id.row_settings_quickstart);
        txtSettingsQuickstartStep = findViewById(R.id.txt_settings_quickstart_step);
        keyboardStatus = findViewById(R.id.text_keyboard_status);
        modelStatus = findViewById(R.id.text_model_status);
        processingStatus = findViewById(R.id.text_processing_status);
        aiServerStatus = findViewById(R.id.text_ai_server_status);
        markdownMirrorStatus = findViewById(R.id.text_markdown_mirror_status);
        segThemeSystem = findViewById(R.id.seg_theme_system);
        segThemeLight = findViewById(R.id.seg_theme_light);
        segThemeDark = findViewById(R.id.seg_theme_dark);

        ((TextView) findViewById(R.id.text_version)).setText(versionLine());
        applyCompactResponsiveAdjustments();
    }

    private void applyCompactResponsiveAdjustments() {
        android.content.res.Configuration cfg = getResources().getConfiguration();
        boolean narrowOrLargeFont = cfg.screenWidthDp < 360 || cfg.fontScale >= 1.25f;
        if (narrowOrLargeFont) {
            LinearLayout recActions = findViewById(R.id.rec_bottom_actions);
            View btnRecord = findViewById(R.id.btn_tab_record);
            View btnImport = findViewById(R.id.btn_tab_import_audio);
            if (recActions != null && btnRecord != null && btnImport != null) {
                float d = getResources().getDisplayMetrics().density;
                recActions.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Math.round(48 * d));
                btnRecord.setLayoutParams(rlp);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Math.round(48 * d));
                ilp.topMargin = Math.round(8 * d);
                ilp.setMarginStart(0);
                btnImport.setLayoutParams(ilp);
            }
            if (cfg.screenWidthDp < 360) {
                float d = getResources().getDisplayMetrics().density;
                int pad12 = Math.round(12 * d);
                if (pageSettings != null) {
                    pageSettings.setPadding(pad12, pageSettings.getPaddingTop(),
                            pad12, pageSettings.getPaddingBottom());
                }
                int[] settingsRows = {
                        R.id.row_settings_quickstart, R.id.row_keyboard, R.id.row_model,
                        R.id.row_recording, R.id.row_processing, R.id.row_ai_server,
                        R.id.row_markdown_mirror, R.id.row_help, R.id.row_data_transfer
                };
                for (int id : settingsRows) {
                    View row = findViewById(id);
                    if (row != null) {
                        row.setPadding(pad12, row.getPaddingTop(), pad12, row.getPaddingBottom());
                    }
                }
                if (navLabels != null) {
                    for (TextView label : navLabels) {
                        if (label != null) label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                    }
                }
            }
        }
    }

    private void wireListeners() {
        recordingBanner.setOnClickListener(v ->
                startActivity(new Intent(this, RecorderActivity.class)));

        findViewById(R.id.nav_tab_recordings).setOnClickListener(v -> selectTab(TAB_RECORDINGS, true));
        findViewById(R.id.nav_tab_notes).setOnClickListener(v -> selectTab(TAB_NOTES, true));
        findViewById(R.id.nav_tab_dialogues).setOnClickListener(v -> selectTab(TAB_DIALOGUES, true));
        findViewById(R.id.nav_tab_settings).setOnClickListener(v -> selectTab(TAB_SETTINGS, true));

        // Recordings tab actions
        recVoicesBtn.setOnClickListener(v -> {
            Haptics.keyTap(v);
            SpeakerProfilesDialog.show(this, this::refreshRecordingsTab, (profileId, profileName) -> {
                activeSpeakerProfileId = profileId;
                activeSpeakerName = profileName == null ? "" : profileName.trim();
                refreshRecordingsTab();
            });
        });
        recSpeakerFilterChip.setOnClickListener(v -> {
            Haptics.keyTap(v);
            activeSpeakerProfileId = -1L;
            activeSpeakerName = "";
            refreshRecordingsTab();
        });
        cardRecQuickstart.setOnClickListener(v -> openQuickStart());
        findViewById(R.id.btn_tab_record).setOnClickListener(v -> {
            Haptics.keyTap(v);
            stopListPlayback();
            startActivity(new Intent(this, RecorderActivity.class));
        });
        findViewById(R.id.btn_tab_import_audio).setOnClickListener(v -> {
            Haptics.keyTap(v);
            launchAudioImportPicker();
        });

        wireSearchField(searchRecInput, clearRecSearchBtn, q -> {
            queryRecordings = q;
            refreshRecordingsTab();
        });
        wireSearchField(searchNotesInput, clearNotesSearchBtn, q -> {
            queryNotes = q;
            refreshNotesTab();
        });
        wireSearchField(searchDialoguesInput, clearDialoguesSearchBtn, q -> {
            queryDialogues = q;
            refreshDialoguesTab();
        });

        // Notes & Dialogues primary CTAs
        findViewById(R.id.btn_tab_new_note).setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, NoteEditorActivity.class));
        });
        findViewById(R.id.btn_tab_new_dialogue).setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, DialogueActivity.class));
        });

        // Settings tab rows
        rowSettingsQuickstart.setOnClickListener(v -> openQuickStart());
        findViewById(R.id.row_keyboard).setOnClickListener(v -> {
            Haptics.keyTap(v);
            openQuickStart();
        });
        findViewById(R.id.row_model).setOnClickListener(v ->
                startActivity(new Intent(this, ModelsActivity.class)));
        findViewById(R.id.row_recording).setOnClickListener(v ->
                startActivity(new Intent(this, RecordingSettingsActivity.class)));
        findViewById(R.id.row_processing).setOnClickListener(v ->
                startActivity(new Intent(this, ProcessingActivity.class)));
        findViewById(R.id.row_ai_server).setOnClickListener(v ->
                startActivity(new Intent(this, ConnectionActivity.class)));
        findViewById(R.id.row_markdown_mirror).setOnClickListener(v ->
                startActivity(new Intent(this, MarkdownMirrorActivity.class)));
        findViewById(R.id.row_help).setOnClickListener(v ->
                startActivity(new Intent(this, HelpActivity.class)));
        findViewById(R.id.row_data_transfer).setOnClickListener(v ->
                startActivity(new Intent(this, DataTransferActivity.class)));

        segThemeSystem.setOnClickListener(v -> selectTheme(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM));
        segThemeLight.setOnClickListener(v -> selectTheme(AppCompatDelegate.MODE_NIGHT_NO));
        segThemeDark.setOnClickListener(v -> selectTheme(AppCompatDelegate.MODE_NIGHT_YES));
    }

    private interface QueryConsumer {
        void onQuery(String query);
    }

    private void wireSearchField(EditText input, View clearBtn, QueryConsumer consumer) {
        clearBtn.setOnClickListener(v -> {
            input.setText("");
            input.requestFocus();
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                String q = s == null ? "" : s.toString();
                clearBtn.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                consumer.onQuery(q);
            }
        });
    }

    private void selectTab(int tab, boolean userTap) {
        if (userTap && tab == activeTab) {
            scrollActiveTabToTop();
            return;
        }
        activeTab = tab;
        pageRecordings.setVisibility(tab == TAB_RECORDINGS ? View.VISIBLE : View.GONE);
        pageNotes.setVisibility(tab == TAB_NOTES ? View.VISIBLE : View.GONE);
        pageDialogues.setVisibility(tab == TAB_DIALOGUES ? View.VISIBLE : View.GONE);
        pageSettings.setVisibility(tab == TAB_SETTINGS ? View.VISIBLE : View.GONE);
        updateBottomNavVisuals();
        refreshActiveTab();
    }

    private void scrollActiveTabToTop() {
        switch (activeTab) {
            case TAB_RECORDINGS:
                scrollRecordings.smoothScrollTo(0, 0);
                break;
            case TAB_NOTES:
                scrollNotes.smoothScrollTo(0, 0);
                break;
            case TAB_DIALOGUES:
                scrollDialogues.smoothScrollTo(0, 0);
                break;
            case TAB_SETTINGS:
                pageSettings.smoothScrollTo(0, 0);
                break;
        }
    }

    private void updateBottomNavVisuals() {
        int activeInk = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int activeIcon = getColor(R.color.md_primary);
        int muted = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        for (int i = 0; i < 4; i++) {
            boolean selected = (i == activeTab);
            navPills[i].setBackgroundResource(selected ? R.drawable.bg_nav_pill : 0);
            navIcons[i].setColorFilter(selected ? activeIcon : muted);
            navLabels[i].setTextColor(selected ? activeInk : muted);
            navLabels[i].setTypeface(null, selected ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
    }

    private void refreshAll() {
        updateRecordingBanner(RecorderService.isActive(), RecorderService.isPaused(), RecorderService.getElapsedMs());
        refreshQuickStartCards();
        refreshRecordingsTab();
        refreshNotesTab();
        refreshDialoguesTab();
        refreshSettingsTab();
    }

    private void refreshActiveTab() {
        switch (activeTab) {
            case TAB_RECORDINGS:
                refreshRecordingsTab();
                break;
            case TAB_NOTES:
                refreshNotesTab();
                break;
            case TAB_DIALOGUES:
                refreshDialoguesTab();
                break;
            case TAB_SETTINGS:
                refreshSettingsTab();
                break;
        }
    }

    // --- Quick Start (4 steps) ---

    private QuickStartSheet.Callbacks quickStartCallbacks() {
        return new QuickStartSheet.Callbacks() {
            @Override
            public boolean isModelReady() {
                return activeSpeechModelName() != null;
            }

            @Override
            public String activeModelName() {
                String n = activeSpeechModelName();
                return n == null ? "" : n;
            }

            @Override
            public boolean isKeyboardEnabled() {
                return HomeActivity.this.isKeyboardEnabled();
            }

            @Override
            public boolean isKeyboardSelected() {
                return HomeActivity.this.isKeyboardEnabled() && HomeActivity.this.isKeyboardSelected();
            }

            @Override
            public boolean hasMicPermission() {
                return HomeActivity.this.hasMicPermission();
            }

            @Override
            public void requestMicPermission() {
                requestMic();
            }
        };
    }

    private void openQuickStart() {
        QuickStartSheet.show(this, quickStartCallbacks());
    }

    private void refreshQuickStartCards() {
        int done = QuickStartSheet.completedSteps(quickStartCallbacks());
        boolean allDone = done >= 4;
        int stepNum = Math.min(4, done + 1);
        String stepText = getString(R.string.settings_step_of_4, stepNum);
        cardRecQuickstart.setVisibility(allDone ? View.GONE : View.VISIBLE);
        txtRecQuickstartStep.setText(stepText);
        rowSettingsQuickstart.setVisibility(allDone ? View.GONE : View.VISIBLE);
        txtSettingsQuickstartStep.setText(stepText);
    }

    // --- Tab 0: Recordings ---

    private void refreshRecordingsTab() {
        List<JournalEntry> all = store.list(JournalEntry.KIND_RECORDING, queryRecordings);
        List<JournalEntry> filtered = new ArrayList<>();
        for (JournalEntry e : all) {
            if (activeSpeakerProfileId > 0 || !activeSpeakerName.isEmpty()) {
                List<SpeakerMatcher.RecordingSpeaker> spks =
                        SpeakerMatcher.decodeRecordingSpeakers(e.speakersJson);
                if (!SpeakerMatcher.recordingHasSpeaker(spks, activeSpeakerProfileId, activeSpeakerName)) {
                    continue;
                }
            }
            filtered.add(e);
        }

        int totalCount = store.countByKind(JournalEntry.KIND_RECORDING);
        long audioBytes = store.totalAudioBytes();
        if (totalCount > 0) {
            String lbl = getResources().getQuantityString(R.plurals.home_recordings_count, totalCount, totalCount);
            recSubtitle.setText(audioBytes > 0L ? lbl + " · " + RecorderMark.formatBytes(audioBytes) : lbl);
        } else {
            recSubtitle.setText(activeSpeechModelName() != null
                    ? R.string.home_recorder_sub_default
                    : R.string.recorder_audio_only_mode);
        }

        boolean hasSpeakerFilter = activeSpeakerProfileId > 0 || !activeSpeakerName.isEmpty();
        recSpeakerFilterRow.setVisibility(hasSpeakerFilter ? View.VISIBLE : View.GONE);
        if (hasSpeakerFilter) {
            recSpeakerFilterChip.setText(getString(R.string.diar_filter_active, activeSpeakerName));
        }

        int muted = MaterialColors.getColor(recVoicesBtn,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        recVoicesBtn.setColorFilter(DiarizationModels.shouldDiarize(this)
                ? getColor(R.color.md_primary) : muted);

        renderActiveJobs();

        listRecordingsContainer.removeAllViews();
        emptyRecordings.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
        for (JournalEntry entry : filtered) {
            listRecordingsContainer.addView(buildRecordingRow(entry));
        }
    }

    private void renderActiveJobs() {
        recJobsContainer.removeAllViews();
        List<VoxFlowJobQueue.JobSnapshot> active = VoxFlowJobQueue.listActiveSnapshots();
        List<JournalStore.BackgroundJob> interrupted =
                store.listJobsByStatus(JournalStore.BackgroundJob.STATUS_INTERRUPTED);
        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(recJobsContainer,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(recJobsContainer,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);

        for (VoxFlowJobQueue.JobSnapshot snap : active) {
            JournalEntry entry = store.getById(snap.entryId);
            if (entry == null) continue;
            LinearLayout card = makeCardLayout(d);
            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            TextView title = new TextView(this);
            title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            title.setText(entry.title.isEmpty() ? getString(R.string.nav_recordings) : entry.title);
            title.setTextColor(onSurface);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            top.addView(title);

            TextView cancelBtn = new TextView(this);
            cancelBtn.setText(android.R.string.cancel);
            cancelBtn.setTextColor(getColor(R.color.md_error));
            cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            cancelBtn.setTypeface(null, android.graphics.Typeface.BOLD);
            cancelBtn.setPadding(Math.round(12 * d), Math.round(6 * d), Math.round(4 * d), Math.round(6 * d));
            cancelBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                VoxFlowJobQueue.cancelJob(this, snap.jobId);
                refreshRecordingsTab();
            });
            top.addView(cancelBtn);
            card.addView(top);

            TextView status = new TextView(this);
            if (JournalStore.BackgroundJob.STATUS_DIARIZING.equals(snap.status)) {
                status.setText(R.string.diar_status_diarizing);
            } else if (JournalStore.BackgroundJob.STATUS_RUNNING.equals(snap.status) && snap.totalChunks > 0) {
                int pct = Math.min(100, (snap.doneChunks * 100) / snap.totalChunks);
                status.setText(getString(R.string.transcribe_notif_progress, pct));
            } else {
                status.setText(R.string.transcribe_notif_queued);
            }
            status.setTextColor(muted);
            status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            card.addView(status);
            card.setOnClickListener(v -> openRecording(entry.id));
            recJobsContainer.addView(card);
        }

        for (JournalStore.BackgroundJob job : interrupted) {
            if (!JournalStore.BackgroundJob.KIND_TRANSCRIBE.equals(job.kind)) continue;
            JournalEntry entry = store.getById(job.entryId);
            if (entry == null || !entry.hasAudio()) continue;
            LinearLayout card = makeCardLayout(d);
            card.setBackgroundResource(R.drawable.bg_banner_warn);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView title = new TextView(this);
            title.setText(entry.title);
            title.setTextColor(getColor(R.color.ime_recovery_ink));
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            col.addView(title);

            TextView sub = new TextView(this);
            sub.setText(R.string.job_interrupted_by_system);
            sub.setTextColor(getColor(R.color.ime_recovery_ink));
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            col.addView(sub);
            row.addView(col);

            TextView retry = new TextView(this);
            retry.setText(R.string.job_retry);
            retry.setTextColor(getColor(R.color.ime_recovery_ink));
            retry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            retry.setTypeface(null, android.graphics.Typeface.BOLD);
            retry.setPadding(Math.round(12 * d), Math.round(8 * d), Math.round(4 * d), Math.round(8 * d));
            retry.setOnClickListener(v -> {
                Haptics.keyTap(v);
                retryInterruptedTranscription(entry, job.jobId);
            });
            row.addView(retry);
            card.addView(row);
            recJobsContainer.addView(card);
        }
    }

    private void retryInterruptedTranscription(JournalEntry entry, String oldJobId) {
        try {
            List<DialogueSettings.InstalledModel> installed =
                    DialogueSettings.listInstalledModels(this, ModelCatalog.load(this));
            String lang = DialogueSettings.getLangA(this);
            DialogueSettings.InstalledModel model = DialogueSettings.resolveModel(installed, lang, "");
            if (model == null) {
                Toast.makeText(this, R.string.recorder_error_no_model, Toast.LENGTH_SHORT).show();
                startActivity(new Intent(this, ModelsActivity.class));
                return;
            }
            store.updateJobState(oldJobId, JournalStore.BackgroundJob.STATUS_CANCELLED, 0, 0, "");
            VoxFlowJobQueue.enqueueTranscription(this, entry.id, model, lang);
            refreshRecordingsTab();
        } catch (Exception e) {
            Toast.makeText(this, R.string.recorder_error_no_model, Toast.LENGTH_SHORT).show();
        }
    }

    private View buildRecordingRow(JournalEntry entry) {
        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int primary = getColor(R.color.md_primary);

        LinearLayout card = makeCardLayout(d);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        if (entry.hasAudio()) {
            ImageButton playBtn = new ImageButton(this);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(Math.round(42 * d), Math.round(42 * d));
            plp.setMarginEnd(Math.round(10 * d));
            playBtn.setLayoutParams(plp);
            playBtn.setBackgroundResource(R.drawable.bg_model_capability);
            boolean isPlayingThis = playingEntryId == entry.id;
            playBtn.setImageResource(isPlayingThis ? R.drawable.ic_pause : R.drawable.vf_contour_play);
            playBtn.setColorFilter(isPlayingThis ? primary : onSurface);
            playBtn.setContentDescription(getString(isPlayingThis ? R.string.recorder_pause : R.string.recorder_resume));
            playBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                toggleListAudioPlayback(entry);
            });
            top.addView(playBtn);
        }

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(this);
        title.setText(entry.title.isEmpty() ? getString(R.string.nav_recordings) : entry.title);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(2);
        textCol.addView(title);

        StringBuilder meta = new StringBuilder();
        meta.append(formatDateLabel(entry.updatedAt));
        if (entry.durationMs > 0) meta.append(" · ").append(RecorderMark.formatTime(entry.durationMs));
        if (entry.audioSizeBytes > 0) meta.append(" · ").append(RecorderMark.formatBytes(entry.audioSizeBytes));
        List<RecordingTasks.TaskItem> tasks = RecordingTasks.decode(entry.tasksJson);
        if (!tasks.isEmpty()) {
            int done = 0;
            for (RecordingTasks.TaskItem t : tasks) if (t.done) done++;
            meta.append(" · ").append(done).append("/").append(tasks.size());
        }
        TextView metaView = new TextView(this);
        metaView.setText(meta.toString());
        metaView.setTextColor(muted);
        metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        textCol.addView(metaView);
        top.addView(textCol);

        ImageButton more = makeMoreButton(d, muted, v -> showRecordingMenu(v, entry));
        top.addView(more);
        card.addView(top);

        String snippet = JournalEntry.buildSnippet(entry.title,
                !entry.summary.isEmpty() ? entry.summary : entry.body);
        if (!snippet.isEmpty()) {
            TextView body = new TextView(this);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.topMargin = Math.round(6 * d);
            body.setLayoutParams(blp);
            body.setText(snippet);
            body.setTextColor(muted);
            body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            body.setMaxLines(2);
            card.addView(body);
        }

        card.setOnClickListener(v -> openRecording(entry.id));
        return card;
    }

    private void toggleListAudioPlayback(JournalEntry entry) {
        if (playingEntryId == entry.id) {
            stopListPlayback();
            refreshRecordingsTab();
            return;
        }
        if (MicrophoneArbiter.isPlaybackBlockedByRecorder()
                || !MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER)) {
            String msg = MicrophoneArbiter.conflictMessage(this,
                    MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.PLAYER));
            if (msg != null) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
            return;
        }
        stopListPlayback();
        if (!MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER)) {
            return;
        }
        File file = store.audioFileFor(entry);
        if (file == null || !file.exists()) {
            Toast.makeText(this, R.string.recorder_error_no_audio, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            listAudioFocus.requestForPlayback(this, headsetDisconnected ->
                    mainHandler.post(() -> {
                        stopListPlayback();
                        refreshRecordingsTab();
                    }));
            listPlayer = new MediaPlayer();
            listPlayer.setDataSource(file.getAbsolutePath());
            listPlayer.setOnCompletionListener(mp -> {
                stopListPlayback();
                refreshRecordingsTab();
            });
            listPlayer.prepare();
            listPlayer.start();
            playingEntryId = entry.id;
            refreshRecordingsTab();
        } catch (IOException | RuntimeException e) {
            stopListPlayback();
            Toast.makeText(this, R.string.recorder_error_decode, Toast.LENGTH_SHORT).show();
        }
    }

    private void stopListPlayback() {
        playingEntryId = -1L;
        if (listPlayer != null) {
            try { listPlayer.stop(); } catch (RuntimeException ignored) {}
            try { listPlayer.release(); } catch (RuntimeException ignored) {}
            listPlayer = null;
        }
        if (listAudioFocus != null) {
            listAudioFocus.abandon(this);
        }
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
    }

    private void showRecordingMenu(View anchor, JournalEntry entry) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, R.string.journal_copy);
        menu.getMenu().add(0, 2, 1, R.string.journal_delete);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                copyText(entry.title, !entry.summary.isEmpty() ? entry.summary : entry.body);
                return true;
            }
            if (item.getItemId() == 2) {
                confirmSoftDelete(entry, R.string.undo_deleted_recording);
                return true;
            }
            return false;
        });
        menu.show();
    }

    private void openRecording(long entryId) {
        stopListPlayback();
        Intent intent = new Intent(this, RecordingDetailActivity.class);
        intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, entryId);
        startActivity(intent);
    }

    // --- Audio Import ---

    private void launchAudioImportPicker() {
        audioImportPicker.launch(new String[]{
                "audio/*",
                "audio/mp4",
                "audio/mpeg",
                "audio/wav",
                "audio/ogg",
                "audio/flac"
        });
    }

    private void handleAudioImportUri(Uri uri) {
        if (uri == null) return;
        Toast.makeText(this, R.string.transcribe_notif_starting, Toast.LENGTH_SHORT).show();
        bgExecutor.execute(() -> {
            AudioImporter.ProbeResult result = AudioImporter.copyAndProbe(this, uri);
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    if (result.ok) AudioImporter.safeDelete(result.copiedFile);
                    return;
                }
                if (!result.ok) {
                    Toast.makeText(this, importErrorRes(result.errorCode), Toast.LENGTH_LONG).show();
                    return;
                }
                showImportConfirmationDialog(result);
            });
        });
    }

    private void showImportConfirmationDialog(AudioImporter.ProbeResult probe) {
        String title = AudioImporter.stripExtension(probe.displayName);
        if (title.isEmpty()) {
            title = getString(R.string.recorder_default_title, RecorderMark.formatTime(probe.durationMs));
        }
        final String finalTitle = title;
        boolean hasModel = activeSpeechModelName() != null;
        StringBuilder msg = new StringBuilder();
        msg.append(probe.displayName).append("\n")
                .append(RecorderMark.formatTime(probe.durationMs))
                .append(" · ")
                .append(RecorderMark.formatBytes(probe.sizeBytes));
        if (probe.exceedsTranscribeLimit) {
            msg.append("\n\n").append(getString(R.string.recorder_import_limit_note));
        }

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(R.string.recorder_import_title)
                .setMessage(msg.toString())
                .setNegativeButton(android.R.string.cancel, (d, w) -> AudioImporter.safeDelete(probe.copiedFile))
                .setOnCancelListener(d -> AudioImporter.safeDelete(probe.copiedFile));

        if (hasModel && !probe.exceedsTranscribeLimit) {
            b.setPositiveButton(R.string.recorder_import_save_and_transcribe, (d, w) ->
                    commitImportedRecording(probe, finalTitle, true));
            b.setNeutralButton(R.string.recorder_import_save_only, (d, w) ->
                    commitImportedRecording(probe, finalTitle, false));
        } else {
            b.setPositiveButton(R.string.recorder_import_save_only, (d, w) ->
                    commitImportedRecording(probe, finalTitle, false));
        }
        b.show();
    }

    private void commitImportedRecording(AudioImporter.ProbeResult probe, String title, boolean transcribe) {
        long entryId = store.insertRecording(
                title,
                "",
                probe.copiedFile.getName(),
                probe.sizeBytes,
                probe.durationMs,
                "",
                "",
                probe.peaksJson);
        if (entryId <= 0) {
            AudioImporter.safeDelete(probe.copiedFile);
            Toast.makeText(this, R.string.recorder_import_err_read, Toast.LENGTH_LONG).show();
            return;
        }
        if (transcribe) {
            try {
                List<DialogueSettings.InstalledModel> installed =
                        DialogueSettings.listInstalledModels(this, ModelCatalog.load(this));
                String lang = DialogueSettings.getLangA(this);
                DialogueSettings.InstalledModel model = DialogueSettings.resolveModel(installed, lang, "");
                if (model != null) {
                    VoxFlowJobQueue.enqueueTranscription(this, entryId, model, lang);
                }
            } catch (Exception ignored) {
            }
        }
        refreshRecordingsTab();
        openRecording(entryId);
    }

    private int importErrorRes(AudioImporter.ErrorCode code) {
        switch (code) {
            case EMPTY_FILE: return R.string.recorder_import_err_empty;
            case NO_AUDIO_TRACK: return R.string.recorder_import_err_no_track;
            case UNSUPPORTED_FORMAT: return R.string.recorder_import_err_unsupported;
            case CORRUPT_FILE: return R.string.recorder_import_err_corrupt;
            case LOW_STORAGE: return R.string.recorder_import_err_storage;
            default: return R.string.recorder_import_err_read;
        }
    }

    // --- Tab 1: Notes ---

    private void refreshNotesTab() {
        List<JournalEntry> notes = store.list(JournalEntry.KIND_NOTE, queryNotes);
        int count = store.countByKind(JournalEntry.KIND_NOTE);
        notesSubtitle.setText(count > 0
                ? getResources().getQuantityString(R.plurals.home_notes_count, count, count)
                : getString(R.string.home_notes_sub));

        // Unsaved new-note drafts recovery banner
        notesDraftsContainer.removeAllViews();
        List<JournalStore.NoteDraft> drafts = store.listUnsavedNewDrafts();
        float d = getResources().getDisplayMetrics().density;
        for (JournalStore.NoteDraft draft : drafts) {
            if (draft.title.trim().isEmpty() && draft.body.trim().isEmpty()) continue;
            LinearLayout card = makeCardLayout(d);
            card.setBackgroundResource(R.drawable.bg_banner_warn);
            TextView label = new TextView(this);
            label.setText(R.string.note_draft_restored);
            label.setTextColor(getColor(R.color.ime_recovery_ink));
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            label.setTypeface(null, android.graphics.Typeface.BOLD);
            card.addView(label);

            TextView preview = new TextView(this);
            String previewTxt = JournalEntry.deriveNoteTitle(draft.title, draft.body, getString(R.string.note_editor_title_new));
            preview.setText(previewTxt);
            preview.setTextColor(getColor(R.color.ime_recovery_ink));
            preview.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            preview.setMaxLines(2);
            card.addView(preview);

            card.setOnClickListener(v -> {
                Intent i = new Intent(this, NoteEditorActivity.class);
                i.putExtra(NoteEditorActivity.EXTRA_DRAFT_UUID, draft.draftUuid);
                startActivity(i);
            });
            notesDraftsContainer.addView(card);
        }

        listNotesContainer.removeAllViews();
        emptyNotes.setVisibility(notes.isEmpty() ? View.VISIBLE : View.GONE);

        String lastBucket = "";
        int muted = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        for (JournalEntry entry : notes) {
            String bucket = dateGroupHeader(entry.updatedAt);
            if (!bucket.equals(lastBucket)) {
                lastBucket = bucket;
                TextView header = new TextView(this);
                LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                hlp.topMargin = Math.round(8 * d);
                hlp.bottomMargin = Math.round(6 * d);
                hlp.setMarginStart(Math.round(4 * d));
                header.setLayoutParams(hlp);
                header.setText(bucket);
                header.setTextColor(muted);
                header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                header.setTypeface(null, android.graphics.Typeface.BOLD);
                listNotesContainer.addView(header);
            }
            listNotesContainer.addView(buildNoteRow(entry));
        }
    }

    private View buildNoteRow(JournalEntry entry) {
        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);

        LinearLayout card = makeCardLayout(d);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        String displayTitle = JournalEntry.deriveNoteTitle(entry.title, entry.body, getString(R.string.note_editor_title_new));
        title.setText(displayTitle);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(2);
        top.addView(title);

        RecordingTasks.Progress tasks = RecordingTasks.countMarkdownTasks(entry.body);
        if (tasks.total > 0) {
            TextView badge = new TextView(this);
            badge.setText(tasks.done + "/" + tasks.total);
            badge.setTextColor(getColor(R.color.md_primary));
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            badge.setTypeface(null, android.graphics.Typeface.BOLD);
            badge.setBackgroundResource(R.drawable.bg_model_capability);
            badge.setPadding(Math.round(8 * d), Math.round(3 * d), Math.round(8 * d), Math.round(3 * d));
            top.addView(badge);
        }

        top.addView(makeMoreButton(d, muted, v -> showNoteMenu(v, entry)));
        card.addView(top);

        String snippet = JournalEntry.buildSnippet(displayTitle, entry.body);
        if (!snippet.isEmpty()) {
            TextView body = new TextView(this);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.topMargin = Math.round(4 * d);
            body.setLayoutParams(blp);
            body.setText(snippet);
            body.setTextColor(muted);
            body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            body.setMaxLines(2);
            card.addView(body);
        }

        card.setOnClickListener(v -> {
            Intent i = new Intent(this, NoteEditorActivity.class);
            i.putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, entry.id);
            startActivity(i);
        });
        return card;
    }

    private void showNoteMenu(View anchor, JournalEntry entry) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, R.string.journal_copy);
        menu.getMenu().add(0, 2, 1, R.string.journal_delete);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                copyText(entry.title, entry.body);
                return true;
            }
            if (item.getItemId() == 2) {
                confirmSoftDelete(entry, R.string.undo_deleted_note);
                return true;
            }
            return false;
        });
        menu.show();
    }

    // --- Tab 2: Dialogues ---

    private void refreshDialoguesTab() {
        List<JournalEntry> dialogues = store.list(JournalEntry.KIND_DIALOGUE, queryDialogues);
        int count = store.countByKind(JournalEntry.KIND_DIALOGUE);
        if (count > 0) {
            dialoguesSubtitle.setVisibility(View.VISIBLE);
            dialoguesSubtitle.setText(getResources().getQuantityString(
                    R.plurals.home_dialogues_count, count, count));
        } else {
            dialoguesSubtitle.setVisibility(View.GONE);
            dialoguesSubtitle.setText("");
        }

        listDialoguesContainer.removeAllViews();
        emptyDialogues.setVisibility(dialogues.isEmpty() ? View.VISIBLE : View.GONE);
        for (JournalEntry entry : dialogues) {
            listDialoguesContainer.addView(buildDialogueRow(entry));
        }
    }

    private View buildDialogueRow(JournalEntry entry) {
        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);

        LinearLayout card = makeCardLayout(d);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        List<DialogueTurn> turns = entry.parseTurns();
        List<String> langTags = JournalEntry.distinctLanguageTags(entry.langA, entry.langB, turns);
        StringBuilder langLabel = new StringBuilder();
        int shown = Math.min(2, langTags.size());
        for (int i = 0; i < shown; i++) {
            if (i > 0) langLabel.append(" · ");
            langLabel.append(DialogueSettings.shortCode(langTags.get(i)));
        }
        if (langTags.size() > 2) {
            langLabel.append(" · ").append(getString(R.string.dialogue_more_langs, langTags.size() - 2));
        }

        TextView badge = new TextView(this);
        badge.setText(langLabel.toString());
        badge.setTextColor(getColor(R.color.md_primary));
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        badge.setTypeface(null, android.graphics.Typeface.BOLD);
        badge.setBackgroundResource(R.drawable.bg_model_capability);
        badge.setPadding(Math.round(8 * d), Math.round(3 * d), Math.round(8 * d), Math.round(3 * d));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.setMarginEnd(Math.round(8 * d));
        badge.setLayoutParams(blp);
        top.addView(badge);

        TextView title = new TextView(this);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        title.setText(JournalEntry.isAutoDialogueTitle(entry.title, entry.langA, entry.langB)
                ? getString(R.string.nav_dialogues) : entry.title);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(1);
        top.addView(title);

        top.addView(makeMoreButton(d, muted, v -> showDialogueMenu(v, entry)));
        card.addView(top);

        String preview = JournalEntry.buildDialoguePreview(turns);
        if (!preview.isEmpty()) {
            TextView body = new TextView(this);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            plp.topMargin = Math.round(5 * d);
            body.setLayoutParams(plp);
            body.setText(preview);
            body.setTextColor(muted);
            body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            body.setMaxLines(2);
            card.addView(body);
        }

        TextView meta = new TextView(this);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = Math.round(4 * d);
        meta.setLayoutParams(mlp);
        meta.setText(formatDateLabel(entry.updatedAt) + " · " + entry.turnCount);
        meta.setTextColor(muted);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        card.addView(meta);

        card.setOnClickListener(v -> {
            Intent i = new Intent(this, DialogueDetailActivity.class);
            i.putExtra(DialogueDetailActivity.EXTRA_ENTRY_ID, entry.id);
            startActivity(i);
        });
        return card;
    }

    private void showDialogueMenu(View anchor, JournalEntry entry) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, R.string.dialogue_detail_continue);
        menu.getMenu().add(0, 2, 1, R.string.journal_delete);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                Intent i = new Intent(this, DialogueActivity.class);
                i.putExtra(DialogueActivity.EXTRA_ENTRY_ID, entry.id);
                startActivity(i);
                return true;
            }
            if (item.getItemId() == 2) {
                confirmSoftDelete(entry, R.string.undo_deleted_dialogue);
                return true;
            }
            return false;
        });
        menu.show();
    }

    // --- Unified 15-second Undo Whole-Object Deletion ---

    private void confirmSoftDelete(JournalEntry entry, int deletedMessageRes) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.journal_delete)
                .setMessage(entry.title.isEmpty() ? getString(deletedMessageRes) : entry.title)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.journal_delete, (d, w) -> {
                    if (playingEntryId == entry.id) stopListPlayback();
                    long timeoutMs = DeletionFinalizer.softDeleteWithUndo(this, entry.id, (id, mirrorRes) ->
                            mainHandler.post(() -> showMirrorDeleteFeedback(mirrorRes)));
                    if (timeoutMs <= 0) return;
                    refreshAll();
                    Snackbar snackbar = Snackbar.make(homeRoot, deletedMessageRes, (int) Math.min(Integer.MAX_VALUE, timeoutMs));
                    snackbar.setAction(R.string.undo_delete_action, v -> {
                        if (DeletionFinalizer.undoDelete(this, entry.id)) {
                            refreshAll();
                            Toast.makeText(this, R.string.undo_restored, Toast.LENGTH_SHORT).show();
                        }
                    });
                    snackbar.show();
                })
                .show();
    }

    private void showMirrorDeleteFeedback(MarkdownMirror.DeleteResult res) {
        if (isFinishing() || isDestroyed() || res == null) return;
        if (res == MarkdownMirror.DeleteResult.STILL_EXISTS) {
            Toast.makeText(this, R.string.mirror_delete_still_exists, Toast.LENGTH_LONG).show();
        } else if (res == MarkdownMirror.DeleteResult.UNVERIFIED_NO_ACCESS) {
            Toast.makeText(this, R.string.mirror_delete_unverified, Toast.LENGTH_LONG).show();
            refreshSettingsTab();
        }
    }

    // --- Tab 3: Settings ---

    private void refreshSettingsTab() {
        boolean kbReady = isKeyboardEnabled() && isKeyboardSelected() && hasMicPermission();
        keyboardStatus.setText(kbReady ? getString(R.string.app_name) : getString(R.string.settings_setup_action));

        String modelName = activeSpeechModelName();
        modelStatus.setText(modelName != null ? modelName : getString(R.string.settings_choose_action));

        boolean procOn = PostProcessingSettings.isEnabled(this);
        if (!procOn) {
            processingStatus.setText(R.string.processing_mode_raw);
        } else {
            String lang = TranslationSettings.available(this) ? TranslationSettings.selected(this) : "";
            String variantName = VariantStore.getName(this, VariantStore.getSelected(this));
            processingStatus.setText(lang.isEmpty()
                    ? variantName
                    : variantName + " · " + lang.toUpperCase(Locale.ROOT));
        }

        String host = PostProcessingSettings.displayHost(this);
        aiServerStatus.setText(host.isEmpty() ? getString(R.string.settings_setup_action) : host);

        int muted = MaterialColors.getColor(markdownMirrorStatus,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        if (!MarkdownMirror.isEnabled(this)) {
            markdownMirrorStatus.setText(R.string.settings_off_short);
            markdownMirrorStatus.setTextColor(muted);
        } else if (MarkdownMirror.hasAccessLost(this)) {
            markdownMirrorStatus.setText(R.string.mirror_restore_access);
            markdownMirrorStatus.setTextColor(getColor(R.color.status_warn));
        } else {
            String folder = MarkdownMirror.getFolderLabel(this);
            markdownMirrorStatus.setText(folder.isEmpty() ? getString(R.string.settings_on_short) : folder);
            markdownMirrorStatus.setTextColor(muted);
        }

        refreshThemeSegments();
    }

    private void selectTheme(int mode) {
        if (ThemePrefs.getMode(this) == mode) return;
        Haptics.keyTap(segThemeSystem);
        ThemePrefs.setMode(this, mode);
        refreshThemeSegments();
    }

    private void refreshThemeSegments() {
        int mode = ThemePrefs.getMode(this);
        styleThemeSegment(segThemeSystem, mode == AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
        styleThemeSegment(segThemeLight, mode == AppCompatDelegate.MODE_NIGHT_NO);
        styleThemeSegment(segThemeDark, mode == AppCompatDelegate.MODE_NIGHT_YES);
    }

    private void styleThemeSegment(TextView view, boolean active) {
        styleSegment(view, active);
    }

    static void styleSegment(TextView view, boolean active) {
        if (view == null) return;
        view.setBackgroundResource(active ? R.drawable.bg_segment_selected : 0);
        view.setTextColor(active
                ? ContextCompat.getColor(view.getContext(), R.color.md_on_primary_container)
                : MaterialColors.getColor(view,
                        com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158));
        view.setTypeface(null, active ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
    }

    // --- Live Recorder & Job Listeners ---

    private void updateRecordingBanner(boolean active, boolean paused, long elapsedMs) {
        if (!active) {
            recordingBanner.setVisibility(View.GONE);
            return;
        }
        recordingBanner.setVisibility(View.VISIBLE);
        String time = RecorderMark.formatTime(elapsedMs);
        if (paused && RecorderService.isPausedAfterCall()) {
            recordingBannerText.setText(getString(R.string.recorder_paused_after_call) + " (" + time + ")");
        } else {
            recordingBannerText.setText(getString(
                    paused ? R.string.home_recording_live_paused : R.string.home_recording_live_banner,
                    time));
        }
        int accentColor = getColor(paused ? R.color.status_warn : R.color.wave_rec_start);
        recordingBannerText.setTextColor(accentColor);
        if (recordingBannerDot.getBackground() != null) {
            recordingBannerDot.getBackground().mutate().setTint(accentColor);
        }
        recordingBanner.setBackgroundResource(paused ? R.drawable.bg_banner_warn : R.drawable.bg_error_banner);
    }

    @Override
    public void onRecorderStateChanged(boolean active, boolean paused, long elapsedMs) {
        updateRecordingBanner(active, paused, elapsedMs);
    }

    @Override public void onRecorderLevel(float normalizedLevel) {}
    @Override public void onRecorderMarksChanged(List<RecorderMark> marks) {}
    @Override public void onRecorderSaved(long entryId, boolean autoTranscribe) { refreshRecordingsTab(); }
    @Override public void onRecorderError(String message) {}

    @Override
    public void onJobUpdated(VoxFlowJobQueue.JobSnapshot snapshot) {
        if (!isFinishing() && !isDestroyed()) {
            refreshRecordingsTab();
        }
    }

    // --- System Status Helpers ---

    private String activeSpeechModelName() {
        if (StreamingSettings.enabled(this) && StreamingSettings.hasModel(this)) {
            return getString(R.string.model_gigaam_v4);
        }
        return ModelStore.ordinaryModelName(this);
    }

    private void requestMic() {
        if (!hasMicPermission()) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQUEST_MIC);
        }
    }

    private boolean hasMicPermission() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MIC) refreshAll();
    }

    private boolean isKeyboardEnabled() {
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm == null) return false;
        String pkg = getPackageName();
        for (InputMethodInfo info : imm.getEnabledInputMethodList()) {
            if (pkg.equals(info.getPackageName())) return true;
        }
        return false;
    }

    private boolean isKeyboardSelected() {
        String current = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        if (current == null || current.isEmpty()) return false;
        ComponentName cn = ComponentName.unflattenFromString(current);
        return cn != null && getPackageName().equals(cn.getPackageName());
    }

    // --- UI Utility Helpers ---

    private LinearLayout makeCardLayout(float d) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_group_card);
        card.setPadding(Math.round(14 * d), Math.round(12 * d), Math.round(14 * d), Math.round(12 * d));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Math.round(10 * d);
        card.setLayoutParams(lp);
        card.setClickable(true);
        card.setFocusable(true);
        return card;
    }

    private ImageButton makeMoreButton(float d, int tint, View.OnClickListener listener) {
        ImageButton more = new ImageButton(this);
        more.setLayoutParams(new LinearLayout.LayoutParams(Math.round(40 * d), Math.round(40 * d)));
        TypedValue ripple = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        if (ripple.resourceId != 0) more.setBackgroundResource(ripple.resourceId);
        more.setImageResource(R.drawable.ic_more_vert);
        more.setColorFilter(tint);
        more.setContentDescription(getString(R.string.more_options));
        more.setOnClickListener(listener);
        return more;
    }

    private void copyText(String title, String body) {
        String full = (title != null && !title.isEmpty() && body != null && !body.isEmpty())
                ? title + "\n\n" + body
                : (body != null && !body.isEmpty() ? body : (title == null ? "" : title));
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("VoxFlow", full));
            Toast.makeText(this, R.string.journal_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private String dateGroupHeader(long ts) {
        Calendar now = Calendar.getInstance();
        Calendar item = Calendar.getInstance();
        item.setTimeInMillis(ts);
        if (now.get(Calendar.YEAR) == item.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == item.get(Calendar.DAY_OF_YEAR)) {
            return getString(R.string.journal_group_today);
        }
        now.add(Calendar.DAY_OF_YEAR, -1);
        if (now.get(Calendar.YEAR) == item.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == item.get(Calendar.DAY_OF_YEAR)) {
            return getString(R.string.journal_group_yesterday);
        }
        return new SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(new Date(ts));
    }

    private String formatDateLabel(long ts) {
        return new SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(new Date(ts));
    }

    private String versionLine() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && pi.versionName != null) {
                return getString(R.string.app_name) + " " + pi.versionName.replace("-debug", "");
            }
        } catch (Exception ignored) {
        }
        return getString(R.string.app_name) + " 0.40.0";
    }
}
