package dev.voxflow.app;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.lifecycle.Lifecycle;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Two-way live conversational translator with local on-device ASR (either one
 * shared multilingual model or two independent models per speaker) and
 * OpenAI-compatible LLM translation.
 *
 * <p>Supports side-by-side chat feed, 180-degree Face-to-Face split mode, and
 * 1-tap fullscreen large-text display. Conversation turns stay strictly in
 * memory for the active session and are never persisted to disk.
 */
public class DialogueActivity extends AppCompatActivity
        implements DialogueModelsSheet.Listener,
                   DialogueTts.Listener,
                   DialogueFullscreenDialog.SpeakHost {
    public static final String EXTRA_ENTRY_ID = "entry_id";
    private static final String TAG = "VoxFlowDialogue";
    private static final int REQUEST_MIC = 52;
    private static final String STATE_TURNS = "dialogue_turns";
    private static final String STATE_NEXT_TURN_ID = "dialogue_next_turn_id";
    private static final String STATE_FACE_TO_FACE = "dialogue_face_to_face";
    private static final String STATE_SAVED_ENTRY_ID = "dialogue_saved_entry_id";
    private static final String STATE_LOADED_REV = "dialogue_loaded_rev";
    private static final String STATE_SAVED_TITLE = "dialogue_saved_title";
    private static final String STATE_SAVED_SNAPSHOT = "dialogue_saved_snapshot";

    static {
        try {
            System.loadLibrary("c++_shared");
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "Failed to load c++_shared", e);
        }
        System.loadLibrary("voxflow");
        NativeMemoryTrimmer.markNativeLoaded();
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final DialogueSession session = new DialogueSession();
    private final AudioFocusPauser audioFocusPauser = new AudioFocusPauser();
    private List<ModelCatalog.Entry> catalog = new ArrayList<>();
    private List<DialogueSettings.InstalledModel> installedModels = new ArrayList<>();

    private DialogueSettings.InstalledModel modelA;
    private DialogueSettings.InstalledModel modelB;
    private boolean faceToFace = false;
    private boolean isNight = false;

    // Views (Chat mode)
    private View chatRoot;
    private ImageView saveButton;
    private TextView modelsSummaryText;
    private View chipAutoSpeak;
    private ImageView iconAutoSpeak;
    private TextView txtAutoSpeak;
    private View warningCard;
    private TextView warningTitle;
    private TextView warningBody;
    private MaterialButton warningAction;
    private MaterialButton warningSecondary;
    private View offlineBanner;
    private View enableTranslationBtn;
    private ScrollView chatScroll;
    private LinearLayout turnsContainer;
    private View heroSpacer;
    private View latestStage;
    private TextView latestTranslated;
    private TextView latestOriginal;
    private View latestErrorRow;
    private TextView latestErrorText;
    private View latestRetryBtn;
    private ImageView latestSpeakBtn;
    private ImageView latestFullscreenBtn;
    private int latestTurnId = DialogueTts.TURN_NONE;
    private View emptyState;
    private TextView emptyTitle;
    private TextView emptyBody;
    private WaveformView chatWaveform;
    private TextView chatStatusPill;
    private View chatCancelBtn;
    private RecordPadView padSideA;
    private ImageView iconSideA;
    private TextView labelSideA;
    private TextView sublabelSideA;
    private RecordPadView padSideB;
    private ImageView iconSideB;
    private TextView labelSideB;
    private TextView sublabelSideB;

    // Views (180-degree Face-to-Face mode)
    private View splitRoot;
    private ScrollView splitScrollB;
    private ScrollView splitScrollA;
    private TextView splitTextBPrimary;
    private TextView splitTextBSecondary;
    private View splitBtnRetryB;
    private RecordPadView splitPadB;
    private ImageView splitIconB;
    private TextView splitLabelB;
    private TextView splitSublabelB;
    private ImageView splitBtnSpeakB;
    private WaveformView splitWaveform;
    private TextView splitStatusPill;
    private View splitCancelBtn;
    private View splitChipAutoSpeak;
    private ImageView splitIconAutoSpeak;
    private TextView splitTxtAutoSpeak;
    private TextView splitLangPairText;
    private TextView splitTextAPrimary;
    private TextView splitTextASecondary;
    private View splitBtnRetryA;
    private View splitWarningCard;
    private TextView splitWarningTitle;
    private TextView splitWarningBody;
    private TextView splitWarningAction;
    private TextView splitWarningSecondary;
    private View splitOfflineBanner;
    private View splitEnableTranslationBtn;
    private RecordPadView splitPadA;
    private ImageView splitIconA;
    private TextView splitLabelA;
    private TextView splitSublabelA;
    private ImageView splitBtnSpeakA;

    // Android system TTS & UI display anchors
    private DialogueTts tts;
    private int splitTurnBId = DialogueTts.TURN_NONE;
    private int splitTurnAId = DialogueTts.TURN_NONE;
    private int lastDisplayedSplitTurnAId = DialogueTts.TURN_NONE;
    private int lastDisplayedSplitTurnBId = DialogueTts.TURN_NONE;
    private long recordingStartedAt = 0L;
    private boolean pendingTtsReinit = false;

    DialogueSession session() {
        return session;
    }

    private final Runnable timerTick = new Runnable() {
        @Override
        public void run() {
            if (!session.isRecording()) return;
            updateVisualState();
            mainHandler.postDelayed(this, 500L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_dialogue);
        isNight = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;

        bindViews();
        try {
            catalog = ModelCatalog.load(this);
        } catch (Exception e) {
            Log.w(TAG, "Cannot load model catalog", e);
        }

        if (savedInstanceState != null) {
            ArrayList<Bundle> saved = savedInstanceState.getParcelableArrayList(STATE_TURNS);
            List<DialogueTurn> restoredTurns = DialogueTurn.unpackList(saved);
            faceToFace = savedInstanceState.getBoolean(STATE_FACE_TO_FACE, false);
            session.restoreState(
                    restoredTurns,
                    savedInstanceState.getInt(STATE_NEXT_TURN_ID, restoredTurns.size() + 1),
                    savedInstanceState.getLong(STATE_SAVED_ENTRY_ID, -1L),
                    savedInstanceState.getInt(STATE_LOADED_REV, 0),
                    savedInstanceState.getString(STATE_SAVED_TITLE, ""),
                    savedInstanceState.getString(STATE_SAVED_SNAPSHOT, ""),
                    savedInstanceState.getBoolean("offline_only", DialogueSettings.isOfflineOnly(this)),
                    savedInstanceState.getInt("net_ctx_start", 0),
                    savedInstanceState.getBoolean("session_auto_speak", false),
                    savedInstanceState.getString("consented_recipient", ""),
                    savedInstanceState.getLong("consented_revocation_epoch", -1L),
                    savedInstanceState.getBoolean("resumed_entry", false),
                    savedInstanceState.getString("session_lang_a", DialogueSettings.getLangA(this)),
                    savedInstanceState.getString("session_lang_b", DialogueSettings.getLangB(this)));
        } else {
            faceToFace = DialogueSettings.isFaceToFace(this);
            session.setOfflineOnly(DialogueSettings.isOfflineOnly(this));
            session.setSessionAutoSpeak(false);
            session.setLanguages(DialogueSettings.getLangA(this), DialogueSettings.getLangB(this));
            long resumeId = getIntent().getLongExtra(EXTRA_ENTRY_ID, -1L);
            if (resumeId > 0) {
                JournalEntry existing = JournalStore.get(this).getById(resumeId);
                if (existing != null && existing.isDialogue()) {
                    session.loadResumedEntry(existing);
                }
            }
        }

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                handleExitRequest();
            }
        });

        tts = new DialogueTts(this, this);
        initNative(this);
        reloadPreferencesAndModels(false);
        applyModeVisibility();
        renderTurns();
        updateVisualState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingTtsReinit && tts != null) {
            pendingTtsReinit = false;
            tts.reinitialize();
        }
        reloadPreferencesAndModels(false);
        updateVisualState();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (tts != null) tts.stop();
        if (session.isRecording()) {
            cancelActiveSession();
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putParcelableArrayList(STATE_TURNS, DialogueTurn.packList(session.getTurns()));
        outState.putInt(STATE_NEXT_TURN_ID, session.getNextTurnId());
        outState.putBoolean(STATE_FACE_TO_FACE, faceToFace);
        outState.putLong(STATE_SAVED_ENTRY_ID, session.getSavedEntryId());
        outState.putInt(STATE_LOADED_REV, session.getLoadedEntryRevision());
        outState.putString(STATE_SAVED_TITLE, session.getSavedTitle());
        outState.putString(STATE_SAVED_SNAPSHOT, session.getLastSavedSnapshot());
        outState.putBoolean("offline_only", session.isOfflineOnly());
        outState.putInt("net_ctx_start", session.getNetworkContextStartTurnId());
        outState.putBoolean("session_auto_speak", session.isSessionAutoSpeak());
        outState.putString("consented_recipient", session.getConsentedRecipientKey());
        outState.putLong("consented_revocation_epoch", session.getConsentedRevocationEpoch());
        outState.putBoolean("resumed_entry", session.isResumedFromSavedEntry());
        outState.putString("session_lang_a", session.getLangA());
        outState.putString("session_lang_b", session.getLangB());
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (tts != null) {
            tts.shutdown();
            tts = null;
        }
        session.destroy();
        cancelRecording();
        cleanupNative(this);
        releaseAudioFocus();
        super.onDestroy();
    }

    private void bindViews() {
        chatRoot = findViewById(R.id.dialogue_chat_root);
        saveButton = findViewById(R.id.btn_dialogue_save);
        modelsSummaryText = findViewById(R.id.txt_dialogue_models);
        chipAutoSpeak = findViewById(R.id.chip_dialogue_auto_speak);
        iconAutoSpeak = findViewById(R.id.icon_dialogue_auto_speak);
        txtAutoSpeak = findViewById(R.id.txt_dialogue_auto_speak);
        warningCard = findViewById(R.id.dialogue_warning_card);
        warningTitle = findViewById(R.id.txt_warning_title);
        warningBody = findViewById(R.id.txt_warning_body);
        warningAction = findViewById(R.id.btn_warning_action);
        warningSecondary = findViewById(R.id.btn_warning_secondary);
        offlineBanner = findViewById(R.id.dialogue_offline_banner);
        enableTranslationBtn = findViewById(R.id.btn_dialogue_enable_translation);
        chatScroll = findViewById(R.id.dialogue_scroll);
        turnsContainer = findViewById(R.id.dialogue_turns_container);
        heroSpacer = findViewById(R.id.dialogue_hero_spacer);
        latestStage = findViewById(R.id.dialogue_latest_stage);
        if (latestStage != null) {
            latestTranslated = latestStage.findViewById(R.id.turn_translated);
            latestOriginal = latestStage.findViewById(R.id.txt_latest_original);
            latestErrorRow = latestStage.findViewById(R.id.row_latest_error);
            latestErrorText = latestStage.findViewById(R.id.txt_latest_error);
            latestRetryBtn = latestStage.findViewById(R.id.btn_latest_retry);
            latestSpeakBtn = latestStage.findViewById(R.id.btn_latest_speak);
            latestFullscreenBtn = latestStage.findViewById(R.id.btn_latest_fullscreen);
        }
        emptyState = findViewById(R.id.dialogue_empty_state);
        emptyTitle = findViewById(R.id.txt_dialogue_empty_title);
        emptyBody = findViewById(R.id.txt_dialogue_empty_body);
        chatWaveform = findViewById(R.id.dialogue_waveform);
        chatStatusPill = findViewById(R.id.dialogue_status_pill);
        chatCancelBtn = findViewById(R.id.btn_dialogue_cancel);
        padSideA = findViewById(R.id.pad_side_a);
        iconSideA = findViewById(R.id.icon_side_a);
        labelSideA = findViewById(R.id.label_side_a);
        sublabelSideA = findViewById(R.id.sublabel_side_a);
        padSideB = findViewById(R.id.pad_side_b);
        iconSideB = findViewById(R.id.icon_side_b);
        labelSideB = findViewById(R.id.label_side_b);
        sublabelSideB = findViewById(R.id.sublabel_side_b);
        padSideB.setSecondaryIdleStyle(true);

        splitRoot = findViewById(R.id.dialogue_split_root);
        splitScrollB = findViewById(R.id.split_scroll_b);
        splitScrollA = findViewById(R.id.split_scroll_a);
        splitTextBPrimary = findViewById(R.id.split_text_b_primary);
        splitTextBSecondary = findViewById(R.id.split_text_b_secondary);
        splitBtnRetryB = findViewById(R.id.split_btn_retry_b);
        splitPadB = findViewById(R.id.split_pad_b);
        splitIconB = findViewById(R.id.split_icon_b);
        splitLabelB = findViewById(R.id.split_label_b);
        splitSublabelB = findViewById(R.id.split_sublabel_b);
        splitBtnSpeakB = findViewById(R.id.split_btn_speak_b);
        splitPadB.setSecondaryIdleStyle(true);
        splitWaveform = findViewById(R.id.split_waveform);
        splitStatusPill = findViewById(R.id.split_status_pill);
        splitCancelBtn = findViewById(R.id.split_btn_cancel);
        splitChipAutoSpeak = findViewById(R.id.split_chip_auto_speak);
        splitIconAutoSpeak = findViewById(R.id.split_icon_auto_speak);
        splitTxtAutoSpeak = findViewById(R.id.split_txt_auto_speak);
        splitLangPairText = findViewById(R.id.txt_split_lang_pair);
        if (splitLangPairText != null) {
            splitLangPairText.setOnClickListener(v -> {
                if (session.isRecording() || session.isAwaitingTranscript()) return;
                Haptics.keyTap(v);
                String oldA = DialogueSettings.getLangA(this);
                String oldB = DialogueSettings.getLangB(this);
                DialogueSettings.setLangA(this, oldB);
                DialogueSettings.setLangB(this, oldA);
                reloadPreferencesAndModels(true);
                updateVisualState();
            });
        }
        splitTextAPrimary = findViewById(R.id.split_text_a_primary);
        splitTextASecondary = findViewById(R.id.split_text_a_secondary);
        splitBtnRetryA = findViewById(R.id.split_btn_retry_a);
        splitWarningCard = findViewById(R.id.split_warning_card);
        splitWarningTitle = findViewById(R.id.split_warning_title);
        splitWarningBody = findViewById(R.id.split_warning_body);
        splitWarningAction = findViewById(R.id.split_warning_action);
        splitWarningSecondary = findViewById(R.id.split_warning_secondary);
        splitOfflineBanner = findViewById(R.id.split_offline_banner);
        splitEnableTranslationBtn = findViewById(R.id.btn_split_enable_translation);
        splitPadA = findViewById(R.id.split_pad_a);
        splitIconA = findViewById(R.id.split_icon_a);
        splitLabelA = findViewById(R.id.split_label_a);
        splitSublabelA = findViewById(R.id.split_sublabel_a);
        splitBtnSpeakA = findViewById(R.id.split_btn_speak_a);

        findViewById(R.id.btn_back).setOnClickListener(v -> handleExitRequest());
        findViewById(R.id.btn_face_to_face).setOnClickListener(v -> toggleFaceToFace());
        findViewById(R.id.btn_exit_split).setOnClickListener(v -> toggleFaceToFace());
        findViewById(R.id.btn_dialogue_models).setOnClickListener(v -> openModelsSheet());
        chipAutoSpeak.setOnClickListener(this::toggleAutoSpeakMode);
        splitChipAutoSpeak.setOnClickListener(this::toggleAutoSpeakMode);
        saveButton.setOnClickListener(v -> saveDialogueToJournal());
        findViewById(R.id.btn_dialogue_more).setOnClickListener(this::showDialogueOverflowMenu);
        if (warningSecondary != null) {
            warningSecondary.setOnClickListener(v -> enableOfflineOnlyMode());
        }
        if (splitWarningSecondary != null) {
            splitWarningSecondary.setOnClickListener(v -> enableOfflineOnlyMode());
        }
        if (enableTranslationBtn != null) {
            enableTranslationBtn.setOnClickListener(v -> requestEnableTranslation());
        }
        if (splitEnableTranslationBtn != null) {
            splitEnableTranslationBtn.setOnClickListener(v -> requestEnableTranslation());
        }
        chatCancelBtn.setOnClickListener(v -> cancelActiveSession());
        splitCancelBtn.setOnClickListener(v -> cancelActiveSession());

        padSideA.setOnClickListener(v -> onSpeakerPadTapped(true));
        padSideB.setOnClickListener(v -> onSpeakerPadTapped(false));
        splitPadA.setOnClickListener(v -> onSpeakerPadTapped(true));
        splitPadB.setOnClickListener(v -> onSpeakerPadTapped(false));

        findViewById(R.id.split_card_a).setOnClickListener(v -> openLatestTurnFullscreen(false));
        findViewById(R.id.split_card_b).setOnClickListener(v -> openLatestTurnFullscreen(true));
    }

    private void reloadPreferencesAndModels() {
        reloadPreferencesAndModels(true);
    }

    private void reloadPreferencesAndModels(boolean fromModelSheet) {
        if (fromModelSheet || !session.isResumedFromSavedEntry()
                || session.getLangA().isEmpty() || session.getLangB().isEmpty()) {
            boolean pairChanged = session.applyLanguagePair(
                    DialogueSettings.getLangA(this), DialogueSettings.getLangB(this));
            if (pairChanged && tts != null) {
                tts.stop();
            }
        }
        AiExecutionGateway gateway = AiExecutionGateway.forApp(this);
        if (session.reconcileRecipient(gateway.currentRecipientKey(), gateway.currentGlobalRevocationEpoch())) {
            renderTurns();
            if (tts != null) tts.stop();
        }
        String langA = session.getLangA();
        String langB = session.getLangB();
        installedModels = DialogueSettings.listInstalledModels(this, catalog);
        modelA = DialogueSettings.resolveModel(
                installedModels, langA, DialogueSettings.getPreferredModelA(this));
        modelB = DialogueSettings.resolveModel(
                installedModels, langB, DialogueSettings.getPreferredModelB(this));

        String pair = DialogueSettings.shortCode(langA) + " \u21C4 " + DialogueSettings.shortCode(langB);
        String summary = DialogueSettings.pairSummary(modelA, modelB);
        modelsSummaryText.setText(summary.isEmpty() ? pair : pair + " · " + summary);
        if (splitLangPairText != null) {
            splitLangPairText.setText(pair);
        }
        updateAutoSpeakChips();
        updateWarningBanner();
        updateSplitTexts();
    }

    private void toggleAutoSpeakMode(View anchor) {
        boolean auto = session.toggleAutoSpeak();
        Haptics.keyTap(anchor);
        if (!auto && tts != null) {
            tts.stop();
        }
        updateAutoSpeakChips();
    }

    private void updateAutoSpeakChips() {
        boolean auto = session.isSessionAutoSpeak();
        styleAutoSpeakChip(chipAutoSpeak, iconAutoSpeak, txtAutoSpeak, auto,
                R.string.dialogue_speak_mode_auto, R.string.dialogue_speak_mode_manual);
        styleAutoSpeakChip(splitChipAutoSpeak, splitIconAutoSpeak, splitTxtAutoSpeak, auto,
                R.string.dialogue_auto_speak_short, R.string.dialogue_auto_speak_short);
    }

    private void styleAutoSpeakChip(View chip, ImageView icon, TextView label,
                                    boolean auto, int autoRes, int manualRes) {
        if (chip == null || icon == null || label == null) return;
        chip.setSelected(auto);
        if (auto) {
            chip.setBackgroundResource(R.drawable.bg_pill_lime);
            int ink = getColor(R.color.md_on_primary_container);
            icon.setImageResource(R.drawable.ic_volume_up);
            icon.setImageTintList(ColorStateList.valueOf(ink));
            label.setText(autoRes);
            label.setTextColor(ink);
        } else {
            chip.setBackgroundResource(R.drawable.bg_filter_chip);
            int ink = MaterialColors.getColor(chip,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
            icon.setImageResource(R.drawable.ic_volume_off);
            icon.setImageTintList(ColorStateList.valueOf(ink));
            label.setText(manualRes);
            label.setTextColor(ink);
        }
    }

    private void enableOfflineOnlyMode() {
        session.setOfflineOnly(true);
        DialogueSettings.setOfflineOnly(this, true);
        updateWarningBanner();
        renderTurns();
        updateVisualState();
    }

    private void requestEnableTranslation() {
        if (!PostProcessingSettings.isConfigured(this)) {
            startActivity(new Intent(this, ConnectionActivity.class));
            return;
        }
        session.enableTranslationMode();
        DialogueSettings.setOfflineOnly(this, false);
        updateWarningBanner();
        renderTurns();
        updateVisualState();
    }

    private boolean isWarningBlockingReady() {
        return warningCard != null && warningCard.getVisibility() == View.VISIBLE;
    }

    private void syncSplitWarningState(boolean showCard, CharSequence title, CharSequence body,
                                       CharSequence actionLabel, View.OnClickListener actionListener,
                                       boolean showSecondary, boolean showOffline) {
        if (splitWarningCard != null) {
            splitWarningCard.setVisibility(showCard ? View.VISIBLE : View.GONE);
            if (showCard) {
                if (splitWarningTitle != null) splitWarningTitle.setText(title);
                if (splitWarningBody != null) splitWarningBody.setText(body);
                if (splitWarningAction != null) {
                    splitWarningAction.setText(actionLabel);
                    splitWarningAction.setOnClickListener(actionListener);
                }
                if (splitWarningSecondary != null) {
                    splitWarningSecondary.setVisibility(showSecondary ? View.VISIBLE : View.GONE);
                }
            }
        }
        if (splitOfflineBanner != null) {
            splitOfflineBanner.setVisibility(showOffline ? View.VISIBLE : View.GONE);
        }
        updateSplitTexts();
    }

    private void updateWarningBanner() {
        if (warningSecondary != null) warningSecondary.setVisibility(View.GONE);
        if (offlineBanner != null) offlineBanner.setVisibility(View.GONE);
        if (installedModels.isEmpty()) {
            CharSequence title = getString(R.string.dialogue_no_model_title);
            CharSequence body = getString(R.string.dialogue_no_model_body);
            CharSequence action = getString(R.string.dialogue_open_models);
            View.OnClickListener onClick = v -> startActivity(new Intent(this, ModelsActivity.class));
            warningCard.setVisibility(View.VISIBLE);
            warningTitle.setText(title);
            warningBody.setText(body);
            warningAction.setText(action);
            warningAction.setOnClickListener(onClick);
            updateEmptyStateView();
            syncSplitWarningState(true, title, body, action, onClick, false, false);
            return;
        }
        if (modelA == null || modelB == null) {
            String missingLang = modelA == null ? session.getLangA() : session.getLangB();
            CharSequence title = getString(R.string.dialogue_missing_lang_banner_title,
                    DialogueSettings.buttonLabel(this, missingLang));
            CharSequence body = getString(R.string.dialogue_missing_lang_banner_body);
            CharSequence action = getString(R.string.dialogue_open_models);
            View.OnClickListener onClick = v -> openModelsCatalogForLanguage(missingLang);
            warningCard.setVisibility(View.VISIBLE);
            warningTitle.setText(title);
            warningBody.setText(body);
            warningAction.setText(action);
            warningAction.setOnClickListener(onClick);
            updateEmptyStateView();
            syncSplitWarningState(true, title, body, action, onClick, false, false);
            return;
        }
        if (!hasMicPermission()) {
            CharSequence title = getString(R.string.recording_mic_missing_title);
            CharSequence body = getString(R.string.dialogue_no_mic_banner);
            CharSequence action = getString(R.string.recording_mic_allow);
            View.OnClickListener onClick = v -> requestMicPermission();
            warningCard.setVisibility(View.VISIBLE);
            warningTitle.setText(title);
            warningBody.setText(body);
            warningAction.setText(action);
            warningAction.setOnClickListener(onClick);
            updateEmptyStateView();
            syncSplitWarningState(true, title, body, action, onClick, false, false);
            return;
        }
        if (session.isOfflineOnly()) {
            warningCard.setVisibility(View.GONE);
            if (offlineBanner != null) offlineBanner.setVisibility(View.VISIBLE);
            updateEmptyStateView();
            syncSplitWarningState(false, "", "", "", null, false, true);
            return;
        }
        if (!PostProcessingSettings.isConfigured(this)) {
            CharSequence title = getString(R.string.dialogue_no_server_title);
            CharSequence body = getString(R.string.dialogue_no_server_body);
            CharSequence action = getString(R.string.dialogue_open_connection);
            View.OnClickListener onClick = v -> startActivity(new Intent(this, ConnectionActivity.class));
            warningCard.setVisibility(View.VISIBLE);
            warningTitle.setText(title);
            warningBody.setText(body);
            warningAction.setText(action);
            warningAction.setOnClickListener(onClick);
            if (warningSecondary != null) warningSecondary.setVisibility(View.VISIBLE);
            updateEmptyStateView();
            syncSplitWarningState(true, title, body, action, onClick, true, false);
            return;
        }
        warningCard.setVisibility(View.GONE);
        updateEmptyStateView();
        syncSplitWarningState(false, "", "", "", null, false, false);
    }

    private void updateEmptyStateView() {
        if (emptyState == null) return;
        boolean showEmpty = session.isEmpty() && !isWarningBlockingReady();
        emptyState.setVisibility(showEmpty ? View.VISIBLE : View.GONE);
        if (showEmpty && emptyTitle != null && emptyBody != null) {
            emptyTitle.setText(session.isOfflineOnly()
                    ? R.string.dialogue_offline_empty_title : R.string.dialogue_empty_title);
            emptyBody.setText(session.isOfflineOnly()
                    ? R.string.dialogue_offline_empty_body : R.string.dialogue_empty_body);
        }
    }

    @Override
    public void onDialogueModelsChanged() {
        reloadPreferencesAndModels(true);
        updateVisualState();
    }

    private void toggleFaceToFace() {
        faceToFace = !faceToFace;
        DialogueSettings.setFaceToFace(this, faceToFace);
        applyModeVisibility();
        updateVisualState();
    }

    private void applyModeVisibility() {
        chatRoot.setVisibility(faceToFace ? View.GONE : View.VISIBLE);
        splitRoot.setVisibility(faceToFace ? View.VISIBLE : View.GONE);
    }

    private void openModelsSheet() {
        if (session.isRecording() || session.isAwaitingTranscript()) return;
        if (getSupportFragmentManager().findFragmentByTag(DialogueModelsSheet.TAG) == null) {
            new DialogueModelsSheet().show(getSupportFragmentManager(), DialogueModelsSheet.TAG);
        }
    }

    private boolean hasUnsavedChanges() {
        return session.hasUnsavedChanges();
    }

    private void handleExitRequest() {
        if (!hasUnsavedChanges()) {
            finish();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialogue_unsaved_title)
                .setMessage(R.string.dialogue_unsaved_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setNeutralButton(R.string.dialogue_unsaved_discard, (d, w) -> {
                    cancelActiveSession();
                    finish();
                })
                .setPositiveButton(R.string.dialogue_unsaved_save, (d, w) -> {
                    if (saveDialogueInternal(false)) {
                        finish();
                    }
                })
                .show();
    }

    private void saveDialogueToJournal() {
        saveDialogueInternal(false);
    }

    private boolean saveDialogueInternal(boolean forceNewCopy) {
        if (session.isEmpty()) {
            Snackbar.make(chatRoot, R.string.dialogue_save_empty, Snackbar.LENGTH_SHORT).show();
            return false;
        }
        long currentSavedId = session.getSavedEntryId();
        int currentRev = session.getLoadedEntryRevision();
        String langA = session.getLangA();
        String langB = session.getLangB();
        boolean updating = currentSavedId > 0 && !forceNewCopy;
        String title = session.getSavedTitle().isEmpty()
                ? getString(R.string.dialogue_default_title,
                        DialogueSettings.shortCode(langA), DialogueSettings.shortCode(langB))
                : session.getSavedTitle();
        JournalStore store = JournalStore.get(this);
        JournalStore.SaveDialogueResult res = (updating && currentRev > 0)
                ? store.saveDialogueIfRevisionMatches(currentSavedId, currentRev, title, langA, langB, session.getTurns())
                : store.saveDialogueChecked(currentSavedId, title, langA, langB, session.getTurns(), forceNewCopy);
        if (res.status == JournalStore.SaveDialogueStatus.REVISION_CONFLICT) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.dialogue_revision_conflict_title)
                    .setMessage(R.string.dialogue_revision_conflict_save_body)
                    .setNegativeButton(R.string.variant_cancel, null)
                    .setPositiveButton(R.string.dialogue_save_as_new, (d, w) ->
                            saveDialogueInternal(true))
                    .show();
            return false;
        }
        if (res.status == JournalStore.SaveDialogueStatus.MISSING_ORIGINAL) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.dialogue_missing_original_title)
                    .setMessage(R.string.dialogue_missing_original_body)
                    .setNegativeButton(R.string.variant_cancel, null)
                    .setPositiveButton(R.string.dialogue_save_as_new, (d, w) ->
                            saveDialogueInternal(true))
                    .show();
            return false;
        }
        if (!res.isOk()) {
            Snackbar.make(chatRoot, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
            return false;
        }
        JournalEntry fresh = store.getById(res.entryId);
        int nextRev = fresh == null ? Math.max(1, currentRev + 1) : fresh.revision;
        session.markSaved(res.entryId, nextRev, title);
        Haptics.keyTap(saveButton);
        updateSaveButton();

        long openId = res.entryId;
        Snackbar.make(chatRoot,
                        updating ? R.string.dialogue_updated_toast : R.string.dialogue_saved_toast,
                        Snackbar.LENGTH_LONG)
                .setAction(R.string.dialogue_save_open, v -> {
                    Intent intent = new Intent(this, DialogueDetailActivity.class);
                    intent.putExtra(DialogueDetailActivity.EXTRA_ENTRY_ID, openId);
                    startActivity(intent);
                })
                .show();
        return true;
    }

    private void updateSaveButton() {
        if (saveButton == null) return;
        if (session.isEmpty()) {
            saveButton.setImageResource(R.drawable.ic_bookmark);
            saveButton.setAlpha(0.38f);
            int muted = MaterialColors.getColor(saveButton,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
            saveButton.setImageTintList(ColorStateList.valueOf(muted));
            return;
        }
        saveButton.setAlpha(1f);
        if (session.isSavedUpToDate()) {
            saveButton.setImageResource(R.drawable.ic_bookmark_filled);
            saveButton.setImageTintList(ColorStateList.valueOf(getColor(R.color.md_primary)));
        } else {
            saveButton.setImageResource(R.drawable.ic_bookmark);
            int ink = MaterialColors.getColor(saveButton,
                    com.google.android.material.R.attr.colorOnSurface, 0xFFF3F5F8);
            saveButton.setImageTintList(ColorStateList.valueOf(ink));
        }
    }

    private void clearDialogue() {
        if (!hasUnsavedChanges()) {
            performClearDialogue();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialogue_unsaved_title)
                .setMessage(R.string.dialogue_unsaved_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setNeutralButton(R.string.dialogue_unsaved_discard, (d, w) -> performClearDialogue())
                .setPositiveButton(R.string.dialogue_unsaved_save, (d, w) -> {
                    if (saveDialogueInternal(false)) {
                        performClearDialogue();
                    }
                })
                .show();
    }

    private void performClearDialogue() {
        if (tts != null) tts.stop();
        session.clearAll();
        mainHandler.removeCallbacks(timerTick);
        cancelRecording();
        releaseAudioFocus();
        chatWaveform.reset();
        splitWaveform.reset();
        updateAutoSpeakChips();
        renderTurns();
        updateSplitTexts();
        updateVisualState();
    }

    private void onSpeakerPadTapped(boolean sideA) {
        if (session.isRecording()) {
            stopActiveRecording();
            return;
        }
        if (session.isAwaitingTranscript() || session.isTranslating()) {
            return;
        }
        if (!hasMicPermission()) {
            requestMicPermission();
            return;
        }
        DialogueSettings.InstalledModel targetModel = sideA ? modelA : modelB;
        if (targetModel == null) {
            openModelsCatalogForLanguage(sideA ? session.getLangA() : session.getLangB());
            return;
        }
        startSpeakerRecording(sideA, targetModel);
    }

    private void openModelsCatalogForLanguage(String langTag) {
        Intent intent = new Intent(this, ModelsActivity.class);
        intent.putExtra(ModelsActivity.EXTRA_FILTER, DialogueSettings.catalogFilterForLanguage(langTag));
        startActivity(intent);
    }

    private void startSpeakerRecording(boolean sideA, DialogueSettings.InstalledModel model) {
        MicrophoneArbiter.Conflict conflict =
                MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.DIALOGUE_MIC);
        if (conflict != MicrophoneArbiter.Conflict.NONE
                || !MicrophoneArbiter.tryAcquireMic(MicrophoneArbiter.Owner.DIALOGUE_MIC)) {
            String msg = MicrophoneArbiter.conflictMessage(this,
                    conflict == MicrophoneArbiter.Conflict.NONE
                            ? MicrophoneArbiter.Conflict.OTHER_BUSY : conflict);
            if (msg != null) {
                Snackbar.make(faceToFace ? splitRoot : chatRoot, msg, Snackbar.LENGTH_LONG).show();
            }
            return;
        }
        if (tts != null) tts.stop();
        int captureId = session.beginRecording(sideA, model.streaming);
        if (captureId < 0) {
            MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.DIALOGUE_MIC);
            return;
        }
        recordingStartedAt = SystemClock.elapsedRealtime();

        requestAudioFocus();
        Haptics.recordStart(padSideA);

        String sourceLang = sideA ? session.getLangA() : session.getLangB();
        if (model.streaming) {
            File dir = StreamingSettings.modelDirectory(this);
            String runtime = StreamingSettings.runtimePath(this);
            if (dir == null || runtime == null) {
                session.abortRecordingStart();
                releaseAudioFocus();
                Snackbar.make(chatRoot, R.string.home_model_missing, Snackbar.LENGTH_SHORT).show();
                updateVisualState();
                return;
            }
            startStreamingRecording(captureId, dir.getAbsolutePath(), runtime);
        } else {
            startOfflineRecording(captureId, model.fileName, sourceLang);
        }

        mainHandler.removeCallbacks(timerTick);
        mainHandler.postDelayed(timerTick, 500L);
        updateVisualState();
    }

    private void stopActiveRecording() {
        if (!session.stopActiveRecording()) return;
        mainHandler.removeCallbacks(timerTick);
        Haptics.recordStop(padSideA);
        stopRecording();
        updateVisualState();
    }

    private boolean isOperationActive() {
        return session.isOperationActive();
    }

    void cancelActiveSession() {
        if (tts != null) tts.stop();
        boolean turnsChanged = session.cancelActiveSession();
        if (turnsChanged) {
            renderTurns();
            updateSplitTexts();
        }
        mainHandler.removeCallbacks(timerTick);
        cancelRecording();
        releaseAudioFocus();
        chatWaveform.reset();
        splitWaveform.reset();
        updateVisualState();
    }

    // --- Native callbacks (kept by proguard-rules.pro) ----------------------

    public void onStatusUpdate(String status) {
        mainHandler.post(() -> {
            session.setLastNativeStatus(status);
            updateVisualState();
        });
    }

    public void onCaptureStatus(int captureId, int statusCode, String detail) {
        mainHandler.post(() -> {
            DialogueSession.CaptureStatusOutcome outcome = session.onCaptureStatus(captureId, statusCode);
            if (outcome.action == DialogueSession.CaptureStatusAction.IGNORED) return;
            if (outcome.action == DialogueSession.CaptureStatusAction.AUTO_STOP_OFFLINE) {
                stopActiveRecording();
                return;
            }
            if (outcome.action == DialogueSession.CaptureStatusAction.ERROR_NO_AUDIO
                    || outcome.action == DialogueSession.CaptureStatusAction.ERROR_RECOGNIZE_FAILED) {
                mainHandler.removeCallbacks(timerTick);
                if (outcome.wasRecording) {
                    cancelRecording();
                }
                releaseAudioFocus();
                int msgRes = outcome.action == DialogueSession.CaptureStatusAction.ERROR_NO_AUDIO
                        ? R.string.voice_no_speech : R.string.ime_recognize_failed;
                Snackbar.make(faceToFace ? splitRoot : chatRoot, msgRes, Snackbar.LENGTH_SHORT).show();
            }
            updateVisualState();
        });
    }

    public void onAudioLevel(float level) {
        mainHandler.post(() -> {
            if (!session.isRecording()) return;
            chatWaveform.setLevel(level);
            splitWaveform.setLevel(level);
        });
    }

    public void onStreamingResult(String text, int captureId, boolean finalResult, boolean failed) {
        mainHandler.post(() -> {
            DialogueSession.StreamingOutcome outcome =
                    session.onStreamingResult(captureId, text, finalResult, failed);
            switch (outcome.action) {
                case IGNORED:
                    return;
                case FAILED:
                    mainHandler.removeCallbacks(timerTick);
                    cancelRecording();
                    releaseAudioFocus();
                    Snackbar.make(faceToFace ? splitRoot : chatRoot,
                            R.string.ime_recognize_failed, Snackbar.LENGTH_SHORT).show();
                    updateVisualState();
                    return;
                case DELTA_ADDED_NEW_TURN:
                    renderTurns();
                    updateSplitTexts();
                    return;
                case DELTA_UPDATED_IN_PLACE:
                    if (outcome.turn != null) {
                        syncLatestStreamingText(outcome.turn);
                    }
                    updateSplitTexts();
                    return;
                case FINAL_EMPTY:
                    releaseAudioFocus();
                    Snackbar.make(faceToFace ? splitRoot : chatRoot,
                            R.string.voice_no_speech, Snackbar.LENGTH_SHORT).show();
                    updateVisualState();
                    return;
                case FINAL_OFFLINE:
                    releaseAudioFocus();
                    renderTurns();
                    updateSplitTexts();
                    updateVisualState();
                    return;
                case FINAL_NEEDS_TRANSLATION:
                    releaseAudioFocus();
                    if (outcome.turn != null) {
                        if (outcome.createdNewTurn) {
                            renderTurns();
                        } else {
                            syncLatestStreamingText(outcome.turn);
                        }
                        updateSplitTexts();
                        updateVisualState();
                        startTranslationForTurn(outcome.turn);
                    }
                    return;
            }
        });
    }

    public void onTextTranscribed(String text, int captureId) {
        mainHandler.post(() -> {
            DialogueSession.TranscribedOutcome outcome = session.onOfflineTranscribed(captureId, text);
            if (outcome.action == DialogueSession.TranscribedAction.IGNORED) return;
            releaseAudioFocus();
            if (outcome.action == DialogueSession.TranscribedAction.EMPTY || outcome.turn == null) {
                Snackbar.make(faceToFace ? splitRoot : chatRoot,
                        R.string.voice_no_speech, Snackbar.LENGTH_SHORT).show();
                updateVisualState();
                return;
            }
            renderTurns();
            updateSplitTexts();
            if (outcome.action == DialogueSession.TranscribedAction.OFFLINE) {
                updateVisualState();
            } else {
                startTranslationForTurn(outcome.turn);
            }
        });
    }

    public void onTranscriptionFinished(int captureId) {
        mainHandler.post(() -> {
            if (!session.onTranscriptionEmptyFinished(captureId)) return;
            releaseAudioFocus();
            Snackbar.make(faceToFace ? splitRoot : chatRoot,
                    R.string.voice_no_speech, Snackbar.LENGTH_SHORT).show();
            updateVisualState();
        });
    }

    public void onCaptureError(int captureId) {
        mainHandler.post(() -> {
            if (!session.onCaptureError(captureId)) return;
            mainHandler.removeCallbacks(timerTick);
            cancelRecording();
            releaseAudioFocus();
            Snackbar.make(faceToFace ? splitRoot : chatRoot,
                    R.string.ime_recognize_failed, Snackbar.LENGTH_SHORT).show();
            updateVisualState();
        });
    }

    // --- Translation via configured OpenAI-compatible server ----------------

    private void startTranslationForTurn(DialogueTurn turn) {
        final AiExecutionGateway gateway = AiExecutionGateway.forApp(this);
        if (!gateway.isConfigured()) {
            turn.translating = false;
            turn.translationError = getString(R.string.dialogue_no_server_title);
            renderTurns();
            updateSplitTexts();
            updateVisualState();
            return;
        }
        final String glossary = VariantStore.glossaryPrefix(this);

        if (session.isPreBoundaryTurn(turn)) {
            final AiExecutionGateway.ConsentCheck check =
                    DialogueSession.prepareSingleShotRetry(gateway, turn, glossary);
            if (check.isNotConfigured()) {
                turn.translating = false;
                turn.translationError = getString(R.string.dialogue_no_server_title);
                renderTurns();
                updateSplitTexts();
                updateVisualState();
                return;
            }
            String msg = check.glossaryCount > 0
                    ? getString(R.string.dialogue_single_retry_body_glossary,
                            check.displayHost, check.model, check.glossaryCount)
                    : getString(R.string.dialogue_single_retry_body, check.displayHost, check.model);
            Runnable onDeclined = () -> {
                turn.translating = false;
                renderTurns();
                updateSplitTexts();
                updateVisualState();
            };
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.dialogue_single_retry_title)
                    .setMessage(msg)
                    .setNegativeButton(R.string.variant_cancel, (d, w) -> onDeclined.run())
                    .setOnCancelListener(d -> onDeclined.run())
                    .setPositiveButton(R.string.dialogue_single_retry_btn, (d, w) -> {
                        PostProcessor.Config config = gateway.confirmAndAuthorize(check);
                        if (config == null) {
                            Snackbar.make(turnsContainer, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                            onDeclined.run();
                            return;
                        }
                        launchTranslation(gateway, turn, config);
                    })
                    .show();
            return;
        }

        final AiExecutionGateway.ConsentCheck check =
                session.prepareLiveTranslation(gateway, turn, glossary);
        if (check.isNotConfigured()) {
            turn.translating = false;
            turn.translationError = getString(R.string.dialogue_no_server_title);
            renderTurns();
            updateSplitTexts();
            updateVisualState();
            return;
        }
        if (check.needsConsent()) {
            String body = getString(R.string.dialogue_resume_consent_body, check.displayHost, check.model);
            if (check.glossaryCount > 0) {
                body = body + "\n\n" + getString(R.string.processing_consent_glossary_count, check.glossaryCount);
            }
            Runnable onDeclined = () -> {
                turn.translating = false;
                turn.translationError = getString(R.string.ime_failed);
                renderTurns();
                updateSplitTexts();
                updateVisualState();
            };
            new MaterialAlertDialogBuilder(this)
                    .setTitle(getString(R.string.dialogue_resume_consent_title, check.displayHost))
                    .setMessage(body)
                    .setNegativeButton(R.string.variant_cancel, (d, w) -> onDeclined.run())
                    .setOnCancelListener(d -> onDeclined.run())
                    .setPositiveButton(R.string.note_ai_send_btn, (d, w) -> {
                        PostProcessor.Config config = gateway.confirmAndAuthorize(check);
                        if (config == null) {
                            Snackbar.make(turnsContainer, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                            onDeclined.run();
                            return;
                        }
                        session.rememberConsentedRecipient(check.recipientKey, gateway.currentGlobalRevocationEpoch());
                        launchTranslation(gateway, turn, config);
                    })
                    .show();
            return;
        }
        PostProcessor.Config config = gateway.authorizeExisting(check);
        if (config == null) {
            Snackbar.make(turnsContainer, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
            return;
        }
        session.rememberConsentedRecipient(check.recipientKey, check.revocationEpoch);
        launchTranslation(gateway, turn, config);
    }

    private void launchTranslation(AiExecutionGateway gateway, DialogueTurn turn,
                                   PostProcessor.Config config) {
        session.beginTranslation(turn, gateway, config, new DialogueSession.TranslationListener() {
            @Override
            public void onStateChanged(boolean rerenderTurns) {
                if (isFinishing() || isDestroyed()) return;
                if (rerenderTurns) {
                    renderTurns();
                    updateSplitTexts();
                }
                updateVisualState();
            }

            @Override
            public void onTranslationSuccess(@NonNull DialogueTurn target, boolean shouldAutoSpeak) {
                if (isFinishing() || isDestroyed()) return;
                if (tts != null && shouldAutoSpeak
                        && getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED)) {
                    tts.speak(target.translatedText, target.targetLang, target.id);
                }
            }

            @Override
            public void onTranslationFailed(@NonNull DialogueTurn target, String rawError, int timeoutMs) {
                if (isFinishing() || isDestroyed()) return;
                String friendly = PostProcessingFailure.describe(DialogueActivity.this, rawError, timeoutMs);
                target.translationError = friendly == null || friendly.trim().isEmpty()
                        ? getString(R.string.ime_failed) : friendly;
            }

            @Override
            public void onConsentAborted() {
                if (isFinishing() || isDestroyed()) return;
                Snackbar.make(turnsContainer, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
            }
        });
    }

    private void showDialogueOverflowMenu(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, R.string.dialogue_history_cd);
        menu.getMenu().add(0, 2, 1, R.string.dialogue_clear);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                Intent intent = new Intent(this, JournalActivity.class);
                intent.putExtra(JournalActivity.EXTRA_MODE, JournalEntry.KIND_DIALOGUE);
                startActivity(intent);
                return true;
            }
            if (item.getItemId() == 2) {
                clearDialogue();
                return true;
            }
            return false;
        });
        menu.show();
    }

    /**
     * Updates the active streaming turn text in-place without tearing down and
     * re-inflating historical bubbles on every partial recognition delta.
     */
    void updateStreamingTurnInPlace(String trimmed) {
        boolean createdNew = session.applyStreamingDeltaInPlace(trimmed);
        DialogueTurn live = session.getLiveStreamingTurn();
        if (createdNew || live == null) {
            renderTurns();
            updateSplitTexts();
            return;
        }
        syncLatestStreamingText(live);
        updateSplitTexts();
    }

    private void syncLatestStreamingText(DialogueTurn live) {
        if (latestStage != null && latestTurnId == live.id && latestTranslated != null) {
            latestTranslated.setText(live.originalText);
            if (latestOriginal != null) {
                latestOriginal.setVisibility(View.GONE);
            }
        } else {
            renderTurns();
        }
    }

    // --- UI Rendering & Visual Sync -----------------------------------------

    private void renderTurns() {
        List<DialogueTurn> turns = session.getTurns();
        int speakingTurnId = session.getSpeakingTurnId();
        turnsContainer.removeAllViews();
        updateEmptyStateView();
        int maxBubbleWidth = Math.round(getResources().getDisplayMetrics().widthPixels * 0.84f);

        // Render compact previous turns above (0 .. size - 2) without duplicating the latest turn.
        int historyCount = Math.max(0, turns.size() - 1);
        for (int idx = 0; idx < historyCount; idx++) {
            DialogueTurn turn = turns.get(idx);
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
            original.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f);
            translated.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f);
            original.setText(turn.originalText);

            if (turn.hasTranslation()) {
                translated.setVisibility(View.VISIBLE);
                translated.setText(turn.translatedText);
                speakBtn.setVisibility(View.VISIBLE);
                speakBtn.setTag(turn.id);
                applySpeakTint(speakBtn, speakingTurnId == turn.id, false);
                speakBtn.setOnClickListener(v -> onToggleSpeakTurn(
                        turn.translatedText, turn.targetLang, turn.id));
                expandIcon.setVisibility(View.VISIBLE);
            } else if (turn.translating) {
                translated.setVisibility(View.VISIBLE);
                translated.setText(R.string.dialogue_translating);
                speakBtn.setVisibility(View.GONE);
                expandIcon.setVisibility(View.GONE);
            } else {
                translated.setVisibility(View.GONE);
                speakBtn.setVisibility(View.GONE);
                expandIcon.setVisibility(View.VISIBLE);
            }

            if (turn.translationError != null) {
                boolean busy = isOperationActive();
                errorView.setVisibility(View.VISIBLE);
                errorView.setText(getString(R.string.dialogue_translation_error_short, turn.translationError));
                retryBtn.setVisibility(View.VISIBLE);
                retryBtn.setEnabled(!busy);
                retryBtn.setAlpha(busy ? 0.45f : 1.0f);
                retryBtn.setOnClickListener(v -> {
                    if (!isOperationActive()) {
                        startTranslationForTurn(turn);
                    }
                });
            } else {
                errorView.setVisibility(View.GONE);
                retryBtn.setVisibility(View.GONE);
            }

            bubble.setOnClickListener(v -> openFullscreen(turn));
            turnsContainer.addView(row);
        }

        // Dedicated large Latest Turn Hero Block directly above waveform & microphones (ref_live.png).
        if (!turns.isEmpty() && latestStage != null) {
            DialogueTurn latest = turns.get(turns.size() - 1);
            latestTurnId = latest.id;
            latestStage.setVisibility(View.VISIBLE);
            if (heroSpacer != null) heroSpacer.setVisibility(View.VISIBLE);

            if (latest.hasTranslation()) {
                latestTranslated.setText(latest.translatedText);
                latestOriginal.setText(latest.originalText);
                latestOriginal.setVisibility(View.VISIBLE);
                latestSpeakBtn.setVisibility(View.VISIBLE);
                latestSpeakBtn.setTag(latest.id);
                applySpeakTint(latestSpeakBtn, speakingTurnId == latest.id, true);
                latestSpeakBtn.setOnClickListener(v -> onToggleSpeakTurn(
                        latest.translatedText, latest.targetLang, latest.id));
            } else if (latest.translating) {
                latestTranslated.setText(R.string.dialogue_translating);
                latestOriginal.setText(latest.originalText);
                latestOriginal.setVisibility(View.VISIBLE);
                latestSpeakBtn.setVisibility(View.GONE);
            } else {
                latestTranslated.setText(latest.originalText);
                latestOriginal.setVisibility(View.GONE);
                latestSpeakBtn.setVisibility(View.GONE);
            }

            if (latest.translationError != null) {
                boolean busy = isOperationActive();
                latestErrorRow.setVisibility(View.VISIBLE);
                latestErrorText.setText(getString(R.string.dialogue_translation_error_short, latest.translationError));
                latestRetryBtn.setEnabled(!busy);
                latestRetryBtn.setAlpha(busy ? 0.45f : 1.0f);
                latestRetryBtn.setOnClickListener(v -> {
                    if (!isOperationActive()) {
                        startTranslationForTurn(latest);
                    }
                });
            } else {
                latestErrorRow.setVisibility(View.GONE);
            }

            latestFullscreenBtn.setOnClickListener(v -> openFullscreen(latest));
            latestStage.setOnClickListener(v -> openFullscreen(latest));
        } else {
            latestTurnId = DialogueTts.TURN_NONE;
            if (latestStage != null) latestStage.setVisibility(View.GONE);
            if (heroSpacer != null) heroSpacer.setVisibility(View.GONE);
        }

        updateSaveButton();
        chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
    }

    private String localizedPartnerSplitPrompt(String partnerLangTag, boolean translationReady) {
        String code = partnerLangTag == null ? "" : partnerLangTag.toLowerCase(java.util.Locale.ROOT);
        if (code.startsWith("zh")) {
            return translationReady ? "点击说话，译文会显示在这里" : "仅语音识别，未开启翻译";
        }
        if (code.startsWith("en")) {
            return translationReady ? "Tap to speak; translation appears here" : "Speech recognition only, translation off";
        }
        if (code.startsWith("es")) {
            return translationReady ? "Pulsa para hablar; la traducción aparecerá aquí" : "Solo reconocimiento de voz, sin traducción";
        }
        if (code.startsWith("de")) {
            return translationReady ? "Zum Sprechen tippen; Übersetzung erscheint hier" : "Nur Spracherkennung, Übersetzung aus";
        }
        if (code.startsWith("fr")) {
            return translationReady ? "Appuyez pour parler ; la traduction s'affichera ici" : "Reconnaissance vocale uniquement, sans traduction";
        }
        if (code.startsWith("ja")) {
            return translationReady ? "タップして話すと翻訳がここに表示されます" : "音声認識のみ（翻訳オフ）";
        }
        if (code.startsWith("ko")) {
            return translationReady ? "눌러서 말하면 번역이 여기에 표시됩니다" : "음성 인식만 사용 중 (번역 꺼짐)";
        }
        if (code.startsWith("ru")) {
            return translationReady
                    ? getString(R.string.dialogue_split_waiting_a)
                    : getString(R.string.dialogue_split_offline_waiting_a);
        }
        return translationReady
                ? getString(R.string.dialogue_split_waiting_b, DialogueSettings.buttonLabel(this, session.getLangA()))
                : getString(R.string.dialogue_split_offline_waiting_a);
    }

    private void updateSplitTexts() {
        if (splitTextBPrimary == null || splitTextAPrimary == null) return;
        boolean translationAvailable = !session.isOfflineOnly() && PostProcessingSettings.isConfigured(this)
                && !installedModels.isEmpty() && modelA != null && modelB != null && hasMicPermission();
        int secondaryMuted = MaterialColors.getColor(splitTextBSecondary,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        int warnInk = getColor(R.color.status_warn);
        boolean busy = isOperationActive();

        DialogueTurn lastFromA = session.latestTurnForSide(true);
        DialogueTurn lastFromB = session.latestTurnForSide(false);
        // Top half (partner B) shows what A said translated into B's language!
        int nextTurnBId = lastFromA != null ? lastFromA.id : DialogueTts.TURN_NONE;
        if (nextTurnBId != lastDisplayedSplitTurnBId) {
            lastDisplayedSplitTurnBId = nextTurnBId;
            if (splitScrollB != null) splitScrollB.scrollTo(0, 0);
        }
        if (lastFromA != null) {
            bindSplitTurnHalf(lastFromA, splitTextBPrimary, splitTextBSecondary,
                    splitBtnSpeakB, splitBtnRetryB, secondaryMuted, warnInk, busy, true);
        } else {
            splitTurnBId = DialogueTts.TURN_NONE;
            splitBtnSpeakB.setVisibility(View.GONE);
            if (splitBtnRetryB != null) splitBtnRetryB.setVisibility(View.GONE);
            splitTextBPrimary.setText(localizedPartnerSplitPrompt(session.getLangB(), translationAvailable));
            splitTextBSecondary.setText("");
            splitTextBSecondary.setVisibility(View.GONE);
        }
        // Bottom half (user A) shows what B said translated into A's language!
        int nextTurnAId = lastFromB != null ? lastFromB.id : DialogueTts.TURN_NONE;
        if (nextTurnAId != lastDisplayedSplitTurnAId) {
            lastDisplayedSplitTurnAId = nextTurnAId;
            if (splitScrollA != null) splitScrollA.scrollTo(0, 0);
        }
        if (lastFromB != null) {
            splitTextAPrimary.setVisibility(View.VISIBLE);
            bindSplitTurnHalf(lastFromB, splitTextAPrimary, splitTextASecondary,
                    splitBtnSpeakA, splitBtnRetryA, secondaryMuted, warnInk, busy, false);
        } else {
            splitTurnAId = DialogueTts.TURN_NONE;
            splitBtnSpeakA.setVisibility(View.GONE);
            if (splitBtnRetryA != null) splitBtnRetryA.setVisibility(View.GONE);
            if (isWarningBlockingReady()) {
                splitTextAPrimary.setVisibility(View.GONE);
                splitTextASecondary.setText("");
                splitTextASecondary.setVisibility(View.GONE);
            } else {
                splitTextAPrimary.setVisibility(View.VISIBLE);
                splitTextAPrimary.setText(session.isOfflineOnly()
                        ? R.string.dialogue_split_offline_waiting_a
                        : R.string.dialogue_split_waiting_a);
                splitTextASecondary.setText("");
                splitTextASecondary.setVisibility(View.GONE);
            }
        }
    }

    private void bindSplitTurnHalf(DialogueTurn turn,
                                   TextView primaryView,
                                   TextView secondaryView,
                                   ImageView speakBtn,
                                   View retryBtn,
                                   int mutedColor,
                                   int warnColor,
                                   boolean busy,
                                   boolean isPartnerTopHalf) {
        if (turn.hasTranslation()) {
            primaryView.setText(turn.translatedText);
            secondaryView.setText(turn.originalText);
            secondaryView.setTextColor(mutedColor);
            secondaryView.setVisibility(View.VISIBLE);
            if (isPartnerTopHalf) {
                splitTurnBId = turn.id;
                if (latestSpeakBtn != null) {
                    applySpeakTint(latestSpeakBtn,
                            latestTurnId != DialogueTts.TURN_NONE && session.getSpeakingTurnId() == latestTurnId, true);
                }
            } else {
                splitTurnAId = turn.id;
            }
            speakBtn.setVisibility(View.VISIBLE);
            applySpeakTint(speakBtn, session.getSpeakingTurnId() == turn.id, true);
            speakBtn.setOnClickListener(v -> onToggleSpeakTurn(
                    turn.translatedText, turn.targetLang, turn.id));
            if (retryBtn != null) retryBtn.setVisibility(View.GONE);
        } else if (turn.translating) {
            primaryView.setText(R.string.dialogue_translating);
            secondaryView.setText(turn.originalText);
            secondaryView.setTextColor(mutedColor);
            secondaryView.setVisibility(View.VISIBLE);
            if (isPartnerTopHalf) splitTurnBId = DialogueTts.TURN_NONE;
            else splitTurnAId = DialogueTts.TURN_NONE;
            speakBtn.setVisibility(View.GONE);
            if (retryBtn != null) retryBtn.setVisibility(View.GONE);
        } else if (turn.translationError != null) {
            primaryView.setText(turn.originalText);
            secondaryView.setText(getString(R.string.dialogue_translation_error_short, turn.translationError));
            secondaryView.setTextColor(warnColor);
            secondaryView.setVisibility(View.VISIBLE);
            if (isPartnerTopHalf) splitTurnBId = DialogueTts.TURN_NONE;
            else splitTurnAId = DialogueTts.TURN_NONE;
            speakBtn.setVisibility(View.GONE);
            if (retryBtn != null) {
                retryBtn.setVisibility(View.VISIBLE);
                retryBtn.setEnabled(!busy);
                retryBtn.setAlpha(busy ? 0.45f : 1.0f);
                retryBtn.setOnClickListener(v -> {
                    if (!isOperationActive()) {
                        startTranslationForTurn(turn);
                    }
                });
            }
        } else {
            // Untranslated (offline or live partial): never duplicate originalText in secondaryView.
            primaryView.setText(turn.originalText);
            secondaryView.setText("");
            secondaryView.setVisibility(View.GONE);
            if (isPartnerTopHalf) splitTurnBId = DialogueTts.TURN_NONE;
            else splitTurnAId = DialogueTts.TURN_NONE;
            speakBtn.setVisibility(View.GONE);
            if (retryBtn != null) retryBtn.setVisibility(View.GONE);
        }
    }

    /** Test helper for adding an untranslated / failed turn without mic or network. */
    void addSyntheticUntranslatedTurnForTest(boolean fromSideA, String original, String error) {
        session.addSyntheticTurn(fromSideA, original, "", error, error == null);
        renderTurns();
        updateSplitTexts();
        updateVisualState();
    }

    private void openLatestTurnFullscreen(boolean fromSideA) {
        DialogueTurn latest = session.latestTurnForSide(fromSideA);
        if (latest != null) {
            openFullscreen(latest);
        }
    }

    void openFullscreen(DialogueTurn turn) {
        if (turn == null) return;
        if (getSupportFragmentManager().findFragmentByTag(DialogueFullscreenDialog.TAG) == null) {
            String speakLang = turn.hasTranslation() ? turn.targetLang : turn.sourceLang;
            DialogueFullscreenDialog.create(turn.originalText, turn.translatedText, speakLang, turn.id)
                    .show(getSupportFragmentManager(), DialogueFullscreenDialog.TAG);
        }
    }

    // --- Android TTS playback callbacks -------------------------------------

    @Override
    public void onToggleSpeakTurn(String text, String langTag, int turnId) {
        if (tts == null || session.isRecording() || MicrophoneArbiter.isPlaybackBlockedByRecorder()) return;
        tts.toggleSpeak(text, langTag, turnId);
    }

    @Override
    public void onSpeakingTurnChanged(int turnId) {
        session.setSpeakingTurnId(turnId);
        refreshSpeakingIndicators();
    }

    @Override
    public void onTtsLanguageMissing(String langTag) {
        String langName = DialogueSettings.buttonLabel(this, langTag);
        Snackbar.make(faceToFace ? splitRoot : chatRoot,
                        getString(R.string.dialogue_tts_missing_voice, langName),
                        Snackbar.LENGTH_LONG)
                .setAction(R.string.dialogue_tts_install, v -> openTtsVoiceInstaller())
                .show();
    }

    @Override
    public void onTtsUnavailable() {
        Snackbar.make(faceToFace ? splitRoot : chatRoot,
                R.string.dialogue_tts_unavailable, Snackbar.LENGTH_SHORT).show();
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
                Snackbar.make(faceToFace ? splitRoot : chatRoot,
                        R.string.dialogue_tts_unavailable, Snackbar.LENGTH_SHORT).show();
            }
        }
    }

    private void refreshSpeakingIndicators() {
        int speakingTurnId = session.getSpeakingTurnId();
        for (int i = 0; i < turnsContainer.getChildCount(); i++) {
            ImageView btn = turnsContainer.getChildAt(i).findViewById(R.id.btn_turn_speak);
            if (btn != null && btn.getTag() instanceof Integer) {
                int id = (Integer) btn.getTag();
                applySpeakTint(btn, speakingTurnId == id, false);
            }
        }
        if (latestSpeakBtn != null) {
            applySpeakTint(latestSpeakBtn,
                    latestTurnId != DialogueTts.TURN_NONE && speakingTurnId == latestTurnId, true);
        }
        applySpeakTint(splitBtnSpeakB,
                splitTurnBId != DialogueTts.TURN_NONE && speakingTurnId == splitTurnBId, true);
        applySpeakTint(splitBtnSpeakA,
                splitTurnAId != DialogueTts.TURN_NONE && speakingTurnId == splitTurnAId, true);
    }

    private void applySpeakTint(ImageView icon, boolean active, boolean primaryIdle) {
        if (icon == null) return;
        int color;
        if (active) {
            color = getColor(R.color.md_primary);
        } else {
            int attr = primaryIdle
                    ? com.google.android.material.R.attr.colorOnSurface
                    : com.google.android.material.R.attr.colorOnSurfaceVariant;
            color = MaterialColors.getColor(icon, attr, 0xFF5E6158);
        }
        icon.setImageTintList(ColorStateList.valueOf(color));
        icon.setContentDescription(getString(
                active ? R.string.dialogue_stop_speaking : R.string.dialogue_speak));
    }

    /** Test hook to populate synthetic turns cleanly without touching the microphone. */
    void addSyntheticTurnForTest(boolean fromSideA, String original, String translated) {
        session.addSyntheticTurn(fromSideA, original, translated, null, false);
        renderTurns();
        updateSplitTexts();
    }

    private void updateVisualState() {
        boolean recording = session.isRecording();
        boolean translating = session.isTranslating();
        boolean awaitingTranscript = session.isAwaitingTranscript();
        boolean activeSideA = session.isActiveSideA();
        String langA = session.getLangA();
        String langB = session.getLangB();
        String lastNativeStatus = session.getLastNativeStatus();
        boolean modelLoading = !session.isStreamingCapture()
                && lastNativeStatus != null
                && lastNativeStatus.startsWith("Loading");
        WaveformView.WaveState waveState;
        if (recording) {
            waveState = WaveformView.WaveState.RECORDING;
        } else if (translating) {
            waveState = WaveformView.WaveState.POST_PROCESSING;
        } else if (awaitingTranscript) {
            waveState = modelLoading ? WaveformView.WaveState.LOADING : WaveformView.WaveState.TRANSCRIBING;
        } else {
            waveState = WaveformView.WaveState.IDLE;
        }

        boolean micGranted = hasMicPermission();
        WaveformView.WaveState stateA = activeSideA ? waveState : WaveformView.WaveState.IDLE;
        WaveformView.WaveState stateB = !activeSideA ? waveState : WaveformView.WaveState.IDLE;

        String nameA = DialogueSettings.nativeName(langA);
        String subA = DialogueSettings.translatedName(langA, langB);
        String nameB = DialogueSettings.nativeName(langB);
        String subB = DialogueSettings.translatedName(langB, langA);
        String elapsedText = formatElapsed();
        boolean recA = recording && activeSideA;
        boolean recB = recording && !activeSideA;

        labelSideA.setText(recA ? getString(R.string.dialogue_stop_timer, elapsedText) : nameA);
        labelSideB.setText(recB ? getString(R.string.dialogue_stop_timer, elapsedText) : nameB);
        splitLabelA.setText(recA ? getString(R.string.dialogue_stop_timer, elapsedText) : nameA);
        splitLabelB.setText(recB ? getString(R.string.dialogue_stop_timer, elapsedText) : nameB);

        bindSublabel(sublabelSideA, recA ? "" : subA);
        bindSublabel(sublabelSideB, recB ? "" : subB);
        bindSublabel(splitSublabelA, recA ? "" : subA);
        bindSublabel(splitSublabelB, recB ? "" : subB);

        padSideA.setPadState(stateA, micGranted, iconSideA, labelSideA, sublabelSideA);
        padSideB.setPadState(stateB, micGranted, iconSideB, labelSideB, sublabelSideB);
        splitPadA.setPadState(stateA, micGranted, splitIconA, splitLabelA, splitSublabelA);
        splitPadB.setPadState(stateB, micGranted, splitIconB, splitLabelB, splitSublabelB);

        chatWaveform.setWaveState(waveState);
        splitWaveform.setWaveState(waveState);

        boolean busyOrRecording = waveState != WaveformView.WaveState.IDLE;
        chatCancelBtn.setVisibility(busyOrRecording ? View.VISIBLE : View.GONE);
        splitCancelBtn.setVisibility(busyOrRecording ? View.VISIBLE : View.GONE);
        if (splitChipAutoSpeak != null) {
            splitChipAutoSpeak.setVisibility(busyOrRecording ? View.GONE : View.VISIBLE);
        }

        updateStatusPill(chatStatusPill, waveState, elapsedText);
        updateStatusPill(splitStatusPill, waveState, elapsedText);
        syncRetryButtonsEnabled(!isOperationActive());
    }

    private void syncRetryButtonsEnabled(boolean enabled) {
        float alpha = enabled ? 1.0f : 0.45f;
        if (latestRetryBtn != null) {
            latestRetryBtn.setEnabled(enabled);
            latestRetryBtn.setAlpha(alpha);
        }
        if (turnsContainer != null) {
            for (int i = 0; i < turnsContainer.getChildCount(); i++) {
                View retry = turnsContainer.getChildAt(i).findViewById(R.id.btn_turn_retry);
                if (retry != null) {
                    retry.setEnabled(enabled);
                    retry.setAlpha(alpha);
                }
            }
        }
    }

    private static void bindSublabel(TextView view, String text) {
        if (view == null) return;
        if (text == null || text.isEmpty()) {
            view.setVisibility(View.GONE);
        } else {
            view.setText(text);
            view.setVisibility(View.VISIBLE);
        }
    }

    private void updateStatusPill(TextView pill, WaveformView.WaveState state, String elapsed) {
        if (state == WaveformView.WaveState.IDLE) {
            pill.setVisibility(View.GONE);
            return;
        }
        int color;
        String label;
        switch (state) {
            case RECORDING:
                color = getColor(R.color.wave_rec_start);
                label = elapsed;
                break;
            case LOADING:
                color = getColor(R.color.wave_loading_pulse);
                label = getString(R.string.dialogue_loading_model);
                break;
            case TRANSCRIBING:
                color = getColor(R.color.wave_asr_start);
                label = getString(R.string.ime_recognizing);
                break;
            case POST_PROCESSING:
            default:
                color = getColor(R.color.wave_ai_start);
                label = getString(R.string.dialogue_translating);
                break;
        }
        pill.setVisibility(View.VISIBLE);
        pill.setText(label);
        pill.setTextColor(color);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(999f);
        int alpha = Math.round(255f * (isNight ? 0.18f : 0.13f));
        bg.setColor((alpha << 24) | (color & 0x00FFFFFF));
        pill.setBackground(bg);
    }

    private String formatElapsed() {
        long secs = Math.max(0L, (SystemClock.elapsedRealtime() - recordingStartedAt) / 1000L);
        return String.format(Locale.getDefault(), "%d:%02d", secs / 60L, secs % 60L);
    }

    // --- Mic permission & audio focus ---------------------------------------

    private boolean hasMicPermission() {
        return MicPermissionHelper.hasMicPermission(this);
    }

    private void requestMicPermission() {
        MicPermissionHelper.requestMicOrOpenSettings(this, REQUEST_MIC);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MIC) {
            updateWarningBanner();
            updateVisualState();
            if (!hasMicPermission()) {
                MicPermissionHelper.showDeniedSnackbar(this, faceToFace ? splitRoot : chatRoot);
            }
        }
    }

    private void requestAudioFocus() {
        audioFocusPauser.requestForCapture(this, null, false);
    }

    private void releaseAudioFocus() {
        MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.DIALOGUE_MIC);
        audioFocusPauser.abandon(this);
    }

    // --- Native JNI methods (implemented in src/dialogue.rs) ----------------

    private native void initNative(DialogueActivity activity);
    private native void cleanupNative(DialogueActivity activity);
    private native void startOfflineRecording(int captureId, String modelFile, String language);
    private native void startStreamingRecording(int captureId, String directory, String library);
    private native void stopRecording();
    private native void cancelRecording();
}
