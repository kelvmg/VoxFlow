package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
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

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.content.ContextCompat;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.snackbar.Snackbar;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
    private HomeFeedRowBuilder rowBuilder;
    private HomeAudioImportCoordinator audioImportCoordinator;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-home-io");
        t.setDaemon(true);
        return t;
    });

    private static final String[] SEARCH_QUERY_KEYS = {STATE_Q_REC, STATE_Q_NOTES, STATE_Q_DLG};
    private static final String[] SEARCH_OPEN_KEYS = {
            STATE_SEARCH_OPEN_REC, STATE_SEARCH_OPEN_NOTES, STATE_SEARCH_OPEN_DLG
    };

    private static final long SEARCH_DEBOUNCE_MS = 150L;

    private int activeTab = TAB_RECORDINGS;
    private final HomeTabSearchState tabSearch = new HomeTabSearchState();
    private boolean suppressSearchWatcher = false;
    private long activeSpeakerProfileId = -1L;
    private String activeSpeakerName = "";
    private int lastFilteredCount = 0;
    private final int[] cachedTabTotalCount = new int[3];
    private final AtomicLong recordingsLoadGen = new AtomicLong(0L);
    private final AtomicLong notesLoadGen = new AtomicLong(0L);
    private final AtomicLong dialoguesLoadGen = new AtomicLong(0L);
    final AtomicInteger recordingsRefreshCountForTest = new AtomicInteger(0);
    final AtomicInteger notesRefreshCountForTest = new AtomicInteger(0);
    final AtomicInteger dialoguesRefreshCountForTest = new AtomicInteger(0);
    final AtomicInteger settingsRefreshCountForTest = new AtomicInteger(0);
    private final Runnable searchDebounceRunnable = this::refreshActiveTab;

    // Inline list audio preview player
    private HomeListAudioPlayer listAudioPlayer;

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
    private TextView recordingBannerReturn;
    private OnBackPressedCallback searchBackCallback;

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
        listAudioPlayer = new HomeListAudioPlayer(this, mainHandler, () -> {
            if (!isFinishing() && !isDestroyed()) {
                refreshRecordingsTab();
            }
        });

        bindViews();
        rowBuilder = new HomeFeedRowBuilder(this, homeRoot);
        audioImportCoordinator = new HomeAudioImportCoordinator(
                this, store, bgExecutor, mainHandler,
                new HomeAudioImportCoordinator.Host() {
                    @Override public boolean isAlive() { return !isFinishing() && !isDestroyed(); }
                    @Override public boolean hasSpeechModel() { return activeSpeechModelName() != null; }
                    @Override public void onImportCommitted(long entryId) {
                        refreshRecordingsTab();
                        openRecording(entryId);
                    }
                });
        wireListeners();

        searchBackCallback = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                if (isActiveTabSearchOpen()) {
                    closeActiveSearch();
                } else {
                    setEnabled(false);
                }
            }
        };
        getOnBackPressedDispatcher().addCallback(this, searchBackCallback);

        if (savedInstanceState != null) {
            activeTab = savedInstanceState.getInt(STATE_TAB, TAB_RECORDINGS);
            tabSearch.restoreFrom(savedInstanceState, SEARCH_QUERY_KEYS, SEARCH_OPEN_KEYS);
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
        tabSearch.saveTo(outState, SEARCH_QUERY_KEYS, SEARCH_OPEN_KEYS);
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
        refreshActiveChromeAndTab();
        DeletionFinalizer.PendingUndoNotice notice = DeletionFinalizer.consumePendingUndoNotice();
        if (notice != null) {
            showUndoDeleteSnackbar(notice.entryId, notice.messageRes, notice.remainingMs());
        }
    }

    @Override
    protected void onStop() {
        mainHandler.removeCallbacks(searchDebounceRunnable);
        stopListPlayback();
        RecorderService.removeListener(this);
        VoxFlowJobQueue.removeListener(this);
        getContentResolver().unregisterContentObserver(selectedKeyboardObserver);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(searchDebounceRunnable);
        stopListPlayback();
        bgExecutor.shutdownNow();
        super.onDestroy();
    }

    /**
     * Waits for queued background SQLite tab loads to finish posting to the main handler.
     * Intended only for instrumentation tests (must NOT be called on the UI thread).
     */
    void awaitPendingTabLoadForTest() {
        try {
            bgExecutor.submit(() -> {}).get(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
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

        View rootHeaderBar = findViewById(R.id.root_header_bar);
        View bottomNavBar = findViewById(R.id.bottom_nav_bar);
        ActivityChrome.enableEdgeToEdge(
                this,
                homeRoot,
                rootHeaderBar,
                new View[]{bottomNavBar},
                false);
        if (bottomNavBar != null) {
            ViewCompat.setAccessibilityDelegate(bottomNavBar, new AccessibilityDelegateCompat() {
                @Override
                public void onInitializeAccessibilityNodeInfo(@NonNull View host,
                                                              @NonNull AccessibilityNodeInfoCompat info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setCollectionInfo(AccessibilityNodeInfoCompat.CollectionInfoCompat.obtain(
                            1, 4, false));
                }
            });
        }
        recordingBannerDot = findViewById(R.id.dot_home_recording_banner);
        recordingBannerText = findViewById(R.id.txt_home_recording_banner);
        recordingBannerReturn = findViewById(R.id.txt_home_recording_return);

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
        applyCompactResponsiveAdjustments(getResources().getConfiguration());
    }

    @Override
    public void onConfigurationChanged(@NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyCompactResponsiveAdjustments(newConfig);
    }

    void applyCompactResponsiveAdjustments(android.content.res.Configuration cfg) {
        if (cfg == null) return;
        float d = getResources().getDisplayMetrics().density;
        boolean narrowOrLargeFont = cfg.screenWidthDp < 360 || cfg.fontScale >= 1.25f;

        LinearLayout recActions = findViewById(R.id.rec_bottom_actions);
        View btnRecord = findViewById(R.id.btn_tab_record);
        View btnImport = findViewById(R.id.btn_tab_import_audio);
        if (recActions != null && btnRecord != null && btnImport != null) {
            if (narrowOrLargeFont) {
                recActions.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                btnRecord.setLayoutParams(rlp);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                ilp.topMargin = Math.round(8 * d);
                ilp.setMarginStart(0);
                btnImport.setLayoutParams(ilp);
            } else {
                recActions.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f);
                btnRecord.setLayoutParams(rlp);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                ilp.topMargin = 0;
                ilp.setMarginStart(Math.round(10 * d));
                btnImport.setLayoutParams(ilp);
            }
        }

        LinearLayout themeRow = findViewById(R.id.row_theme);
        if (themeRow != null && segThemeSystem != null && segThemeLight != null && segThemeDark != null) {
            int minH = Math.round(48 * d);
            TextView[] segs = { segThemeSystem, segThemeLight, segThemeDark };
            if (narrowOrLargeFont) {
                int padH = Math.round(14 * d);
                int padV = Math.round(10 * d);
                int gap = Math.round(4 * d);
                themeRow.setOrientation(LinearLayout.VERTICAL);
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
            } else {
                int padH = Math.round(6 * d);
                int padV = Math.round(8 * d);
                themeRow.setOrientation(LinearLayout.HORIZONTAL);
                for (TextView seg : segs) {
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                    slp.topMargin = 0;
                    seg.setLayoutParams(slp);
                    seg.setMinimumHeight(minH);
                    seg.setGravity(Gravity.CENTER);
                    seg.setPadding(padH, padV, padH, padV);
                }
            }
        }

        int settingsBasePadDp = cfg.screenWidthDp < 360 ? 12 : 16;
        ActivityChrome.applyMaxContentWidth(pageSettings, cfg, settingsBasePadDp);
        int rowPad = Math.round(settingsBasePadDp * d);
        int[] settingsRows = {
                R.id.row_settings_quickstart, R.id.row_keyboard, R.id.row_model,
                R.id.row_recording, R.id.row_processing, R.id.row_ai_server,
                R.id.row_markdown_mirror, R.id.row_help, R.id.row_data_transfer
        };
        for (int id : settingsRows) {
            View row = findViewById(id);
            if (row != null) {
                row.setPadding(rowPad, row.getPaddingTop(), rowPad, row.getPaddingBottom());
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
        for (int i = 0; i < navTabs.length; i++) {
            final int tabIdx = i;
            ViewCompat.setAccessibilityDelegate(navTabs[i], new AccessibilityDelegateCompat() {
                @Override
                public void onInitializeAccessibilityNodeInfo(@NonNull View host,
                                                              @NonNull AccessibilityNodeInfoCompat info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setRoleDescription(getString(R.string.a11y_role_tab));
                    info.setSelected(tabIdx == activeTab);
                    info.setCollectionItemInfo(AccessibilityNodeInfoCompat.CollectionItemInfoCompat.obtain(
                            0, 1, tabIdx, 1, false, tabIdx == activeTab));
                }
            });
        }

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
                mainHandler.removeCallbacks(searchDebounceRunnable);
                if (q.isEmpty()) {
                    refreshActiveTab();
                } else {
                    mainHandler.postDelayed(searchDebounceRunnable, SEARCH_DEBOUNCE_MS);
                }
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
        return tabSearch.isOpen(activeTab);
    }

    private void setActiveTabSearchOpen(boolean open) {
        tabSearch.setOpen(activeTab, open);
    }

    private String getActiveTabQuery() {
        return tabSearch.getQuery(activeTab);
    }

    private void setActiveTabQuery(String q) {
        tabSearch.setQuery(activeTab, q);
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
        mainHandler.removeCallbacks(searchDebounceRunnable);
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
                tabItemCount = cachedTabTotalCount[TAB_RECORDINGS];
                break;
            case TAB_NOTES:
                titleRes = R.string.nav_notes;
                hintRes = R.string.journal_search_hint_notes;
                tabItemCount = cachedTabTotalCount[TAB_NOTES];
                break;
            case TAB_DIALOGUES:
                titleRes = R.string.nav_dialogues;
                hintRes = R.string.journal_search_hint_dialogues;
                tabItemCount = cachedTabTotalCount[TAB_DIALOGUES];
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
        if (searchBackCallback != null) {
            searchBackCallback.setEnabled(open);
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

    private void refreshActiveChromeAndTab() {
        updateRecordingBanner(RecorderService.isActive(), RecorderService.isPaused(), RecorderService.getElapsedMs());
        refreshQuickStartCards();
        refreshActiveTab();
    }

    private void refreshAll() {
        refreshActiveChromeAndTab();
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
        boolean hideForSearch = tabSearch.isOpen(TAB_RECORDINGS) || tabSearch.hasNonBlankQuery(TAB_RECORDINGS);
        cardRecQuickstart.setVisibility((allDone || hideForSearch) ? View.GONE : View.VISIBLE);
        txtRecQuickstartStep.setText(stepText);
        rowSettingsQuickstart.setVisibility(allDone ? View.GONE : View.VISIBLE);
        txtSettingsQuickstartStep.setText(stepText);
    }

    // --- Tab 0: Recordings ---

    private void refreshRecordingsTab() {
        recordingsRefreshCountForTest.incrementAndGet();
        final long gen = recordingsLoadGen.incrementAndGet();
        final String recQuery = tabSearch.getQuery(TAB_RECORDINGS);
        final long spkProfileId = activeSpeakerProfileId;
        final String spkName = activeSpeakerName;
        final boolean hasSpeakerFilter = spkProfileId > 0 || !spkName.isEmpty();

        recSpeakerFilterRow.setVisibility(hasSpeakerFilter ? View.VISIBLE : View.GONE);
        if (hasSpeakerFilter) {
            recSpeakerFilterChip.setText(getString(R.string.diar_filter_active, spkName));
        }
        refreshQuickStartCards();

        bgExecutor.execute(() -> {
            List<JournalEntry> all = store.list(JournalEntry.KIND_RECORDING, recQuery);
            List<JournalEntry> filtered = new ArrayList<>(all.size());
            for (JournalEntry e : all) {
                if (hasSpeakerFilter) {
                    List<SpeakerMatcher.RecordingSpeaker> spks =
                            SpeakerMatcher.decodeRecordingSpeakers(e.speakersJson);
                    if (!SpeakerMatcher.recordingHasSpeaker(spks, spkProfileId, spkName)) {
                        continue;
                    }
                }
                filtered.add(e);
            }
            int totalCount = recQuery.trim().isEmpty()
                    ? all.size()
                    : store.countByKind(JournalEntry.KIND_RECORDING);
            List<VoxFlowJobQueue.JobSnapshot> activeJobs = VoxFlowJobQueue.listActiveSnapshots();
            List<JournalStore.BackgroundJob> interrupted =
                    store.listJobsByStatus(JournalStore.BackgroundJob.STATUS_INTERRUPTED);
            java.util.Map<Long, JournalEntry> jobEntries = new java.util.HashMap<>();
            for (JournalEntry e : all) {
                jobEntries.put(e.id, e);
            }
            for (VoxFlowJobQueue.JobSnapshot snap : activeJobs) {
                if (!jobEntries.containsKey(snap.entryId)) {
                    JournalEntry e = store.getById(snap.entryId);
                    if (e != null) jobEntries.put(e.id, e);
                }
            }
            for (JournalStore.BackgroundJob job : interrupted) {
                if (!jobEntries.containsKey(job.entryId)) {
                    JournalEntry e = store.getById(job.entryId);
                    if (e != null) jobEntries.put(e.id, e);
                }
            }
            boolean hasProfilesOrDiar = DiarizationModels.isInstalled(this)
                    || !store.listSpeakerProfiles().isEmpty();

            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed() || gen != recordingsLoadGen.get()) return;
                cachedTabTotalCount[TAB_RECORDINGS] = totalCount;
                if (activeTab == TAB_RECORDINGS) {
                    lastFilteredCount = filtered.size();
                }

                renderActiveJobs(activeJobs, interrupted, jobEntries);

                listAudioPlayer.clearWaveView();
                listRecordingsContainer.removeAllViews();
                boolean searching = tabSearch.hasNonBlankQuery(TAB_RECORDINGS) || hasSpeakerFilter;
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
                        btnEmptyRecVoices.setVisibility(hasProfilesOrDiar ? View.VISIBLE : View.GONE);
                    }
                } else {
                    emptyRecordings.setVisibility(View.GONE);
                    String lastBucket = "";
                    for (JournalEntry entry : filtered) {
                        String bucket = rowBuilder.dateGroupHeader(entry.updatedAt);
                        if (!bucket.equals(lastBucket)) {
                            boolean first = lastBucket.isEmpty();
                            lastBucket = bucket;
                            listRecordingsContainer.addView(rowBuilder.makeDateGroupHeader(bucket, first));
                        }
                        listRecordingsContainer.addView(rowBuilder.buildRecordingRow(
                                entry,
                                recQuery,
                                listAudioPlayer,
                                new HomeFeedRowBuilder.RecordingRowCallbacks() {
                                    @Override public void onTogglePlayback(JournalEntry e) { toggleListAudioPlayback(e); }
                                    @Override public void onOpenRecording(long id) { openRecording(id); }
                                    @Override public void onShowMenu(View anchor, JournalEntry e) { showRecordingMenu(anchor, e); }
                                }));
                    }
                }
                if (activeTab == TAB_RECORDINGS) syncRootHeader();
            });
        });
    }

    private void renderActiveJobs(List<VoxFlowJobQueue.JobSnapshot> active,
                                  List<JournalStore.BackgroundJob> interrupted,
                                  java.util.Map<Long, JournalEntry> jobEntries) {
        rowBuilder.renderActiveJobs(recJobsContainer, jobEntries, active, interrupted,
                new HomeFeedRowBuilder.JobCallbacks() {
                    @Override public void onCancelJob(String jobId) {
                        VoxFlowJobQueue.cancelJob(HomeActivity.this, jobId);
                        refreshRecordingsTab();
                    }
                    @Override public void onOpenRecording(long entryId) { openRecording(entryId); }
                    @Override public void onRetryInterrupted(JournalEntry entry, String oldJobId) {
                        retryInterruptedTranscription(entry, oldJobId);
                    }
                });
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

    private void toggleListAudioPlayback(JournalEntry entry) {
        listAudioPlayer.toggle(entry.id, store.audioFileFor(entry));
    }

    private void stopListPlayback() {
        if (listAudioPlayer != null) {
            listAudioPlayer.stop();
        }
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
        if (audioImportCoordinator != null) {
            audioImportCoordinator.handleUri(uri);
        }
    }

    // --- Tab 1: Notes ---

    private void refreshNotesTab() {
        notesRefreshCountForTest.incrementAndGet();
        final long gen = notesLoadGen.incrementAndGet();
        final String query = tabSearch.getQuery(TAB_NOTES);

        bgExecutor.execute(() -> {
            List<JournalEntry> notes = store.list(JournalEntry.KIND_NOTE, query);
            int totalCount = query.trim().isEmpty()
                    ? notes.size()
                    : store.countByKind(JournalEntry.KIND_NOTE);
            List<JournalStore.NoteDraft> drafts = store.listUnsavedNewDrafts();

            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed() || gen != notesLoadGen.get()) return;
                cachedTabTotalCount[TAB_NOTES] = totalCount;
                if (activeTab == TAB_NOTES) {
                    lastFilteredCount = notes.size();
                }

                // Unsaved new-note drafts recovery banner
                notesDraftsContainer.removeAllViews();
                for (JournalStore.NoteDraft draft : drafts) {
                    if (draft.title.trim().isEmpty() && draft.body.trim().isEmpty()) continue;
                    notesDraftsContainer.addView(rowBuilder.buildDraftBannerCard(draft, () -> {
                        Intent i = new Intent(this, NoteEditorActivity.class);
                        i.putExtra(NoteEditorActivity.EXTRA_DRAFT_UUID, draft.draftUuid);
                        startActivity(i);
                    }));
                }

                listNotesContainer.removeAllViews();
                boolean searching = tabSearch.hasNonBlankQuery(TAB_NOTES);
                if (notes.isEmpty()) {
                    emptyNotes.setVisibility(View.VISIBLE);
                    emptyNotesTitle.setText(searching ? R.string.journal_empty_search_title : R.string.journal_empty_notes_title);
                    btnNotesSearchAll.setVisibility(searching ? View.VISIBLE : View.GONE);
                } else {
                    emptyNotes.setVisibility(View.GONE);
                    String lastBucket = "";
                    LinearLayout groupCard = null;
                    for (JournalEntry entry : notes) {
                        String bucket = rowBuilder.dateGroupHeader(entry.updatedAt);
                        if (!bucket.equals(lastBucket)) {
                            boolean first = lastBucket.isEmpty();
                            lastBucket = bucket;
                            listNotesContainer.addView(rowBuilder.makeDateGroupHeader(bucket, first));
                            groupCard = rowBuilder.makeGroupCardContainer();
                            listNotesContainer.addView(groupCard);
                        } else if (groupCard != null) {
                            groupCard.addView(rowBuilder.makeInsetDivider());
                        }
                        if (groupCard != null) {
                            groupCard.addView(rowBuilder.buildNoteGroupRow(entry, new HomeFeedRowBuilder.NoteRowCallbacks() {
                                @Override public void onOpenNote(long id) {
                                    Intent i = new Intent(HomeActivity.this, NoteEditorActivity.class);
                                    i.putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, id);
                                    startActivity(i);
                                }
                                @Override public void onShowMenu(View anchor, JournalEntry e) { showNoteMenu(anchor, e); }
                            }));
                        }
                    }
                }
                if (activeTab == TAB_NOTES) syncRootHeader();
            });
        });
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
        dialoguesRefreshCountForTest.incrementAndGet();
        final long gen = dialoguesLoadGen.incrementAndGet();
        final String query = tabSearch.getQuery(TAB_DIALOGUES);

        bgExecutor.execute(() -> {
            List<JournalEntry> dialogues = store.list(JournalEntry.KIND_DIALOGUE, query);
            int totalCount = query.trim().isEmpty()
                    ? dialogues.size()
                    : store.countByKind(JournalEntry.KIND_DIALOGUE);

            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed() || gen != dialoguesLoadGen.get()) return;
                cachedTabTotalCount[TAB_DIALOGUES] = totalCount;
                if (activeTab == TAB_DIALOGUES) {
                    lastFilteredCount = dialogues.size();
                }

                listDialoguesContainer.removeAllViews();
                boolean searching = tabSearch.hasNonBlankQuery(TAB_DIALOGUES);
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
                    String lastBucket = "";
                    LinearLayout groupCard = null;
                    for (JournalEntry entry : dialogues) {
                        String bucket = rowBuilder.dateGroupHeader(entry.updatedAt);
                        if (!bucket.equals(lastBucket)) {
                            boolean first = lastBucket.isEmpty();
                            lastBucket = bucket;
                            listDialoguesContainer.addView(rowBuilder.makeDateGroupHeader(bucket, first));
                            groupCard = rowBuilder.makeGroupCardContainer();
                            listDialoguesContainer.addView(groupCard);
                        } else if (groupCard != null) {
                            groupCard.addView(rowBuilder.makeInsetDivider());
                        }
                        if (groupCard != null) {
                            groupCard.addView(rowBuilder.buildDialogueGroupRow(entry, new HomeFeedRowBuilder.DialogueRowCallbacks() {
                                @Override public void onOpenDialogue(long id) {
                                    Intent i = new Intent(HomeActivity.this, DialogueDetailActivity.class);
                                    i.putExtra(DialogueDetailActivity.EXTRA_ENTRY_ID, id);
                                    startActivity(i);
                                }
                                @Override public void onShowMenu(View anchor, JournalEntry e) { showDialogueMenu(anchor, e); }
                            }));
                        }
                    }
                }
                if (activeTab == TAB_DIALOGUES) syncRootHeader();
            });
        });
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
                    if (listAudioPlayer.isPlayingEntry(entry.id)) stopListPlayback();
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
        settingsRefreshCountForTest.incrementAndGet();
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
        int textColor = getColor(paused ? R.color.ime_recovery_ink : R.color.md_on_error_container);
        recordingBannerText.setTextColor(textColor);
        if (recordingBannerReturn != null) {
            recordingBannerReturn.setTextColor(textColor);
        }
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
        int bg = getColor(paused ? R.color.rec_pause_cta_bg : R.color.rec_cta_bg);
        int fg = getColor(paused ? R.color.rec_pause_cta_fg : R.color.rec_cta_fg);
        btnTabRecord.setBackgroundTintList(android.content.res.ColorStateList.valueOf(bg));
        btnTabRecord.setTextColor(fg);
        btnTabRecord.setIconTint(android.content.res.ColorStateList.valueOf(fg));
    }

    @Override
    public void onRecorderStateChanged(boolean active, boolean paused, long elapsedMs) {
        updateRecordingBanner(active, paused, elapsedMs);
        if (active != lastRecorderActiveState) {
            lastRecorderActiveState = active;
            if (active && listAudioPlayer.isPlaying()) {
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
        MicPermissionHelper.requestMicOrOpenSettings(this, REQUEST_MIC);
    }

    private boolean hasMicPermission() {
        return MicPermissionHelper.hasMicPermission(this);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MIC) {
            refreshAll();
            if (!hasMicPermission()) {
                MicPermissionHelper.showDeniedSnackbar(this, homeRoot);
            }
        }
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
