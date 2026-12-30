package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;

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
 * VoxFlow 0.40.1 main shell with a unified root header (Rhythm mark + title + collapsible
 * in-header search) and 4 bottom navigation tabs: Recordings, Notes, Dialogues, and Settings.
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
    private static final String STATE_SEARCH_OPEN_REC = "search_open_rec";
    private static final String STATE_SEARCH_OPEN_NOTES = "search_open_notes";
    private static final String STATE_SEARCH_OPEN_DLG = "search_open_dlg";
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
    private boolean searchOpenRecordings = false;
    private boolean searchOpenNotes = false;
    private boolean searchOpenDialogues = false;
    private boolean suppressSearchWatcher = false;
    private long activeSpeakerProfileId = -1L;
    private String activeSpeakerName = "";
    private int lastFilteredCount = 0;

    // Inline list audio preview player
    private MediaPlayer listPlayer;
    private AudioFocusPauser listAudioFocus;
    private long playingEntryId = -1L;
    private RecordingWaveBarView playingWaveView;
    private final Runnable playbackTicker = new Runnable() {
        @Override
        public void run() {
            if (listPlayer != null && playingEntryId > 0) {
                try {
                    int dur = listPlayer.getDuration();
                    int pos = listPlayer.getCurrentPosition();
                    if (dur > 0 && playingWaveView != null) {
                        playingWaveView.setProgress((float) pos / (float) dur);
                    }
                    if (listPlayer.isPlaying()) {
                        mainHandler.postDelayed(this, 80L);
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
    };

    // Shared root header
    private View rootHeaderNormal;
    private TextView rootHeaderTitle;
    private ImageButton btnRootSearch;
    private View rootHeaderSearch;
    private ImageButton btnRootSearchBack;
    private EditText inputRootSearch;
    private TextView txtRootSearchCount;
    private ImageButton btnRootSearchSpeakers;
    private ImageButton btnRootSearchClear;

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
    private View[] navTabs;
    private View[] navPills;
    private ImageView[] navIcons;
    private TextView[] navLabels;

    // Recordings tab views
    private View recSpeakerFilterRow;
    private TextView recSpeakerFilterChip;
    private View cardRecQuickstart;
    private TextView txtRecQuickstartStep;
    private LinearLayout recJobsContainer;
    private LinearLayout listRecordingsContainer;
    private View emptyRecordings;
    private TextView emptyRecordingsTitle;
    private TextView emptyRecordingsBody;
    private com.google.android.material.button.MaterialButton btnTabRecord;
    private View btnRecSearchAll;
    private View btnEmptyRecVoices;
    private boolean lastRecorderActiveState = false;

    // Notes tab views
    private LinearLayout notesDraftsContainer;
    private LinearLayout listNotesContainer;
    private View emptyNotes;
    private TextView emptyNotesTitle;
    private View btnNotesSearchAll;

    // Dialogues tab views
    private LinearLayout listDialoguesContainer;
    private View emptyDialogues;
    private TextView emptyDialoguesTitle;
    private TextView emptyDialoguesBody;
    private View btnDialoguesSearchAll;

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

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (isActiveTabSearchOpen()) {
                    closeActiveSearch();
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });

        if (savedInstanceState != null) {
            activeTab = savedInstanceState.getInt(STATE_TAB, TAB_RECORDINGS);
            queryRecordings = savedInstanceState.getString(STATE_Q_REC, "");
            queryNotes = savedInstanceState.getString(STATE_Q_NOTES, "");
            queryDialogues = savedInstanceState.getString(STATE_Q_DLG, "");
            searchOpenRecordings = savedInstanceState.getBoolean(STATE_SEARCH_OPEN_REC, !queryRecordings.isEmpty());
            searchOpenNotes = savedInstanceState.getBoolean(STATE_SEARCH_OPEN_NOTES, !queryNotes.isEmpty());
            searchOpenDialogues = savedInstanceState.getBoolean(STATE_SEARCH_OPEN_DLG, !queryDialogues.isEmpty());
            activeSpeakerProfileId = savedInstanceState.getLong(STATE_SPEAKER_ID, -1L);
            activeSpeakerName = savedInstanceState.getString(STATE_SPEAKER_NAME, "");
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
        bgExecutor.execute(() -> {
            int recovered = store.recoverPendingRecordings(
                    RecorderService.getActiveRecordingFileName(),
                    getString(R.string.recorder_recovered_title));
            if (recovered > 0) {
                mainHandler.post(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        refreshActiveTab();
                    }
                });
            }
        });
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
        outState.putBoolean(STATE_SEARCH_OPEN_REC, searchOpenRecordings);
        outState.putBoolean(STATE_SEARCH_OPEN_NOTES, searchOpenNotes);
        outState.putBoolean(STATE_SEARCH_OPEN_DLG, searchOpenDialogues);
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
        DeletionFinalizer.PendingUndoNotice notice = DeletionFinalizer.consumePendingUndoNotice();
        if (notice != null) {
            showUndoDeleteSnackbar(notice.entryId, notice.messageRes, notice.remainingMs());
        }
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
        rootHeaderNormal = findViewById(R.id.root_header_normal);
        rootHeaderTitle = findViewById(R.id.root_header_title);
        btnRootSearch = findViewById(R.id.btn_root_search);
        rootHeaderSearch = findViewById(R.id.root_header_search);
        btnRootSearchBack = findViewById(R.id.btn_root_search_back);
        inputRootSearch = findViewById(R.id.input_root_search);
        txtRootSearchCount = findViewById(R.id.txt_root_search_count);
        btnRootSearchSpeakers = findViewById(R.id.btn_root_search_speakers);
        btnRootSearchClear = findViewById(R.id.btn_root_search_clear);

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

        navTabs = new View[]{
                findViewById(R.id.nav_tab_recordings),
                findViewById(R.id.nav_tab_notes),
                findViewById(R.id.nav_tab_dialogues),
                findViewById(R.id.nav_tab_settings)
        };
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

        recSpeakerFilterRow = findViewById(R.id.rec_speaker_filter_row);
        recSpeakerFilterChip = findViewById(R.id.txt_rec_speaker_filter);
        cardRecQuickstart = findViewById(R.id.card_rec_quickstart);
        txtRecQuickstartStep = findViewById(R.id.txt_rec_quickstart_step);
        recJobsContainer = findViewById(R.id.rec_jobs_container);
        listRecordingsContainer = findViewById(R.id.list_recordings_container);
        emptyRecordings = findViewById(R.id.empty_recordings);
        emptyRecordingsTitle = findViewById(R.id.txt_empty_recordings_title);
        emptyRecordingsBody = findViewById(R.id.txt_empty_recordings_body);
        btnRecSearchAll = findViewById(R.id.btn_rec_search_all);
        btnEmptyRecVoices = findViewById(R.id.btn_empty_rec_voices);
        btnTabRecord = findViewById(R.id.btn_tab_record);

        notesDraftsContainer = findViewById(R.id.notes_drafts_container);
        listNotesContainer = findViewById(R.id.list_notes_container);
        emptyNotes = findViewById(R.id.empty_notes);
        emptyNotesTitle = findViewById(R.id.txt_empty_notes_title);
        btnNotesSearchAll = findViewById(R.id.btn_notes_search_all);

        listDialoguesContainer = findViewById(R.id.list_dialogues_container);
        emptyDialogues = findViewById(R.id.empty_dialogues);
        emptyDialoguesTitle = findViewById(R.id.txt_empty_dialogues_title);
        emptyDialoguesBody = findViewById(R.id.txt_empty_dialogues_body);
        btnDialoguesSearchAll = findViewById(R.id.btn_dialogues_search_all);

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
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                btnRecord.setLayoutParams(rlp);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                ilp.topMargin = Math.round(8 * d);
                ilp.setMarginStart(0);
                btnImport.setLayoutParams(ilp);
            }
            LinearLayout themeRow = findViewById(R.id.row_theme);
            if (themeRow != null && segThemeSystem != null && segThemeLight != null && segThemeDark != null) {
                float d = getResources().getDisplayMetrics().density;
                int padH = Math.round(14 * d);
                int padV = Math.round(10 * d);
                int gap = Math.round(4 * d);
                int minH = Math.round(48 * d);
                themeRow.setOrientation(LinearLayout.VERTICAL);
                TextView[] segs = { segThemeSystem, segThemeLight, segThemeDark };
                for (int i = 0; i < segs.length; i++) {
                    TextView seg = segs[i];
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    slp.topMargin = i > 0 ? gap : 0;
                    seg.setLayoutParams(slp);
                    seg.setMinimumHeight(minH);
                    seg.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                    seg.setPadding(padH, padV, padH, padV);
                }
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

        // Shared header search
        btnRootSearch.setOnClickListener(v -> {
            Haptics.keyTap(v);
            openActiveSearch();
        });
        btnRootSearchBack.setOnClickListener(v -> {
            Haptics.keyTap(v);
            closeActiveSearch();
        });
        btnRootSearchClear.setOnClickListener(v -> {
            inputRootSearch.setText("");
            inputRootSearch.requestFocus();
        });
        btnRootSearchSpeakers.setOnClickListener(v -> {
            Haptics.keyTap(v);
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null && inputRootSearch != null) {
                imm.hideSoftInputFromWindow(inputRootSearch.getWindowToken(), 0);
            }
            if (inputRootSearch != null) inputRootSearch.clearFocus();
            openSpeakerProfilesDialog();
        });
        inputRootSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (suppressSearchWatcher) return;
                String q = s == null ? "" : s.toString();
                setActiveTabQuery(q);
                btnRootSearchClear.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                refreshActiveTab();
            }
        });

        // Recordings tab actions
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

        View.OnClickListener searchAllListener = v -> {
            Intent i = new Intent(this, JournalActivity.class);
            i.putExtra(JournalActivity.EXTRA_FOCUS_SEARCH, true);
            startActivity(i);
        };
        btnRecSearchAll.setOnClickListener(searchAllListener);
        btnNotesSearchAll.setOnClickListener(searchAllListener);
        btnDialoguesSearchAll.setOnClickListener(searchAllListener);
        btnEmptyRecVoices.setOnClickListener(v -> {
            Haptics.keyTap(v);
            openSpeakerProfilesDialog();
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

    // --- Shared Root Header & In-Header Search ---

    private boolean isActiveTabSearchOpen() {
        switch (activeTab) {
            case TAB_RECORDINGS: return searchOpenRecordings;
            case TAB_NOTES: return searchOpenNotes;
            case TAB_DIALOGUES: return searchOpenDialogues;
            default: return false;
        }
    }

    private void setActiveTabSearchOpen(boolean open) {
        switch (activeTab) {
            case TAB_RECORDINGS: searchOpenRecordings = open; break;
            case TAB_NOTES: searchOpenNotes = open; break;
            case TAB_DIALOGUES: searchOpenDialogues = open; break;
            default: break;
        }
    }

    private String getActiveTabQuery() {
        switch (activeTab) {
            case TAB_RECORDINGS: return queryRecordings;
            case TAB_NOTES: return queryNotes;
            case TAB_DIALOGUES: return queryDialogues;
            default: return "";
        }
    }

    private void setActiveTabQuery(String q) {
        String safe = q == null ? "" : q;
        switch (activeTab) {
            case TAB_RECORDINGS: queryRecordings = safe; break;
            case TAB_NOTES: queryNotes = safe; break;
            case TAB_DIALOGUES: queryDialogues = safe; break;
            default: break;
        }
    }

    private void openActiveSearch() {
        if (activeTab == TAB_SETTINGS) return;
        setActiveTabSearchOpen(true);
        syncRootHeader();
        refreshQuickStartCards();
        inputRootSearch.requestFocus();
        inputRootSearch.setSelection(inputRootSearch.getText().length());
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) {
            imm.showSoftInput(inputRootSearch, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void closeActiveSearch() {
        setActiveTabSearchOpen(false);
        setActiveTabQuery("");
        hideKeyboard(inputRootSearch);
        syncRootHeader();
        refreshActiveTab();
    }

    private void hideKeyboard(View v) {
        if (v == null) return;
        v.clearFocus();
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) {
            imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        }
    }

    private void syncRootHeader() {
        int titleRes;
        int hintRes = R.string.journal_search_hint_recordings;
        int tabItemCount = 0;
        switch (activeTab) {
            case TAB_RECORDINGS:
                titleRes = R.string.nav_recordings;
                hintRes = R.string.journal_search_hint_recordings;
                tabItemCount = store.countByKind(JournalEntry.KIND_RECORDING);
                break;
            case TAB_NOTES:
                titleRes = R.string.nav_notes;
                hintRes = R.string.journal_search_hint_notes;
                tabItemCount = store.countByKind(JournalEntry.KIND_NOTE);
                break;
            case TAB_DIALOGUES:
                titleRes = R.string.nav_dialogues;
                hintRes = R.string.journal_search_hint_dialogues;
                tabItemCount = store.countByKind(JournalEntry.KIND_DIALOGUE);
                break;
            default:
                titleRes = R.string.nav_settings;
                break;
        }

        rootHeaderTitle.setText(titleRes);
        boolean open = isActiveTabSearchOpen() && activeTab != TAB_SETTINGS;
        if (open) {
            rootHeaderNormal.setVisibility(View.GONE);
            rootHeaderSearch.setVisibility(View.VISIBLE);
            inputRootSearch.setHint(hintRes);
            String q = getActiveTabQuery();
            if (!q.equals(inputRootSearch.getText().toString())) {
                suppressSearchWatcher = true;
                inputRootSearch.setText(q);
                inputRootSearch.setSelection(q.length());
                suppressSearchWatcher = false;
            }
            btnRootSearchClear.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
            btnRootSearchSpeakers.setVisibility(activeTab == TAB_RECORDINGS ? View.VISIBLE : View.GONE);
            if (activeTab == TAB_RECORDINGS) {
                int muted = MaterialColors.getColor(btnRootSearchSpeakers,
                        com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
                btnRootSearchSpeakers.setColorFilter(DiarizationModels.shouldDiarize(this)
                        ? getColor(R.color.md_primary) : muted);
            }
            if (!q.trim().isEmpty()) {
                txtRootSearchCount.setVisibility(View.VISIBLE);
                txtRootSearchCount.setText(String.valueOf(lastFilteredCount));
            } else {
                txtRootSearchCount.setVisibility(View.GONE);
            }
        } else {
            rootHeaderSearch.setVisibility(View.GONE);
            rootHeaderNormal.setVisibility(View.VISIBLE);
            boolean hasSpeakerFilter = activeTab == TAB_RECORDINGS
                    && (activeSpeakerProfileId > 0 || !activeSpeakerName.isEmpty());
            boolean showSearchBtn = activeTab != TAB_SETTINGS && (tabItemCount > 0 || hasSpeakerFilter);
            btnRootSearch.setVisibility(showSearchBtn ? View.VISIBLE : View.GONE);
        }
    }

    private void openSpeakerProfilesDialog() {
        SpeakerProfilesDialog.show(this, this::refreshRecordingsTab, (profileId, profileName) -> {
            activeSpeakerProfileId = profileId;
            activeSpeakerName = profileName == null ? "" : profileName.trim();
            refreshRecordingsTab();
        });
    }

    private void selectTab(int tab, boolean userTap) {
        if (userTap && tab == activeTab) {
            scrollActiveTabToTop();
            return;
        }
        if (userTap && activeTab != tab && isActiveTabSearchOpen()) {
            hideKeyboard(inputRootSearch);
        }
        activeTab = tab;
        pageRecordings.setVisibility(tab == TAB_RECORDINGS ? View.VISIBLE : View.GONE);
        pageNotes.setVisibility(tab == TAB_NOTES ? View.VISIBLE : View.GONE);
        pageDialogues.setVisibility(tab == TAB_DIALOGUES ? View.VISIBLE : View.GONE);
        pageSettings.setVisibility(tab == TAB_SETTINGS ? View.VISIBLE : View.GONE);
        updateBottomNavVisuals();
        refreshActiveTab();
        syncRootHeader();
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
        int activeIconInk = getColor(R.color.md_on_primary_container);
        int muted = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        for (int i = 0; i < 4; i++) {
            boolean selected = (i == activeTab);
            navTabs[i].setSelected(selected);
            navPills[i].setBackgroundResource(selected ? R.drawable.bg_nav_pill : 0);
            navIcons[i].setColorFilter(selected ? activeIconInk : muted);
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
        syncRootHeader();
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
        syncRootHeader();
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
        boolean hideForSearch = searchOpenRecordings || !queryRecordings.trim().isEmpty();
        cardRecQuickstart.setVisibility((allDone || hideForSearch) ? View.GONE : View.VISIBLE);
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
        if (activeTab == TAB_RECORDINGS) {
            lastFilteredCount = filtered.size();
        }

        boolean hasSpeakerFilter = activeSpeakerProfileId > 0 || !activeSpeakerName.isEmpty();
        recSpeakerFilterRow.setVisibility(hasSpeakerFilter ? View.VISIBLE : View.GONE);
        if (hasSpeakerFilter) {
            recSpeakerFilterChip.setText(getString(R.string.diar_filter_active, activeSpeakerName));
        }

        renderActiveJobs();
        refreshQuickStartCards();

        playingWaveView = null;
        listRecordingsContainer.removeAllViews();
        boolean searching = !queryRecordings.trim().isEmpty() || hasSpeakerFilter;
        if (filtered.isEmpty()) {
            emptyRecordings.setVisibility(View.VISIBLE);
            if (searching) {
                emptyRecordingsTitle.setText(R.string.journal_empty_search_title);
                emptyRecordingsBody.setText(R.string.journal_empty_search_body);
                emptyRecordingsBody.setVisibility(View.VISIBLE);
                btnRecSearchAll.setVisibility(View.VISIBLE);
                btnEmptyRecVoices.setVisibility(View.GONE);
            } else {
                emptyRecordingsTitle.setText(R.string.journal_empty_recordings_title);
                emptyRecordingsBody.setVisibility(View.GONE);
                btnRecSearchAll.setVisibility(View.GONE);
                boolean hasProfilesOrDiar = DiarizationModels.isInstalled(this)
                        || !store.listSpeakerProfiles().isEmpty();
                btnEmptyRecVoices.setVisibility(hasProfilesOrDiar ? View.VISIBLE : View.GONE);
            }
        } else {
            emptyRecordings.setVisibility(View.GONE);
            float d = getResources().getDisplayMetrics().density;
            String lastBucket = "";
            for (JournalEntry entry : filtered) {
                String bucket = dateGroupHeader(entry.updatedAt);
                if (!bucket.equals(lastBucket)) {
                    boolean first = lastBucket.isEmpty();
                    lastBucket = bucket;
                    listRecordingsContainer.addView(makeDateGroupHeader(bucket, d, first));
                }
                listRecordingsContainer.addView(buildRecordingRow(entry));
            }
        }
        if (activeTab == TAB_RECORDINGS) syncRootHeader();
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
        card.setPadding(Math.round(16 * d), Math.round(14 * d), Math.round(16 * d), Math.round(14 * d));
        applySelectableForeground(card);

        // Title + subtle chevron
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        title.setText(entry.title.isEmpty() ? getString(R.string.nav_recordings) : entry.title);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(2);
        top.addView(title);

        ImageView chevron = new ImageView(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(Math.round(18 * d), Math.round(18 * d));
        clp.setMarginStart(Math.round(8 * d));
        chevron.setLayoutParams(clp);
        chevron.setImageResource(R.drawable.vf_right);
        chevron.setColorFilter(muted);
        chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        top.addView(chevron);
        card.addView(top);

        // Time + optional compact status ("Без расшифровки" / "Только текст")
        StringBuilder meta = new StringBuilder(formatTimeOnly(entry.updatedAt));
        if (!entry.hasAudio()) {
            meta.append(" · ").append(getString(R.string.recording_status_text_only));
        } else if (entry.body == null || entry.body.trim().isEmpty()) {
            meta.append(" · ").append(getString(R.string.recording_status_no_transcript));
        }
        TextView metaView = new TextView(this);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = Math.round(3 * d);
        metaView.setLayoutParams(mlp);
        metaView.setText(meta.toString());
        metaView.setTextColor(muted);
        metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        card.addView(metaView);

        // Playback row with Play button + real waveform/track + duration (only if audio exists)
        if (entry.hasAudio()) {
            LinearLayout audioRow = new LinearLayout(this);
            audioRow.setOrientation(LinearLayout.HORIZONTAL);
            audioRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            alp.topMargin = Math.round(12 * d);
            audioRow.setLayoutParams(alp);

            ImageButton playBtn = new ImageButton(this);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(Math.round(48 * d), Math.round(48 * d));
            playBtn.setLayoutParams(plp);
            playBtn.setBackgroundResource(R.drawable.bg_play_circle);
            boolean blockedByRecorder = RecorderService.isActive() || MicrophoneArbiter.isPlaybackBlockedByRecorder();
            boolean isPlayingThis = !blockedByRecorder && playingEntryId == entry.id;
            String recTitle = entry.title.isEmpty() ? getString(R.string.nav_recordings) : entry.title;
            playBtn.setImageResource(isPlayingThis ? R.drawable.vf_stop : R.drawable.vf_contour_play);
            playBtn.setColorFilter(isPlayingThis ? primary : onSurface);
            playBtn.setPadding(Math.round(13 * d), Math.round(13 * d), Math.round(13 * d), Math.round(13 * d));
            playBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
            if (blockedByRecorder) {
                playBtn.setEnabled(false);
                playBtn.setAlpha(0.38f);
                playBtn.setContentDescription(getString(R.string.recording_play_blocked_cd));
            } else {
                playBtn.setEnabled(true);
                playBtn.setAlpha(1f);
                playBtn.setContentDescription(getString(
                        isPlayingThis ? R.string.recording_stop_play_cd : R.string.recording_play_cd,
                        recTitle));
                playBtn.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    toggleListAudioPlayback(entry);
                });
            }
            audioRow.addView(playBtn);

            RecordingWaveBarView wave = new RecordingWaveBarView(this);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(0, Math.round(28 * d), 1f);
            wlp.setMarginStart(Math.round(12 * d));
            wlp.setMarginEnd(Math.round(12 * d));
            wave.setLayoutParams(wlp);
            wave.setPeaks(JournalEntry.decodePeaks(entry.peaksJson));
            if (isPlayingThis) {
                playingWaveView = wave;
                if (listPlayer != null) {
                    try {
                        int dur = listPlayer.getDuration();
                        if (dur > 0) wave.setProgress((float) listPlayer.getCurrentPosition() / (float) dur);
                    } catch (RuntimeException ignored) {}
                }
            }
            audioRow.addView(wave);

            TextView durView = new TextView(this);
            durView.setText(RecorderMark.formatTime(entry.durationMs));
            durView.setTextColor(muted);
            durView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            durView.setFontFeatureSettings("tnum");
            audioRow.addView(durView);

            card.addView(audioRow);
        }

        if (!queryRecordings.trim().isEmpty()) {
            JournalSearchMatch match = JournalSearchMatch.findMatch(entry, queryRecordings);
            if (match != null && !match.snippet.isEmpty()) {
                TextView snippetView = new TextView(this);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                slp.topMargin = Math.round(10 * d);
                snippetView.setLayoutParams(slp);
                snippetView.setPadding(Math.round(10 * d), Math.round(7 * d), Math.round(10 * d), Math.round(7 * d));
                snippetView.setBackgroundResource(R.drawable.bg_filter_chip);
                snippetView.setTextColor(muted);
                snippetView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                snippetView.setMaxLines(2);
                snippetView.setEllipsize(TextUtils.TruncateAt.END);
                snippetView.setText(JournalSearchMatch.highlightMatch(
                        match.snippet,
                        queryRecordings,
                        getColor(R.color.md_primary_container),
                        getColor(R.color.md_on_primary_container)));
                card.addView(snippetView);
            }
        }

        card.setOnClickListener(v -> openRecording(entry.id));
        card.setOnLongClickListener(v -> {
            showRecordingMenu(v, entry);
            return true;
        });
        ViewCompat.addAccessibilityAction(card, getString(R.string.home_item_actions), (v, args) -> {
            showRecordingMenu(v, entry);
            return true;
        });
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
            mainHandler.post(playbackTicker);
        } catch (IOException | RuntimeException e) {
            stopListPlayback();
            Toast.makeText(this, R.string.recorder_error_decode, Toast.LENGTH_SHORT).show();
        }
    }

    private void stopListPlayback() {
        mainHandler.removeCallbacks(playbackTicker);
        playingEntryId = -1L;
        playingWaveView = null;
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
        menu.getMenu().add(0, 3, 1, R.string.diar_cd);
        menu.getMenu().add(0, 2, 2, R.string.journal_delete);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                copyText(entry.title, !entry.summary.isEmpty() ? entry.summary : entry.body);
                return true;
            }
            if (item.getItemId() == 3) {
                openSpeakerProfilesDialog();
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
        if (activeTab == TAB_NOTES) {
            lastFilteredCount = notes.size();
        }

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
        boolean searching = !queryNotes.trim().isEmpty();
        if (notes.isEmpty()) {
            emptyNotes.setVisibility(View.VISIBLE);
            emptyNotesTitle.setText(searching ? R.string.journal_empty_search_title : R.string.journal_empty_notes_title);
            btnNotesSearchAll.setVisibility(searching ? View.VISIBLE : View.GONE);
        } else {
            emptyNotes.setVisibility(View.GONE);
            String lastBucket = "";
            LinearLayout groupCard = null;
            for (JournalEntry entry : notes) {
                String bucket = dateGroupHeader(entry.updatedAt);
                if (!bucket.equals(lastBucket)) {
                    boolean first = lastBucket.isEmpty();
                    lastBucket = bucket;
                    listNotesContainer.addView(makeDateGroupHeader(bucket, d, first));
                    groupCard = makeGroupCardContainer(d);
                    listNotesContainer.addView(groupCard);
                } else if (groupCard != null) {
                    groupCard.addView(makeInsetDivider(d));
                }
                if (groupCard != null) {
                    groupCard.addView(buildNoteGroupRow(entry));
                }
            }
        }
        if (activeTab == TAB_NOTES) syncRootHeader();
    }

    private View buildNoteGroupRow(JournalEntry entry) {
        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int primary = getColor(R.color.md_primary);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(Math.round(16 * d), Math.round(14 * d), Math.round(16 * d), Math.round(14 * d));
        row.setMinimumHeight(Math.round(56 * d));
        row.setClickable(true);
        row.setFocusable(true);
        applySelectableForeground(row);

        // Top line: Title + HH:mm
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        String displayTitle = JournalEntry.deriveNoteTitle(entry.title, entry.body, getString(R.string.note_editor_title_new));
        title.setText(displayTitle);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(2);
        top.addView(title);

        TextView timeView = new TextView(this);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.setMarginStart(Math.round(12 * d));
        timeView.setLayoutParams(tlp);
        timeView.setText(formatTimeOnly(entry.updatedAt));
        timeView.setTextColor(muted);
        timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        timeView.setFontFeatureSettings("tnum");
        top.addView(timeView);
        row.addView(top);

        // Second line: task progress bar / checkmark OR single-line snippet
        RecordingTasks.Progress tasks = RecordingTasks.countMarkdownTasks(entry.body);
        if (tasks.total > 0) {
            LinearLayout progressRow = new LinearLayout(this);
            progressRow.setOrientation(LinearLayout.HORIZONTAL);
            progressRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            plp.topMargin = Math.round(7 * d);
            progressRow.setLayoutParams(plp);

            if (tasks.done >= tasks.total) {
                ImageView check = new ImageView(this);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(Math.round(16 * d), Math.round(16 * d));
                clp.setMarginEnd(Math.round(6 * d));
                check.setLayoutParams(clp);
                check.setImageResource(R.drawable.vf_check);
                check.setColorFilter(primary);
                check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                progressRow.addView(check);

                TextView doneLabel = new TextView(this);
                doneLabel.setText(getString(R.string.tasks_done_of_total, tasks.done, tasks.total));
                doneLabel.setTextColor(primary);
                doneLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                doneLabel.setTypeface(null, android.graphics.Typeface.BOLD);
                progressRow.addView(doneLabel);
            } else {
                int trackW = Math.round(84 * d);
                int trackH = Math.round(5 * d);
                FrameLayout track = new FrameLayout(this);
                LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(trackW, trackH);
                trlp.setMarginEnd(Math.round(10 * d));
                track.setLayoutParams(trlp);
                GradientDrawable trackBg = new GradientDrawable();
                trackBg.setColor(getColor(R.color.note_progress_track));
                trackBg.setCornerRadius(trackH * 0.5f);
                track.setBackground(trackBg);

                if (tasks.done > 0) {
                    int fillW = Math.max(trackH, Math.round(trackW * ((float) tasks.done / (float) tasks.total)));
                    View fill = new View(this);
                    fill.setLayoutParams(new FrameLayout.LayoutParams(fillW, trackH));
                    GradientDrawable fillBg = new GradientDrawable();
                    fillBg.setColor(primary);
                    fillBg.setCornerRadius(trackH * 0.5f);
                    fill.setBackground(fillBg);
                    track.addView(fill);
                }
                progressRow.addView(track);

                TextView progressLabel = new TextView(this);
                progressLabel.setText(getString(R.string.tasks_done_of_total, tasks.done, tasks.total));
                progressLabel.setTextColor(muted);
                progressLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                progressRow.addView(progressLabel);
            }
            row.addView(progressRow);
        } else {
            String snippet = JournalEntry.buildSnippet(displayTitle, entry.body);
            if (!snippet.isEmpty()) {
                TextView body = new TextView(this);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                blp.topMargin = Math.round(5 * d);
                body.setLayoutParams(blp);
                body.setText(snippet);
                body.setTextColor(muted);
                body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                body.setMaxLines(1);
                body.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(body);
            }
        }

        row.setOnClickListener(v -> {
            Intent i = new Intent(this, NoteEditorActivity.class);
            i.putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, entry.id);
            startActivity(i);
        });
        row.setOnLongClickListener(v -> {
            showNoteMenu(v, entry);
            return true;
        });
        ViewCompat.addAccessibilityAction(row, getString(R.string.home_item_actions), (v, args) -> {
            showNoteMenu(v, entry);
            return true;
        });
        return row;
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
        if (activeTab == TAB_DIALOGUES) {
            lastFilteredCount = dialogues.size();
        }

        listDialoguesContainer.removeAllViews();
        boolean searching = !queryDialogues.trim().isEmpty();
        if (dialogues.isEmpty()) {
            emptyDialogues.setVisibility(View.VISIBLE);
            if (searching) {
                emptyDialoguesTitle.setText(R.string.journal_empty_search_title);
                emptyDialoguesBody.setText(R.string.journal_empty_search_body);
                btnDialoguesSearchAll.setVisibility(View.VISIBLE);
            } else {
                emptyDialoguesTitle.setText(R.string.journal_empty_dialogues_title);
                emptyDialoguesBody.setText(R.string.journal_empty_dialogues_body);
                btnDialoguesSearchAll.setVisibility(View.GONE);
            }
        } else {
            emptyDialogues.setVisibility(View.GONE);
            float d = getResources().getDisplayMetrics().density;
            String lastBucket = "";
            LinearLayout groupCard = null;
            for (JournalEntry entry : dialogues) {
                String bucket = dateGroupHeader(entry.updatedAt);
                if (!bucket.equals(lastBucket)) {
                    boolean first = lastBucket.isEmpty();
                    lastBucket = bucket;
                    listDialoguesContainer.addView(makeDateGroupHeader(bucket, d, first));
                    groupCard = makeGroupCardContainer(d);
                    listDialoguesContainer.addView(groupCard);
                } else if (groupCard != null) {
                    groupCard.addView(makeInsetDivider(d));
                }
                if (groupCard != null) {
                    groupCard.addView(buildDialogueGroupRow(entry));
                }
            }
        }
        if (activeTab == TAB_DIALOGUES) syncRootHeader();
    }

    private View buildDialogueGroupRow(JournalEntry entry) {
        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int primary = getColor(R.color.md_primary);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(Math.round(16 * d), Math.round(14 * d), Math.round(16 * d), Math.round(14 * d));
        row.setMinimumHeight(Math.round(56 * d));
        row.setClickable(true);
        row.setFocusable(true);
        applySelectableForeground(row);

        List<DialogueTurn> turns = entry.parseTurns();
        List<String> langTags = JournalEntry.distinctLanguageTags(entry.langA, entry.langB, turns);
        boolean autoTitle = JournalEntry.isAutoDialogueTitle(entry.title, entry.langA, entry.langB);
        String displayTitle;
        if (autoTitle) {
            String nameA = getString(DialogueSettings.languageFor(entry.langA).ruNameRes);
            String nameB = getString(DialogueSettings.languageFor(entry.langB).ruNameRes);
            displayTitle = nameA + " \u21C4 " + nameB;
        } else {
            displayTitle = entry.title;
        }

        // Top line: Title + HH:mm
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        title.setText(displayTitle);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(2);
        top.addView(title);

        TextView timeView = new TextView(this);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.setMarginStart(Math.round(12 * d));
        timeView.setLayoutParams(tlp);
        timeView.setText(formatTimeOnly(entry.updatedAt));
        timeView.setTextColor(muted);
        timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        timeView.setFontFeatureSettings("tnum");
        top.addView(timeView);
        row.addView(top);

        // Second line: accented "RU ⇄ ZH" (+ "ещё N") + " · 5 реплик" (or just "2 реплики" for autoTitle)
        int turnCount = entry.turnCount > 0 ? entry.turnCount : turns.size();
        String turnsText = getResources().getQuantityString(R.plurals.dialogue_turns_count, turnCount, turnCount);
        SpannableStringBuilder sub = new SpannableStringBuilder();
        if (!autoTitle && !langTags.isEmpty()) {
            StringBuilder pair = new StringBuilder();
            int shown = Math.min(2, langTags.size());
            for (int i = 0; i < shown; i++) {
                if (i > 0) pair.append(" \u21C4 ");
                pair.append(DialogueSettings.shortCode(langTags.get(i)));
            }
            if (langTags.size() > 2) {
                pair.append(" · ").append(getString(R.string.dialogue_more_langs, langTags.size() - 2));
            }
            int start = sub.length();
            sub.append(pair);
            sub.setSpan(new ForegroundColorSpan(primary), start, sub.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sub.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), start, sub.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sub.append(" · ");
        }
        sub.append(turnsText);

        TextView subView = new TextView(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Math.round(5 * d);
        subView.setLayoutParams(slp);
        subView.setText(sub);
        subView.setTextColor(muted);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        row.addView(subView);

        row.setOnClickListener(v -> {
            Intent i = new Intent(this, DialogueDetailActivity.class);
            i.putExtra(DialogueDetailActivity.EXTRA_ENTRY_ID, entry.id);
            startActivity(i);
        });
        row.setOnLongClickListener(v -> {
            showDialogueMenu(v, entry);
            return true;
        });
        ViewCompat.addAccessibilityAction(row, getString(R.string.home_item_actions), (v, args) -> {
            showDialogueMenu(v, entry);
            return true;
        });
        return row;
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
                    showUndoDeleteSnackbar(entry.id, deletedMessageRes, timeoutMs);
                })
                .show();
    }

    private View activeSnackbarAnchor() {
        View candidate = null;
        if (activeTab == TAB_RECORDINGS) {
            candidate = findViewById(R.id.rec_bottom_actions);
        } else if (activeTab == TAB_NOTES) {
            candidate = findViewById(R.id.btn_tab_new_note);
        } else if (activeTab == TAB_DIALOGUES) {
            candidate = findViewById(R.id.btn_tab_new_dialogue);
        }
        if (candidate != null && candidate.getVisibility() == View.VISIBLE) {
            return candidate;
        }
        return findViewById(R.id.bottom_nav_bar);
    }

    private void showUndoDeleteSnackbar(long entryId, int deletedMessageRes, long timeoutMs) {
        Snackbar snackbar = Snackbar.make(homeRoot, deletedMessageRes,
                (int) Math.min(Integer.MAX_VALUE, Math.max(1500L, timeoutMs)));
        View anchor = activeSnackbarAnchor();
        if (anchor != null) {
            snackbar.setAnchorView(anchor);
        }
        snackbar.setAction(R.string.undo_delete_action, v -> {
            if (DeletionFinalizer.undoDelete(this, entryId)) {
                refreshAll();
                Snackbar restored = Snackbar.make(homeRoot, R.string.undo_restored, Snackbar.LENGTH_SHORT);
                View restoredAnchor = activeSnackbarAnchor();
                if (restoredAnchor != null) {
                    restored.setAnchorView(restoredAnchor);
                }
                restored.show();
            }
        });
        snackbar.show();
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
        if (view == null) return;
        view.setBackgroundResource(active ? R.drawable.bg_theme_segment_selected : 0);
        int onSurface = MaterialColors.getColor(view,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(view,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        view.setTextColor(active ? onSurface : muted);
        view.setTypeface(null, active ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        view.setSelected(active);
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
            updateRecordPrimaryButton(false, false);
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
        updateRecordPrimaryButton(true, paused);
    }

    private void updateRecordPrimaryButton(boolean active, boolean paused) {
        if (btnTabRecord == null) return;
        if (!active) {
            btnTabRecord.setText(R.string.home_tile_record);
            btnTabRecord.setIconResource(R.drawable.vf_contour_record);
            int bg = getColor(R.color.md_primary_container);
            int fg = getColor(R.color.md_on_primary_container);
            btnTabRecord.setBackgroundTintList(android.content.res.ColorStateList.valueOf(bg));
            btnTabRecord.setTextColor(fg);
            btnTabRecord.setIconTint(android.content.res.ColorStateList.valueOf(fg));
            return;
        }
        btnTabRecord.setText(R.string.home_return_to_recording);
        btnTabRecord.setIconResource(R.drawable.vf_contour_record);
        int bg = getColor(paused ? R.color.status_warn : R.color.wave_rec_start);
        int fg = paused ? 0xFF1B1204 : 0xFFFFFFFF;
        btnTabRecord.setBackgroundTintList(android.content.res.ColorStateList.valueOf(bg));
        btnTabRecord.setTextColor(fg);
        btnTabRecord.setIconTint(android.content.res.ColorStateList.valueOf(fg));
    }

    @Override
    public void onRecorderStateChanged(boolean active, boolean paused, long elapsedMs) {
        updateRecordingBanner(active, paused, elapsedMs);
        if (active != lastRecorderActiveState) {
            lastRecorderActiveState = active;
            if (active && playingEntryId > 0) {
                stopListPlayback();
            }
            refreshRecordingsTab();
        }
    }

    @Override public void onRecorderLevel(float normalizedLevel) {}
    @Override public void onRecorderMarksChanged(List<RecorderMark> marks) {}
    @Override public void onRecorderSaved(long entryId, boolean autoTranscribe) { refreshRecordingsTab(); }
    @Override
    public void onRecorderError(String message) {
        if (message != null && !message.isEmpty() && !isFinishing() && !isDestroyed() && homeRoot != null) {
            Snackbar.make(homeRoot, message, Snackbar.LENGTH_LONG).show();
        }
    }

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

    private TextView makeDateGroupHeader(String bucket, float d, boolean first) {
        int muted = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        TextView header = new TextView(this);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Math.round((first ? 4 : 14) * d);
        hlp.bottomMargin = Math.round(8 * d);
        hlp.setMarginStart(Math.round(4 * d));
        header.setLayoutParams(hlp);
        header.setText(bucket);
        header.setTextColor(muted);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        header.setTypeface(null, android.graphics.Typeface.BOLD);
        return header;
    }

    private LinearLayout makeGroupCardContainer(float d) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_group_card);
        card.setClipToOutline(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Math.round(6 * d);
        card.setLayoutParams(lp);
        return card;
    }

    private View makeInsetDivider(float d) {
        View div = new View(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(1 * d)));
        lp.setMarginStart(Math.round(16 * d));
        lp.setMarginEnd(Math.round(16 * d));
        div.setLayoutParams(lp);
        int color = MaterialColors.getColor(homeRoot,
                com.google.android.material.R.attr.colorOutlineVariant, 0xFFDADBD2);
        div.setBackgroundColor(color);
        return div;
    }

    private void applySelectableForeground(View view) {
        TypedValue ripple = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                && ripple.resourceId != 0) {
            view.setForeground(ContextCompat.getDrawable(this, ripple.resourceId));
        }
    }

    private LinearLayout makeCardLayout(float d) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_group_card);
        card.setClipToOutline(true);
        card.setPadding(Math.round(14 * d), Math.round(12 * d), Math.round(14 * d), Math.round(12 * d));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Math.round(12 * d);
        card.setLayoutParams(lp);
        card.setClickable(true);
        card.setFocusable(true);
        return card;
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
        int currentYear = now.get(Calendar.YEAR);
        if (currentYear == item.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == item.get(Calendar.DAY_OF_YEAR)) {
            return getString(R.string.journal_group_today);
        }
        now.add(Calendar.DAY_OF_YEAR, -1);
        if (now.get(Calendar.YEAR) == item.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == item.get(Calendar.DAY_OF_YEAR)) {
            return getString(R.string.journal_group_yesterday);
        }
        String pattern = item.get(Calendar.YEAR) == currentYear ? "d MMMM" : "d MMM yyyy";
        return new SimpleDateFormat(pattern, Locale.getDefault()).format(new Date(ts));
    }

    private String formatTimeOnly(long ts) {
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(ts));
    }

    private String versionLine() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && pi.versionName != null) {
                return getString(R.string.app_name) + " " + pi.versionName.replace("-debug", "");
            }
        } catch (Exception ignored) {
        }
        return getString(R.string.app_name) + " 0.40.1";
    }
}
