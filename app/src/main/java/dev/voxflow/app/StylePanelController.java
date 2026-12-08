package dev.voxflow.app;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;

/**
 * Variant picker panel shown inside the keyboard above the unified bottom bar.
 *
 * <p>The host owns the surrounding state: when the panel may open and what
 * happens after it closes. This class binds the views, paints the selection
 * and stores the chosen variant.
 */
final class StylePanelController {

    /** What the host does when the panel asks for it. */
    interface Listener {
        /** The processing switch was flipped. */
        void onProcessingChanged();

        /** "Configure variants" asks for the app settings. */
        void onEditRequested();

        /** The panel was closed by the back arrow or by choosing a variant. */
        void onClosed();
    }

    private final Context context;
    private final View panel;
    private final View mainPanel;
    private final Listener listener;

    private final LinearLayout[] tiles;
    private final TextView[] labels;
    private final TextView[] names;
    private final ImeSwitch processingSwitch;
    private final TextView switchLabel;
    /** True while a dictation is running and the switch may not change. */
    private boolean processingLocked;

    StylePanelController(Context context, View root, View mainPanel, Listener listener) {
        this.context = context;
        this.listener = listener;
        this.mainPanel = mainPanel;
        this.panel = root.findViewById(R.id.ime_panel_style);

        tiles = new LinearLayout[]{
                panel.findViewById(R.id.ime_variant_1),
                panel.findViewById(R.id.ime_variant_2),
                panel.findViewById(R.id.ime_variant_3),
                panel.findViewById(R.id.ime_variant_4)
        };
        labels = new TextView[]{
                panel.findViewById(R.id.ime_variant_1_label),
                panel.findViewById(R.id.ime_variant_2_label),
                panel.findViewById(R.id.ime_variant_3_label),
                panel.findViewById(R.id.ime_variant_4_label)
        };
        names = new TextView[]{
                panel.findViewById(R.id.ime_variant_1_name),
                panel.findViewById(R.id.ime_variant_2_name),
                panel.findViewById(R.id.ime_variant_3_name),
                panel.findViewById(R.id.ime_variant_4_name)
        };
        processingSwitch = panel.findViewById(R.id.ime_style_switch);
        switchLabel = panel.findViewById(R.id.ime_style_switch_label);

        for (int i = 0; i < tiles.length; i++) {
            final int index = i;
            tiles[i].setOnClickListener(v -> applyVariant(index));
        }
        panel.findViewById(R.id.ime_style_back).setOnClickListener(v -> close());
        panel.findViewById(R.id.ime_style_edit)
                .setOnClickListener(v -> listener.onEditRequested());

        // Paint the stored state before the switch listener is attached: the
        // first setChecked would otherwise report a change the host did not ask
        // for and would rewrite the setting during construction.
        refresh();
        processingSwitch.setOnCheckedChangeListener((button, checked) -> {
            PostProcessingSettings.setEnabled(context, checked);
            refresh();
            listener.onProcessingChanged();
        });

        installTouchTargets();
    }

    boolean isOpen() {
        return panel.getVisibility() == View.VISIBLE;
    }

    /**
     * Locks the processing switch while a capture is running. The request uses
     * the settings frozen at the start of the dictation, so letting the switch
     * move would show a state that is not the one being used.
     */
    void setProcessingLocked(boolean locked) {
        if (processingLocked == locked) return;
        processingLocked = locked;
        refresh();
    }

    /** Shows the variant panel in place of the host panel. */
    void open() {
        refresh();
        // The invisible main panel still measures the natural height for this host.
        mainPanel.setVisibility(View.INVISIBLE);
        mainPanel.jumpDrawablesToCurrentState();
        panel.setVisibility(View.VISIBLE);
        panel.jumpDrawablesToCurrentState();
    }

    /** Returns to the host panel; does nothing when the panel is already closed. */
    void close() {
        if (!isOpen()) return;
        panel.setVisibility(View.GONE);
        panel.jumpDrawablesToCurrentState();
        mainPanel.setVisibility(View.VISIBLE);
        mainPanel.jumpDrawablesToCurrentState();
        listener.onClosed();
    }

    /** Repaints the tiles, the switch and the label for the stored state. */
    void refresh() {
        boolean enabled = PostProcessingSettings.isEnabled(context);
        int current = VariantStore.getSelected(context);
        processingSwitch.setChecked(enabled);
        processingSwitch.setEnabled(!processingLocked);
        processingSwitch.setAlpha(processingLocked ? 0.6f : 1f);
        switchLabel.setAlpha(processingLocked ? 0.6f : 1f);
        processingSwitch.setContentDescription(context.getString(processingLocked
                ? R.string.ime_style_processing_locked
                : R.string.ime_style_processing));
        // Selection is a container/on-container pair, not lime text on a light
        // tile: lime is a fill color and has no readable contrast as text.
        int selectedFill = MaterialColors.getColor(processingSwitch,
                com.google.android.material.R.attr.colorPrimaryContainer, 0xFFEAF3CF);
        int selectedInk = MaterialColors.getColor(processingSwitch,
                com.google.android.material.R.attr.colorOnPrimaryContainer, 0xFF2A3600);
        int outlineVariant = MaterialColors.getColor(processingSwitch,
                com.google.android.material.R.attr.colorOutlineVariant, 0xFFDADBD2);
        int onSurface = MaterialColors.getColor(processingSwitch,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int tileFill = MaterialColors.getColor(processingSwitch,
                com.google.android.material.R.attr.colorSurfaceContainerLow, 0xFFFCFCF7);
        for (int i = 0; i < tiles.length; i++) {
            boolean selected = enabled && i == current;
            GradientDrawable background = new GradientDrawable();
            background.setCornerRadius(dp(14));
            // Only unselected tiles get a border: the selected one is told
            // apart by its container fill.
            if (!selected) background.setStroke((int) dp(1), outlineVariant);
            background.setColor(selected ? selectedFill : tileFill);
            tiles[i].setBackground(background);
            // While a capture runs the switch is locked, so the selection must
            // not move either: the request already uses the settings frozen at
            // its start, and a tile tap would suggest otherwise.
            tiles[i].setEnabled(!processingLocked);
            tiles[i].setAlpha(processingLocked ? 0.6f : 1f);
            String name = VariantStore.getName(context, i);
            labels[i].setText(VariantStore.shortLabel(context, i));
            labels[i].setTextColor(selected ? selectedInk : onSurface);
            labels[i].setAlpha(enabled ? 1f : 0.55f);
            names[i].setText(name);
            names[i].setTextColor(selected ? selectedInk : onSurface);
            names[i].setAlpha(enabled ? 1f : 0.55f);
            tiles[i].setContentDescription(name);
        }
        // At large system fonts the title, the label and the switch leave no
        // room for a visible word, so hide it and let the switch keep its
        // content description.
        boolean roomForLabel = context.getResources().getConfiguration().fontScale < 1.15f;
        switchLabel.setVisibility(roomForLabel ? View.VISIBLE : View.GONE);
    }

    private void applyVariant(int index) {
        // The switch is locked during a capture; the selection belongs to the
        // next dictation and must not change behind a locked switch.
        if (processingLocked) return;
        VariantStore.setSelected(context, index);
        // While a capture runs the switch is locked, and the request uses the
        // settings frozen at its start. A tile must not turn processing on
        // behind the locked switch and suggest the running dictation uses it.
        if (!processingLocked) PostProcessingSettings.setEnabled(context, true);
        refresh();
        close();
    }

    /** Expands the small controls to a 44 dp touch target. */
    private void installTouchTargets() {
        TouchDelegateGroup group = new TouchDelegateGroup(panel);
        group.add((ViewGroup) panel, panel.findViewById(R.id.ime_style_back), 44);
        group.add((ViewGroup) panel, panel.findViewById(R.id.ime_style_edit), 44);
        group.add((ViewGroup) panel, processingSwitch, 44);
        group.install(panel);
    }

    private int dp(float value) {
        return (int) (value * context.getResources().getDisplayMetrics().density);
    }
}
