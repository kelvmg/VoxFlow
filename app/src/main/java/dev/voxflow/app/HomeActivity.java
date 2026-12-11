package dev.voxflow.app;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Dashboard: what is ready, what is not, and one tap to each section.
 */
public class HomeActivity extends AppCompatActivity implements RecorderService.Listener {

    /** Set by the keyboard when the microphone permission is missing. */
    public static final String EXTRA_REQUEST_MIC = "request_mic";
    private static final int REQUEST_MIC = 41;

    private View recordingBanner;
    private TextView recordingBannerText;
    private View heroStatusDot;
    private TextView heroTitle;
    private TextView heroModePill;
    private TextView heroSubtitle;
    private MaterialButton heroActionButton;
    private TextView recorderBadge;
    private TextView recorderSub;
    private TextView journalBadge;
    private TextView dialogueStatus;
    private TextView dialogueHistoryButton;
    private TextView keyboardStatus;
    private TextView modelStatus;
    private TextView recordingStatus;
    private TextView processingStatus;
    private TextView markdownMirrorStatus;
    private TextView segThemeSystem;
    private TextView segThemeLight;
    private TextView segThemeDark;
    private View keyboardDot;
    private View modelDot;
    private View processingDot;
    private View markdownMirrorDot;
    private MarkdownMirrorDialog mirrorDialog;

    private final ContentObserver selectedKeyboardObserver = new ContentObserver(
            new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) {
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);

        recordingBanner = findViewById(R.id.banner_home_recording);
        recordingBannerText = findViewById(R.id.txt_home_recording_banner);
        heroStatusDot = findViewById(R.id.hero_status_dot);
        heroTitle = findViewById(R.id.hero_title);
        heroModePill = findViewById(R.id.hero_mode_pill);
        heroSubtitle = findViewById(R.id.hero_subtitle);
        heroActionButton = findViewById(R.id.btn_home_hero_action);
        recorderBadge = findViewById(R.id.txt_home_recorder_badge);
        recorderSub = findViewById(R.id.txt_home_recorder_sub);
        journalBadge = findViewById(R.id.txt_home_journal_badge);
        dialogueStatus = findViewById(R.id.text_dialogue_status);
        dialogueHistoryButton = findViewById(R.id.btn_home_dialogue_history);
        keyboardStatus = findViewById(R.id.text_keyboard_status);
        modelStatus = findViewById(R.id.text_model_status);
        recordingStatus = findViewById(R.id.text_recording_status);
        processingStatus = findViewById(R.id.text_processing_status);
        markdownMirrorStatus = findViewById(R.id.text_markdown_mirror_status);
        segThemeSystem = findViewById(R.id.seg_theme_system);
        segThemeLight = findViewById(R.id.seg_theme_light);
        segThemeDark = findViewById(R.id.seg_theme_dark);
        keyboardDot = findViewById(R.id.dot_keyboard);
        modelDot = findViewById(R.id.dot_model);
        processingDot = findViewById(R.id.dot_processing);
        markdownMirrorDot = findViewById(R.id.dot_markdown_mirror);
        mirrorDialog = new MarkdownMirrorDialog(this, this::refresh);
        findViewById(R.id.row_markdown_mirror).setOnClickListener(v -> {
            Haptics.keyTap(v);
            mirrorDialog.show();
        });

        recordingBanner.setOnClickListener(v ->
                startActivity(new Intent(this, RecorderActivity.class)));
        findViewById(R.id.row_recorder).setOnClickListener(v -> openJournalMode(JournalEntry.KIND_RECORDING));
        findViewById(R.id.btn_home_quick_record).setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, RecorderActivity.class));
        });
        findViewById(R.id.row_journal).setOnClickListener(v -> openJournalMode(JournalEntry.KIND_NOTE));
        findViewById(R.id.btn_home_quick_note).setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, NoteEditorActivity.class));
        });
        findViewById(R.id.row_dialogue).setOnClickListener(v ->
                startActivity(new Intent(this, DialogueActivity.class)));
        dialogueHistoryButton.setOnClickListener(v -> {
            Haptics.keyTap(v);
            openJournalMode(JournalEntry.KIND_DIALOGUE);
        });
        findViewById(R.id.row_keyboard).setOnClickListener(v -> onKeyboardRowClicked());
        findViewById(R.id.row_model).setOnClickListener(v ->
                startActivity(new Intent(this, ModelsActivity.class)));
        findViewById(R.id.row_processing).setOnClickListener(v ->
                startActivity(new Intent(this, ProcessingActivity.class)));
        findViewById(R.id.row_recording).setOnClickListener(v ->
                startActivity(new Intent(this, RecordingSettingsActivity.class)));
        segThemeSystem.setOnClickListener(v -> selectTheme(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM));
        segThemeLight.setOnClickListener(v -> selectTheme(AppCompatDelegate.MODE_NIGHT_NO));
        segThemeDark.setOnClickListener(v -> selectTheme(AppCompatDelegate.MODE_NIGHT_YES));

        ((TextView) findViewById(R.id.text_version)).setText(versionLine());

        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            requestMic();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            requestMic();
        }
    }

    /** An IME cannot ask for a runtime permission, so the app does it. */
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
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MIC) refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        RecorderService.addListener(this);
        getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD),
                false, selectedKeyboardObserver);
    }

    @Override
    protected void onStop() {
        RecorderService.removeListener(this);
        getContentResolver().unregisterContentObserver(selectedKeyboardObserver);
        super.onStop();
    }

    private void updateRecordingBanner(boolean active, boolean paused, long elapsedMs) {
        if (recordingBanner == null || recordingBannerText == null) return;
        if (!active) {
            recordingBanner.setVisibility(View.GONE);
            return;
        }
        recordingBanner.setVisibility(View.VISIBLE);
        String time = RecorderMark.formatTime(elapsedMs);
        recordingBannerText.setText(getString(
                paused ? R.string.home_recording_live_paused : R.string.home_recording_live_banner,
                time));
    }

    @Override
    public void onRecorderStateChanged(boolean active, boolean paused, long elapsedMs) {
        updateRecordingBanner(active, paused, elapsedMs);
    }

    @Override public void onRecorderLevel(float normalizedLevel) {}
    @Override public void onRecorderMarksChanged(List<RecorderMark> marks) {}
    @Override public void onRecorderSaved(long entryId, boolean autoTranscribe) { refresh(); }
    @Override public void onRecorderError(String message) {}

    private void openJournalMode(String mode) {
        Intent intent = new Intent(this, JournalActivity.class);
        intent.putExtra(JournalActivity.EXTRA_MODE, mode);
        startActivity(intent);
    }

    private void refresh() {
        updateRecordingBanner(RecorderService.isActive(), RecorderService.isPaused(), RecorderService.getElapsedMs());
        refreshKeyboard();
        boolean streaming = StreamingSettings.enabled(this);
        String ordinaryModel = ModelStore.ordinaryModelName(this);
        String model = streaming ? getString(R.string.model_gigaam_v4) : ordinaryModel;
        modelStatus.setText(model == null ? getString(R.string.home_model_choose)
                : getString(streaming ? R.string.home_model_streaming : R.string.home_model_ordinary,
                        model));
        setDot(modelDot, model == null ? getColor(R.color.status_warn) : getColor(R.color.status_ok));

        recordingStatus.setText(recordingSummary());

        int variant = VariantStore.getSelected(this);
        boolean processingOn = PostProcessingSettings.isEnabled(this);
        int muted = MaterialColors.getColor(processingDot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        if (!processingOn) {
            processingStatus.setText(R.string.home_processing_off);
            setDot(processingDot, muted);
        } else if (!PostProcessingSettings.isConfigured(this)) {
            processingStatus.setText(android.text.TextUtils.expandTemplate(
                    getText(R.string.home_processing_unconfigured),
                    VariantStore.getName(this, variant)));
            setDot(processingDot, getColor(R.color.status_warn));
        } else {
            String lang = TranslationSettings.available(this) ? TranslationSettings.selected(this) : "";
            String variantName = VariantStore.getName(this, variant);
            if (!lang.isEmpty()) {
                processingStatus.setText(getString(R.string.home_processing_on_translated,
                        variantName, lang.toUpperCase(Locale.ROOT)));
            } else {
                processingStatus.setText(android.text.TextUtils.expandTemplate(
                        getText(R.string.home_processing_on), variantName));
            }
            setDot(processingDot, getColor(R.color.wave_ai_start));
        }
        refreshHero(streaming, model);
        JournalStore store = JournalStore.get(this);
        if (recorderBadge != null && recorderSub != null) {
            int recCount = store.countByKind(JournalEntry.KIND_RECORDING);
            long audioBytes = store.totalAudioBytes();
            if (recCount > 0) {
                recorderBadge.setText(getResources().getQuantityString(
                        R.plurals.home_recordings_count, recCount, recCount));
                recorderBadge.setBackgroundResource(R.drawable.bg_error_banner);
                recorderBadge.setTextColor(getColor(R.color.wave_rec_start));
            } else {
                recorderBadge.setText(R.string.home_journal_empty_badge);
                recorderBadge.setBackgroundResource(R.drawable.bg_model_capability);
                recorderBadge.setTextColor(muted);
            }
            recorderSub.setText(audioBytes > 0L
                    ? getString(R.string.home_recorder_sub_size, RecorderMark.formatBytes(audioBytes))
                    : getString(R.string.home_recorder_sub_default));
        }
        if (journalBadge != null) {
            int notesCount = store.countByKind(JournalEntry.KIND_NOTE);
            if (notesCount > 0) {
                journalBadge.setText(getResources().getQuantityString(
                        R.plurals.home_notes_count, notesCount, notesCount));
                journalBadge.setBackgroundResource(R.drawable.bg_pill_streaming);
                journalBadge.setTextColor(getColor(R.color.md_primary));
            } else {
                journalBadge.setText(R.string.home_journal_empty_badge);
                journalBadge.setBackgroundResource(R.drawable.bg_model_capability);
                journalBadge.setTextColor(muted);
            }
        }
        if (dialogueHistoryButton != null) {
            int dlgCount = store.countByKind(JournalEntry.KIND_DIALOGUE);
            dialogueHistoryButton.setText(dlgCount > 0
                    ? getString(R.string.home_dialogue_history_count, dlgCount)
                    : getString(R.string.home_dialogue_history));
        }
        if (dialogueStatus != null) {
            dialogueStatus.setText(getString(R.string.home_dialogue_sub,
                    DialogueSettings.shortCode(DialogueSettings.getLangA(this)),
                    DialogueSettings.shortCode(DialogueSettings.getLangB(this))));
        }
        if (markdownMirrorStatus != null && markdownMirrorDot != null) {
            markdownMirrorStatus.setText(MarkdownMirrorDialog.statusSummary(this));
            boolean mdOn = MarkdownMirror.isEnabled(this);
            boolean mdOk = mdOn && MarkdownMirror.hasPersistedWritePermission(this)
                    && MarkdownMirror.getLastError(this).isEmpty();
            setDot(markdownMirrorDot, mdOk ? getColor(R.color.status_ok)
                    : (mdOn ? getColor(R.color.status_warn) : muted));
        }
        refreshThemeSegments();
    }

    private void refreshHero(boolean streaming, String activeModelName) {
        if (heroTitle == null || heroSubtitle == null || heroActionButton == null) return;
        boolean keyboardEnabled = isKeyboardEnabled();
        boolean keyboardSelected = keyboardEnabled && isKeyboardSelected();
        boolean micGranted = hasMicPermission();
        boolean hasModel = activeModelName != null;

        if (hasModel) {
            heroModePill.setVisibility(View.VISIBLE);
            heroModePill.setText(streaming ? R.string.models_badge_streaming : R.string.models_badge_ordinary);
            if (streaming) {
                heroModePill.setBackgroundResource(R.drawable.bg_pill_streaming);
                heroModePill.setTextColor(getColor(R.color.md_primary));
            } else {
                heroModePill.setBackgroundResource(R.drawable.bg_model_capability);
                heroModePill.setTextColor(MaterialColors.getColor(heroModePill,
                        com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158));
            }
        } else {
            heroModePill.setVisibility(View.GONE);
        }

        int limeBg = getColor(R.color.md_primary_container);
        int limeInk = getColor(R.color.md_on_primary_container);
        int tonalBg = MaterialColors.getColor(heroActionButton,
                com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFFEFEFE9);
        int tonalInk = MaterialColors.getColor(heroActionButton,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);

        if (keyboardSelected && micGranted && hasModel) {
            setDot(heroStatusDot, getColor(R.color.status_ok));
            heroTitle.setText(R.string.home_hero_ready);
            int glossaryCount = VariantStore.glossaryCount(this);
            String detail = glossaryCount > 0
                    ? getResources().getQuantityString(R.plurals.processing_glossary_count, glossaryCount, glossaryCount)
                    : getString(R.string.home_hero_offline);
            heroSubtitle.setText(activeModelName + " · " + detail);
            heroActionButton.setText(R.string.home_hero_test);
            heroActionButton.setIconResource(R.drawable.ic_mic);
            heroActionButton.setBackgroundTintList(ColorStateList.valueOf(tonalBg));
            heroActionButton.setTextColor(tonalInk);
            heroActionButton.setIconTint(ColorStateList.valueOf(tonalInk));
            String modeLabel = getString(streaming
                    ? R.string.models_badge_streaming : R.string.models_badge_ordinary);
            heroActionButton.setOnClickListener(v ->
                    DictationTestSheet.create(activeModelName, modeLabel)
                            .show(getSupportFragmentManager(), "dictation_test"));
            return;
        }

        setDot(heroStatusDot, getColor(R.color.status_warn));
        heroTitle.setText(R.string.home_hero_setup);
        heroActionButton.setBackgroundTintList(ColorStateList.valueOf(limeBg));
        heroActionButton.setTextColor(limeInk);
        heroActionButton.setIconTint(ColorStateList.valueOf(limeInk));
        if (!hasModel) {
            heroSubtitle.setText(R.string.home_hero_step_model);
            heroActionButton.setText(R.string.home_hero_choose_model);
            heroActionButton.setIconResource(R.drawable.ic_model);
            heroActionButton.setOnClickListener(v ->
                    startActivity(new Intent(this, ModelsActivity.class)));
        } else if (!keyboardEnabled) {
            heroSubtitle.setText(R.string.home_hero_step_keyboard_off);
            heroActionButton.setText(R.string.home_hero_enable_keyboard);
            heroActionButton.setIconResource(R.drawable.ic_keyboard_switch);
            heroActionButton.setOnClickListener(v ->
                    startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)));
        } else if (!keyboardSelected) {
            heroSubtitle.setText(R.string.home_hero_step_keyboard_choose);
            heroActionButton.setText(R.string.home_hero_choose_keyboard);
            heroActionButton.setIconResource(R.drawable.ic_keyboard_switch);
            heroActionButton.setOnClickListener(v -> {
                InputMethodManager imm = getSystemService(InputMethodManager.class);
                if (imm != null) imm.showInputMethodPicker();
            });
        } else {
            heroSubtitle.setText(R.string.home_hero_step_mic);
            heroActionButton.setText(R.string.home_hero_allow_mic);
            heroActionButton.setIconResource(R.drawable.ic_mic);
            heroActionButton.setOnClickListener(v -> requestMic());
        }
    }

    private String recordingSummary() {
        List<String> enabled = new ArrayList<>();
        if (MarkerPrefs.isEnabled(this, MarkerPrefs.AUTO_RECORD, false)) {
            enabled.add(getString(R.string.home_recording_auto));
        }
        if (MarkerPrefs.isEnabled(this, MarkerPrefs.STOP_ON_HIDE, true)) {
            enabled.add(getString(R.string.home_recording_bg));
        }
        if (MarkerPrefs.isEnabled(this, MarkerPrefs.PAUSE_AUDIO, false)) {
            enabled.add(getString(R.string.home_recording_pause));
        }
        if (MarkerPrefs.isEnabled(this, MarkerPrefs.SELECT_TRANSCRIPTION, false)) {
            enabled.add(getString(R.string.home_recording_select));
        }
        if (Haptics.isEnabled(this)) {
            enabled.add(getString(R.string.home_recording_haptics));
        }
        if (enabled.isEmpty()) return getString(R.string.home_recording_default);
        return String.join(" · ", enabled);
    }

    private void setDot(View dot, int color) {
        if (dot != null) dot.setBackgroundTintList(ColorStateList.valueOf(color));
    }

    private boolean isKeyboardEnabled() {
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm == null) return false;
        ComponentName keyboard = new ComponentName(this, RustInputMethodService.class);
        for (InputMethodInfo info : imm.getEnabledInputMethodList()) {
            if (keyboard.equals(info.getComponent())) return true;
        }
        return false;
    }

    private boolean isKeyboardSelected() {
        String id = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        ComponentName selected = id == null ? null : ComponentName.unflattenFromString(id);
        return new ComponentName(this, RustInputMethodService.class).equals(selected);
    }

    private void refreshKeyboard() {
        if (!isKeyboardEnabled()) {
            keyboardStatus.setText(R.string.home_keyboard_off);
            setDot(keyboardDot, getColor(R.color.status_warn));
            return;
        }
        if (!isKeyboardSelected()) {
            keyboardStatus.setText(R.string.home_keyboard_choose);
            setDot(keyboardDot, getColor(R.color.status_warn));
            return;
        }
        if (!hasMicPermission()) {
            keyboardStatus.setText(R.string.home_keyboard_no_mic);
            setDot(keyboardDot, getColor(R.color.status_warn));
            return;
        }
        keyboardStatus.setText(R.string.home_keyboard_on);
        setDot(keyboardDot, getColor(R.color.status_ok));
    }

    private void onKeyboardRowClicked() {
        if (!isKeyboardEnabled()) {
            startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
            return;
        }
        if (isKeyboardSelected() && !hasMicPermission()) {
            requestMic();
            return;
        }
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) imm.showInputMethodPicker();
    }

    private void selectTheme(int mode) {
        if (ThemePrefs.getMode(this) == mode) return;
        ThemePrefs.setMode(this, mode);
        refreshThemeSegments();
    }

    private void refreshThemeSegments() {
        int mode = ThemePrefs.getMode(this);
        styleSegment(segThemeSystem, mode != AppCompatDelegate.MODE_NIGHT_NO
                && mode != AppCompatDelegate.MODE_NIGHT_YES);
        styleSegment(segThemeLight, mode == AppCompatDelegate.MODE_NIGHT_NO);
        styleSegment(segThemeDark, mode == AppCompatDelegate.MODE_NIGHT_YES);
    }

    static void styleSegment(TextView segment, boolean selected) {
        segment.setSelected(selected);
        segment.setBackgroundResource(selected ? R.drawable.bg_segment_selected : 0);
        int textColor = MaterialColors.getColor(segment, selected
                ? com.google.android.material.R.attr.colorOnPrimaryContainer
                : com.google.android.material.R.attr.colorOnSurfaceVariant);
        segment.setTextColor(textColor);
    }

    private String versionLine() {
        try {
            String name = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
            if (getPackageName().endsWith(".debug")) {
                return name + " · " + getPackageName();
            }
            return getString(R.string.app_name) + " " + name;
        } catch (PackageManager.NameNotFoundException e) {
            return getString(R.string.app_name);
        }
    }
}
