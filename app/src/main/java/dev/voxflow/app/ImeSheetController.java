package dev.voxflow.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Full-height 232 dp inline sheet controller for:
 * - Processing mode selector ("Обработка текста": local vs server)
 * - Keyboard settings menu ("Клавиатура": mode, style, translation, Open VoxFlow)
 * - Explicit server/translation consent (3 cases with sanitized host & model, scrollable body, pinned buttons)
 * - All 10 structured error & recovery panels (speech, error, failed, moved, deferred,
 *   noModel, permission, micBusy, streamMissing, noServer)
 */
final class ImeSheetController {

    enum SheetKind {
        NONE,
        NET,
        SETTINGS,
        TOOLS,
        CONSENT,
        SPEECH,
        ERROR,
        FAILED,
        MOVED,
        DEFERRED,
        NO_MODEL,
        PERMISSION,
        MIC_BUSY,
        STREAM_MISSING,
        NO_SERVER
    }

    enum EditAction {
        HOME,
        END,
        UP,
        DOWN,
        LEFT,
        RIGHT,
        SELECT_ALL,
        COPY,
        CUT,
        PASTE,
        DELETE_WORD
    }

    enum ConsentMode {
        PROCESSING_ONLY,
        TRANSLATION_ONLY,
        PROCESSING_AND_TRANSLATION
    }

    interface Host {
        void onSheetClosed(View returnFocusTarget);
        void onSelectLocalOnly();
        void onRequestServerProcessing();
        void onOpenStylesFromSettings();
        void onOpenTranslationFromSettings();
        void onOpenNetFromSettings();
        void onOpenAppHome();
        void onOpenModels();
        void onRequestMicPermission();
        void onOpenServerConfig();
        void onConsentConfirmed(ConsentMode mode, String expectedRecipient, int styleIndex, String language);
        void onSwitchToLetters();
        void onStartNewRecording();
        void onKeepExistingText();
        void onRetryCurrentFailure();
        void onCancelDeferredCommit();
        default void onOpenToolsFromSettings() {}
        default int getOneHandedMode() { return ImeKeyboardPrefs.ONE_HAND_OFF; }
        default void onCycleOneHandedMode() {}
        default void onPasteClipboardText(String text, int editorSession) {}
        default void onEditorEditAction(EditAction action, boolean selecting, int editorSession) {}
    }

    private final Context context;
    private final FrameLayout container;
    private final View mainPanel;
    private final Host host;
    private SheetKind activeKind = SheetKind.NONE;
    private View openerView;
    private boolean editSelectMode = false;
    private boolean toolsClipboardAllowed = true;
    private boolean toolsShowingEdit = false;
    private int toolsEditorSession = -1;
    private ImeClipboardStore toolsClipboardStore;

    ImeSheetController(Context context, FrameLayout container, View mainPanel, Host host) {
        this.context = context;
        this.container = container;
        this.mainPanel = mainPanel;
        this.host = host;
    }

    boolean isOpen() {
        return activeKind != SheetKind.NONE && container.getVisibility() == View.VISIBLE;
    }

    SheetKind getActiveKind() {
        return activeKind;
    }

    void close() {
        if (activeKind == SheetKind.NONE) return;
        activeKind = SheetKind.NONE;
        container.removeAllViews();
        container.setVisibility(View.GONE);
        mainPanel.setVisibility(View.VISIBLE);
        View target = openerView;
        openerView = null;
        host.onSheetClosed(target);
    }

    void closeSilently() {
        activeKind = SheetKind.NONE;
        openerView = null;
        container.removeAllViews();
        container.setVisibility(View.GONE);
    }

    void showNetSheet(View opener) {
        showNetSheet(opener, PostProcessingSettings.isEnabled(context));
    }

    void showNetSheet(View opener, boolean netOn) {
        openBase(SheetKind.NET, opener, false);
        LinearLayout root = buildSheetFrame(context.getString(R.string.ime_sheet_net_title), 0, true);

        LinearLayout choices = new LinearLayout(context);
        choices.setOrientation(LinearLayout.VERTICAL);
        choices.addView(buildChoiceRow(R.drawable.vf_local,
                context.getString(R.string.ime_mode_local_only), !netOn, host::onSelectLocalOnly),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout.LayoutParams secondLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        secondLp.topMargin = dp(4);
        choices.addView(buildChoiceRow(R.drawable.vf_cloud,
                context.getString(R.string.ime_mode_on_server), netOn, host::onRequestServerProcessing),
                secondLp);
        root.addView(choices, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView hint = new TextView(context);
        hint.setText(R.string.ime_sheet_net_hint);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        hint.setTextColor(context.getColor(R.color.ime_text_secondary));
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.setMargins(dp(6), dp(6), dp(6), dp(2));
        root.addView(hint, hintLp);

        mount(root);
    }

    void showSettingsSheet(View opener) {
        showSettingsSheet(opener, PostProcessingSettings.isEnabled(context), VariantStore.getSelected(context));
    }

    void showSettingsSheet(View opener, boolean netOn, int selectedStyle) {
        openBase(SheetKind.SETTINGS, opener, false);
        LinearLayout root = buildSheetFrame(context.getString(R.string.ime_sheet_settings_title), 0, true);
        StyleIcon styleIcon = VariantStore.getIcon(context, selectedStyle);
        String styleName = VariantStore.getName(context, selectedStyle);
        String activeLang = (netOn && TranslationSettings.available(context))
                ? TranslationSettings.selected(context) : TranslationSettings.ORIGINAL;
        String langLabel = TranslationSettings.ENGLISH.equals(activeLang)
                ? context.getString(R.string.translation_english)
                : TranslationSettings.CHINESE.equals(activeLang)
                ? context.getString(R.string.translation_chinese)
                : context.getString(R.string.translation_none);

        int oneHand = host.getOneHandedMode();
        String oneHandValue = oneHand == ImeKeyboardPrefs.ONE_HAND_RIGHT
                ? context.getString(R.string.ime_one_hand_right)
                : oneHand == ImeKeyboardPrefs.ONE_HAND_LEFT
                ? context.getString(R.string.ime_one_hand_left)
                : context.getString(R.string.ime_one_hand_off);
        String oneHandLabel = context.getString(R.string.ime_one_hand_label) + ": " + oneHandValue;

        ScrollView scroller = new ScrollView(context);
        scroller.setFillViewport(true);
        LinearLayout list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        list.addView(buildChoiceRow(netOn ? R.drawable.vf_cloud : R.drawable.vf_local,
                context.getString(netOn ? R.string.ime_mode_server_short : R.string.ime_mode_local_only),
                false, host::onOpenNetFromSettings), fixedRowLp(0));
        list.addView(buildChoiceRow(styleIcon != null ? styleIcon.drawable : R.drawable.vf_palette,
                styleName, false, host::onOpenStylesFromSettings), fixedRowLp(3));
        list.addView(buildChoiceRow(R.drawable.vf_translate, langLabel,
                false, host::onOpenTranslationFromSettings), fixedRowLp(3));
        list.addView(buildChoiceRow(R.drawable.vf_list,
                context.getString(R.string.ime_tools_open),
                false, host::onOpenToolsFromSettings), fixedRowLp(3));
        list.addView(buildChoiceRow(R.drawable.vf_split,
                oneHandLabel,
                oneHand != ImeKeyboardPrefs.ONE_HAND_OFF,
                () -> {
                    host.onCycleOneHandedMode();
                    showSettingsSheet(opener, netOn, selectedStyle);
                }), fixedRowLp(3));
        list.addView(buildChoiceRow(R.drawable.vf_settings,
                context.getString(R.string.ime_sheet_open_app),
                false, host::onOpenAppHome), fixedRowLp(3));
        scroller.addView(list);
        root.addView(scroller, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        mount(root);
    }

    void showToolsSheet(View opener,
                        boolean clipboardAllowed,
                        boolean openEditTab,
                        ImeClipboardStore clipboardStore,
                        int editorSession) {
        openBase(SheetKind.TOOLS, opener, false);
        editSelectMode = false;
        toolsClipboardAllowed = clipboardAllowed;
        toolsShowingEdit = openEditTab || !clipboardAllowed;
        toolsEditorSession = editorSession;
        toolsClipboardStore = clipboardStore;
        renderToolsSheet(opener, clipboardAllowed, toolsShowingEdit, clipboardStore, editorSession);
    }

    void refreshToolsSheetIfOpen() {
        if (activeKind == SheetKind.TOOLS) {
            renderToolsSheet(openerView, toolsClipboardAllowed, toolsShowingEdit,
                    toolsClipboardStore, toolsEditorSession);
        }
    }

    private void renderToolsSheet(View opener,
                                  boolean clipboardAllowed,
                                  boolean showEdit,
                                  ImeClipboardStore clipboardStore,
                                  int editorSession) {
        toolsClipboardAllowed = clipboardAllowed;
        toolsShowingEdit = showEdit;
        toolsEditorSession = editorSession;
        toolsClipboardStore = clipboardStore;

        if (clipboardAllowed && !showEdit && clipboardStore != null) {
            clipboardStore.refreshFromSystem();
        }

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        root.setBackgroundColor(context.getColor(R.color.ime_panel_bg));
        root.setPadding(dp(8), dp(6), dp(8), dp(6));

        // Header tabs: [Clipboard] [Edit] ... [Close]
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
        hLp.bottomMargin = dp(6);
        root.addView(header, hLp);

        int clipCount = (clipboardAllowed && clipboardStore != null) ? clipboardStore.count() : 0;
        String clipTitle = clipCount > 0
                ? context.getString(R.string.ime_tools_tab_clipboard) + " (" + clipCount + ")"
                : context.getString(R.string.ime_tools_tab_clipboard);
        View clipTab = buildToolsTabButton(clipTitle, !showEdit, () -> {
            editSelectMode = false;
            renderToolsSheet(opener, clipboardAllowed, false, clipboardStore, editorSession);
        });
        header.addView(clipTab, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View editTab = buildToolsTabButton(context.getString(R.string.ime_tools_tab_edit), showEdit, () -> {
            renderToolsSheet(opener, clipboardAllowed, true, clipboardStore, editorSession);
        });
        LinearLayout.LayoutParams editTabLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        editTabLp.setMarginStart(dp(6));
        header.addView(editTab, editTabLp);

        View spacer = new View(context);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        ImageView closeBtn = new ImageView(context);
        closeBtn.setImageResource(R.drawable.vf_close);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        closeBtn.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.ime_text)));
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(context.getColor(R.color.ime_key_action_fill));
        closeBg.setCornerRadius(dp(8));
        closeBtn.setBackground(new RippleDrawable(
                ColorStateList.valueOf(context.getColor(R.color.ime_pressed)), closeBg, null));
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setContentDescription(context.getString(R.string.ime_sheet_close));
        Haptics.attachKeyTap(closeBtn);
        closeBtn.setOnClickListener(v -> close());
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));

        if (showEdit) {
            root.addView(buildEditGrid(opener, clipboardAllowed, clipboardStore, editorSession),
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            root.addView(buildClipboardPane(opener, clipboardAllowed, clipboardStore, editorSession),
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }

        mount(root);
    }

    private View buildToolsTabButton(String title, boolean active, Runnable onClick) {
        TextView tv = new TextView(context);
        tv.setText(title);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), 0, dp(12), 0);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setTextColor(context.getColor(active ? R.color.ime_selected : R.color.ime_text_secondary));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(context.getColor(active ? R.color.ime_selected_bg : R.color.ime_key_action_fill));
        bg.setCornerRadius(dp(9));
        if (active) {
            bg.setStroke(Math.max(1, dp(1)), context.getColor(R.color.ime_selected));
        }
        tv.setBackground(new RippleDrawable(
                ColorStateList.valueOf(context.getColor(R.color.ime_pressed)), bg, null));
        tv.setClickable(true);
        tv.setFocusable(true);
        Haptics.attachKeyTap(tv);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private View buildClipboardPane(View opener,
                                    boolean clipboardAllowed,
                                    ImeClipboardStore clipboardStore,
                                    int editorSession) {
        LinearLayout pane = new LinearLayout(context);
        pane.setOrientation(LinearLayout.VERTICAL);

        if (!clipboardAllowed || clipboardStore == null) {
            TextView msg = new TextView(context);
            msg.setText(R.string.ime_tools_clip_hidden_password);
            msg.setGravity(Gravity.CENTER);
            msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            msg.setTextColor(context.getColor(R.color.ime_text_secondary));
            pane.addView(msg, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            return pane;
        }

        java.util.List<ImeClipboardStore.Entry> entries = clipboardStore.listEntries();

        if (entries.isEmpty()) {
            TextView empty = new TextView(context);
            empty.setText(R.string.ime_tools_clip_empty);
            empty.setGravity(Gravity.CENTER);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            empty.setTextColor(context.getColor(R.color.ime_text_secondary));
            pane.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            ScrollView scroller = new ScrollView(context);
            scroller.setFillViewport(true);
            LinearLayout list = new LinearLayout(context);
            list.setOrientation(LinearLayout.VERTICAL);
            for (int i = 0; i < entries.size(); i++) {
                final ImeClipboardStore.Entry entry = entries.get(i);
                LinearLayout row = new LinearLayout(context);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(10), dp(6), dp(6), dp(6));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(context.getColor(R.color.ime_key_letter_fill));
                bg.setCornerRadius(dp(9));
                if (entry.pinned) {
                    bg.setStroke(Math.max(1, dp(1)), context.getColor(R.color.ime_selected));
                }
                row.setBackground(new RippleDrawable(
                        ColorStateList.valueOf(context.getColor(R.color.ime_pressed)), bg, null));
                row.setClickable(true);
                row.setFocusable(true);
                Haptics.attachKeyTap(row);
                row.setOnClickListener(v -> host.onPasteClipboardText(entry.text, editorSession));

                TextView label = new TextView(context);
                label.setText(entry.text.replace('\n', ' '));
                label.setMaxLines(1);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                label.setTextColor(context.getColor(R.color.ime_text));
                row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView pinBtn = new TextView(context);
                pinBtn.setText(entry.pinned ? "📌" : "☆");
                pinBtn.setGravity(Gravity.CENTER);
                pinBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                pinBtn.setTextColor(context.getColor(entry.pinned ? R.color.ime_selected : R.color.ime_text_secondary));
                pinBtn.setContentDescription(context.getString(
                        entry.pinned ? R.string.ime_tools_clip_unpin : R.string.ime_tools_clip_pin));
                pinBtn.setClickable(true);
                pinBtn.setFocusable(true);
                Haptics.attachKeyTap(pinBtn);
                pinBtn.setOnClickListener(v -> {
                    clipboardStore.togglePin(entry.text);
                    renderToolsSheet(opener, true, false, clipboardStore, editorSession);
                });
                row.addView(pinBtn, new LinearLayout.LayoutParams(dp(34), dp(32)));

                TextView delBtn = new TextView(context);
                delBtn.setText("✕");
                delBtn.setGravity(Gravity.CENTER);
                delBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                delBtn.setTextColor(context.getColor(R.color.ime_text_secondary));
                delBtn.setContentDescription(context.getString(R.string.ime_tools_clip_delete));
                delBtn.setClickable(true);
                delBtn.setFocusable(true);
                Haptics.attachKeyTap(delBtn);
                delBtn.setOnClickListener(v -> {
                    clipboardStore.remove(entry.text);
                    renderToolsSheet(opener, true, false, clipboardStore, editorSession);
                });
                row.addView(delBtn, new LinearLayout.LayoutParams(dp(30), dp(32)));

                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) rLp.topMargin = dp(4);
                list.addView(row, rLp);
            }
            scroller.addView(list);
            pane.addView(scroller, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }

        // Footer: privacy note + clear unpinned
        LinearLayout footer = new LinearLayout(context);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fLp.topMargin = dp(4);
        pane.addView(footer, fLp);

        TextView privacy = new TextView(context);
        privacy.setText(R.string.ime_tools_clip_privacy);
        privacy.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        privacy.setTextColor(context.getColor(R.color.ime_text_secondary));
        footer.addView(privacy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView clearBtn = new TextView(context);
        clearBtn.setText(R.string.ime_tools_clip_clear);
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        clearBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        clearBtn.setTextColor(context.getColor(R.color.ime_selected));
        clearBtn.setPadding(dp(8), dp(4), dp(4), dp(4));
        clearBtn.setClickable(true);
        clearBtn.setFocusable(true);
        Haptics.attachKeyTap(clearBtn);
        clearBtn.setOnClickListener(v -> {
            clipboardStore.clearUnpinned();
            renderToolsSheet(opener, true, false, clipboardStore, editorSession);
        });
        footer.addView(clearBtn);

        return pane;
    }

    private View buildEditGrid(View opener,
                               boolean clipboardAllowed,
                               ImeClipboardStore clipboardStore,
                               int editorSession) {
        LinearLayout grid = new LinearLayout(context);
        grid.setOrientation(LinearLayout.VERTICAL);
        int gap = dp(5);

        // Row 1: [Home] [Up] [End] [Select All]
        LinearLayout r1 = editRow(0);
        r1.addView(editKey(context.getString(R.string.ime_edit_home), false, false, true,
                () -> host.onEditorEditAction(EditAction.HOME, editSelectMode, editorSession)), editCellLp(0, 1f));
        r1.addView(editKey("↑", true, false, true,
                () -> host.onEditorEditAction(EditAction.UP, editSelectMode, editorSession)), editCellLp(gap, 1f));
        r1.addView(editKey(context.getString(R.string.ime_edit_end), false, false, true,
                () -> host.onEditorEditAction(EditAction.END, editSelectMode, editorSession)), editCellLp(gap, 1f));
        r1.addView(editKey(context.getString(R.string.ime_edit_select_all), false, false, true,
                () -> host.onEditorEditAction(EditAction.SELECT_ALL, false, editorSession)), editCellLp(gap, 1.15f));
        grid.addView(r1, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Row 2: [Left] [Select toggle] [Right] [Copy]
        LinearLayout r2 = editRow(gap);
        r2.addView(editKey("←", true, false, true,
                () -> host.onEditorEditAction(EditAction.LEFT, editSelectMode, editorSession)), editCellLp(0, 1f));
        r2.addView(editKey(context.getString(R.string.ime_edit_select), false, editSelectMode, true, () -> {
            editSelectMode = !editSelectMode;
            renderToolsSheet(opener, clipboardAllowed, true, clipboardStore, editorSession);
        }), editCellLp(gap, 1f));
        r2.addView(editKey("→", true, false, true,
                () -> host.onEditorEditAction(EditAction.RIGHT, editSelectMode, editorSession)), editCellLp(gap, 1f));
        r2.addView(editKey(context.getString(R.string.ime_edit_copy), false, false, clipboardAllowed,
                () -> host.onEditorEditAction(EditAction.COPY, false, editorSession)), editCellLp(gap, 1.15f));
        grid.addView(r2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Row 3: [Cut] [Down] [Delete Word] [Paste]
        LinearLayout r3 = editRow(gap);
        r3.addView(editKey(context.getString(R.string.ime_edit_cut), false, false, clipboardAllowed,
                () -> host.onEditorEditAction(EditAction.CUT, false, editorSession)), editCellLp(0, 1f));
        r3.addView(editKey("↓", true, false, true,
                () -> host.onEditorEditAction(EditAction.DOWN, editSelectMode, editorSession)), editCellLp(gap, 1f));
        r3.addView(editKey("⌫ " + context.getString(R.string.ime_edit_word_del), false, false, true,
                () -> host.onEditorEditAction(EditAction.DELETE_WORD, false, editorSession)), editCellLp(gap, 1f));
        r3.addView(editKey(context.getString(R.string.ime_edit_paste), false, clipboardAllowed, clipboardAllowed,
                () -> host.onEditorEditAction(EditAction.PASTE, false, editorSession)), editCellLp(gap, 1.15f));
        grid.addView(r3, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return grid;
    }

    private LinearLayout editRow(int topMarginPx) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false);
        if (topMarginPx > 0) {
            row.setPadding(0, topMarginPx, 0, 0);
        }
        return row;
    }

    private LinearLayout.LayoutParams editCellLp(int marginStartPx, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight);
        if (marginStartPx > 0) lp.setMarginStart(marginStartPx);
        return lp;
    }

    private View editKey(String label, boolean arrow, boolean highlighted, boolean enabled, Runnable onClick) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(4), 0, dp(4), 0);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, arrow ? 20f : 13f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        int fill = context.getColor(highlighted ? R.color.ime_selected_bg
                : (arrow ? R.color.ime_key_letter_fill : R.color.ime_key_action_fill));
        int fg = context.getColor(highlighted ? R.color.ime_selected : R.color.ime_text);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(10));
        if (highlighted) {
            bg.setStroke(Math.max(1, dp(1)), context.getColor(R.color.ime_selected));
        }
        tv.setBackground(new RippleDrawable(
                ColorStateList.valueOf(context.getColor(R.color.ime_pressed)), bg, null));
        tv.setTextColor(fg);
        tv.setEnabled(enabled);
        tv.setAlpha(enabled ? 1f : 0.38f);
        tv.setClickable(enabled);
        tv.setFocusable(enabled);
        if (enabled) {
            Haptics.attachKeyTap(tv);
            tv.setOnClickListener(v -> onClick.run());
        }
        return tv;
    }

    private LinearLayout.LayoutParams fixedRowLp(int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        if (topMarginDp > 0) lp.topMargin = dp(topMarginDp);
        return lp;
    }

    void showConsentSheet(View opener, ConsentMode mode, int pendingStyle, String pendingLanguage) {
        String hostName = PostProcessingSettings.displayHost(context);
        String modelName = PostProcessingSettings.getModel(context);
        String expectedRecipient = PostProcessingSettings.recipientKey(context);
        if (expectedRecipient.isEmpty()) {
            showIssueSheet(SheetKind.NO_SERVER, opener, null);
            return;
        }
        openBase(SheetKind.CONSENT, opener, false);

        String langAcc = TranslationSettings.CHINESE.equals(pendingLanguage)
                ? context.getString(R.string.ime_lang_acc_zh)
                : context.getString(R.string.ime_lang_acc_en);
        String title;
        int bodyRes;
        if (mode == ConsentMode.PROCESSING_ONLY) {
            title = context.getString(R.string.ime_consent_processing_title);
            bodyRes = R.string.ime_consent_body_processing;
        } else if (mode == ConsentMode.TRANSLATION_ONLY) {
            title = context.getString(R.string.ime_consent_translation_title, langAcc);
            bodyRes = R.string.ime_consent_body_translation;
        } else {
            title = context.getString(R.string.ime_consent_both_title, langAcc);
            bodyRes = R.string.ime_consent_body_both;
        }

        LinearLayout root = buildSheetFrame(title, 0, false);

        ScrollView scroller = new ScrollView(context);
        scroller.setFillViewport(true);
        LinearLayout bodyCol = new LinearLayout(context);
        bodyCol.setOrientation(LinearLayout.VERTICAL);
        bodyCol.setPadding(dp(5), dp(2), dp(5), dp(6));

        TextView recipientView = new TextView(context);
        recipientView.setText(context.getString(R.string.ime_consent_recipient, hostName, modelName));
        recipientView.setTextColor(context.getColor(R.color.ime_text));
        recipientView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        recipientView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        bodyCol.addView(recipientView);

        TextView bodyView = new TextView(context);
        bodyView.setText(bodyRes);
        bodyView.setTextColor(context.getColor(R.color.ime_text_secondary));
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        bodyView.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(4);
        bodyCol.addView(bodyView, bLp);

        scroller.addView(bodyCol);
        root.addView(scroller, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout answers = buildAnswerBar(
                context.getString(R.string.ime_cancel), 0, this::close,
                context.getString(R.string.ime_consent_enable), 0,
                () -> host.onConsentConfirmed(mode, expectedRecipient, pendingStyle, pendingLanguage));
        root.addView(answers);
        mount(root);
    }

    void showIssueSheet(SheetKind kind, View opener, String customReason) {
        openBase(kind, opener, true);
        int headerIcon = kind == SheetKind.DEFERRED ? R.drawable.vf_history : R.drawable.vf_warn;
        String title;
        String body;
        String leftText = null;
        Runnable leftAction = null;
        String rightText = null;
        int rightIcon = 0;
        Runnable rightAction = null;

        switch (kind) {
            case SPEECH:
                title = context.getString(R.string.ime_err_speech_title);
                body = context.getString(R.string.ime_err_speech_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_record);
                rightIcon = R.drawable.vf_record;
                rightAction = host::onStartNewRecording;
                break;
            case ERROR:
                title = customReason != null && !customReason.isEmpty()
                        ? customReason : context.getString(R.string.ime_err_server_title);
                body = context.getString(R.string.ime_err_server_body);
                leftText = context.getString(R.string.ime_btn_keep);
                leftAction = host::onKeepExistingText;
                rightText = context.getString(R.string.ime_btn_retry);
                rightIcon = R.drawable.vf_refresh;
                rightAction = host::onRetryCurrentFailure;
                break;
            case FAILED:
                title = context.getString(R.string.ime_err_translate_title);
                body = context.getString(R.string.ime_err_translate_body);
                leftText = context.getString(R.string.ime_btn_keep);
                leftAction = host::onKeepExistingText;
                rightText = context.getString(R.string.ime_btn_retry);
                rightIcon = R.drawable.vf_refresh;
                rightAction = host::onRetryCurrentFailure;
                break;
            case MOVED:
                title = context.getString(R.string.ime_err_moved_title);
                body = context.getString(R.string.ime_err_moved_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_record);
                rightIcon = R.drawable.vf_record;
                rightAction = host::onStartNewRecording;
                break;
            case DEFERRED:
                title = context.getString(R.string.ime_err_deferred_title);
                body = context.getString(R.string.ime_err_deferred_body);
                leftText = context.getString(R.string.ime_cancel);
                leftAction = host::onCancelDeferredCommit;
                break;
            case NO_MODEL:
                title = context.getString(R.string.ime_err_no_model_title);
                body = context.getString(R.string.ime_err_no_model_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_to_models);
                rightAction = host::onOpenModels;
                break;
            case PERMISSION:
                title = context.getString(R.string.ime_err_permission_title);
                body = context.getString(R.string.ime_err_permission_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_allow_mic);
                rightAction = host::onRequestMicPermission;
                break;
            case MIC_BUSY:
                title = context.getString(R.string.ime_err_mic_busy_title);
                body = context.getString(R.string.ime_err_mic_busy_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_retry);
                rightAction = host::onStartNewRecording;
                break;
            case STREAM_MISSING:
                title = context.getString(R.string.ime_err_stream_missing_title);
                body = context.getString(R.string.ime_err_stream_missing_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_to_models);
                rightAction = host::onOpenModels;
                break;
            case NO_SERVER:
            default:
                title = context.getString(R.string.ime_err_no_server_title);
                body = context.getString(R.string.ime_err_no_server_body);
                leftText = context.getString(R.string.ime_btn_local);
                leftAction = host::onSelectLocalOnly;
                rightText = context.getString(R.string.ime_btn_configure);
                rightAction = host::onOpenServerConfig;
                break;
        }

        LinearLayout root = buildSheetFrame(title, headerIcon, false);
        ScrollView scroller = new ScrollView(context);
        scroller.setFillViewport(true);
        TextView bodyView = new TextView(context);
        bodyView.setText(body);
        bodyView.setTextColor(context.getColor(R.color.ime_text_secondary));
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        bodyView.setLineSpacing(dp(2), 1f);
        bodyView.setPadding(dp(6), dp(6), dp(6), dp(8));
        scroller.addView(bodyView);
        root.addView(scroller, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(buildAnswerBar(leftText, 0, leftAction, rightText, rightIcon, rightAction));
        mount(root);
    }

    private void openBase(SheetKind kind, View opener, boolean problemPadding) {
        this.activeKind = kind;
        this.openerView = opener;
        int widthPx = container.getWidth() > 0 ? container.getWidth()
                : context.getResources().getDisplayMetrics().widthPixels;
        boolean wide = widthPx >= dp(600);
        int hPad = dp(wide ? (problemPadding ? 56 : 60) : (problemPadding ? 12 : 10));
        int topPad = dp(problemPadding ? 16 : 7);
        int botPad = dp(problemPadding ? 14 : 10);
        container.setPadding(hPad, topPad, hPad, botPad);
    }

    private void mount(LinearLayout root) {
        container.removeAllViews();
        container.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mainPanel.setVisibility(View.INVISIBLE);
        container.setVisibility(View.VISIBLE);
        if (root.getChildCount() > 0) {
            root.getChildAt(0).sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
        }
    }

    private LinearLayout buildSheetFrame(String title, int leadingIconRes, boolean showClose) {
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(dp(40));

        if (leadingIconRes != 0) {
            ImageView iv = new ImageView(context);
            iv.setImageResource(leadingIconRes);
            iv.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.ime_warning)));
            iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(22), dp(22));
            ivLp.setMarginEnd(dp(10));
            header.addView(iv, ivLp);
        }

        TextView tv = new TextView(context);
        tv.setText(title);
        tv.setTextColor(context.getColor(R.color.ime_text));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (leadingIconRes == 0) tvLp.setMarginStart(dp(5));
        header.addView(tv, tvLp);

        if (showClose) {
            ImageView close = new ImageView(context);
            close.setImageResource(R.drawable.vf_close);
            close.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.ime_text)));
            close.setPadding(dp(9), dp(9), dp(9), dp(9));
            close.setClickable(true);
            close.setFocusable(true);
            close.setContentDescription(context.getString(R.string.ime_sheet_close));
            Haptics.attachKeyTap(close);
            close.setOnClickListener(v -> close());
            header.addView(close, new LinearLayout.LayoutParams(dp(40), dp(40)));
        }

        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return root;
    }

    private View buildChoiceRow(int iconRes, String label, boolean selected, Runnable onClick) {
        int bgColor = context.getColor(selected ? R.color.ime_selected_bg : R.color.ime_key_action_fill);
        int inkColor = context.getColor(selected ? R.color.ime_selected : R.color.ime_text);
        int ripple = context.getColor(R.color.ime_pressed);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(6), dp(14), dp(6));
        row.setClickable(true);
        row.setFocusable(true);
        row.setSelected(selected);

        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(selected ? bgColor : Color.TRANSPARENT);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(12));
        mask.setColor(Color.WHITE);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), selected ? bg : null, mask));

        ImageView iv = new ImageView(context);
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(inkColor));
        iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        ivLp.setMarginEnd(dp(12));
        row.addView(iv, ivLp);

        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setTextColor(inkColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (selected) {
            ImageView tick = new ImageView(context);
            tick.setImageResource(R.drawable.vf_check);
            tick.setImageTintList(ColorStateList.valueOf(inkColor));
            tick.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(tick, new LinearLayout.LayoutParams(dp(18), dp(18)));
        }

        row.setContentDescription(label);
        Haptics.attachKeyTap(row);
        row.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        return row;
    }

    private LinearLayout buildAnswerBar(String leftText, int leftIcon, Runnable leftAction,
                                        String rightText, int rightIcon, Runnable rightAction) {
        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = dp(6);
        bar.setLayoutParams(barLp);

        if (leftText != null) {
            bar.addView(buildActionButton(leftText, leftIcon, false, leftAction),
                    new LinearLayout.LayoutParams(0, dp(46), 1f));
        }
        if (rightText != null) {
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
            if (leftText != null) rLp.setMarginStart(dp(8));
            bar.addView(buildActionButton(rightText, rightIcon, true, rightAction), rLp);
        }
        return bar;
    }

    private View buildActionButton(String text, int iconRes, boolean accent, Runnable onClick) {
        int fill = context.getColor(accent ? R.color.ime_accent : R.color.ime_key_action_fill);
        int fg = context.getColor(accent ? R.color.ime_on_accent : R.color.ime_text);
        int outline = context.getColor(R.color.ime_accent_outline);
        int ripple = context.getColor(R.color.ime_pressed);

        LinearLayout btn = new LinearLayout(context);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(8), 0, dp(8), 0);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setContentDescription(text);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(12));
        if (accent && Color.alpha(outline) > 0) {
            bg.setStroke(dp(1), outline);
        }
        btn.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), bg, null));

        if (iconRes != 0) {
            ImageView iv = new ImageView(context);
            iv.setImageResource(iconRes);
            iv.setImageTintList(ColorStateList.valueOf(fg));
            iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(19), dp(19));
            ivLp.setMarginEnd(dp(6));
            btn.addView(iv, ivLp);
        }

        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        btn.addView(tv);

        Haptics.attachKeyTap(btn);
        btn.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        return btn;
    }

    private LinearLayout.LayoutParams rowWeightLp(int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        if (topMarginDp > 0) lp.topMargin = dp(topMarginDp);
        return lp;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
