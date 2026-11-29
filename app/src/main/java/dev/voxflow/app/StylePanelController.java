package dev.voxflow.app;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;

/**
 * Shared style panel: the keyboard and the system recognition window show the
 * same tiles, the same processing switch and the same selection colors.
 *
 * <p>The host owns the surrounding state: when the panel may open and what
 * happens after it closes. This class binds the views, paints the selection
 * and stores the chosen style, so the two surfaces cannot drift apart.
 */
final class StylePanelController {

    /** What the host does when the panel asks for it. */
    interface Listener {
        /** The processing switch was flipped. */
        void onProcessingChanged();

        /** The pencil next to the title asks for the app settings. */
        void onEditRequested();

        /** The panel was closed by the back arrow or by choosing a style. */
        void onClosed();
    }

    private final Context context;
    private final View panel;
    private final View mainPanel;
    private final Listener listener;

    private final LinearLayout[] tiles;
    private final TextView[] names;
    private final TextView[] hints;
    private final ImageView[] checks;
    private final String[] styles;
    private final ImeSwitch processingSwitch;
    private final TextView switchLabel;

    StylePanelController(Context context, View root, View mainPanel, Listener listener) {
        this.context = context;
        this.listener = listener;
        this.mainPanel = mainPanel;
        this.panel = root.findViewById(R.id.ime_panel_style);

        tiles = new LinearLayout[]{
                panel.findViewById(R.id.ime_style_neutral),
                panel.findViewById(R.id.ime_style_polite),
                panel.findViewById(R.id.ime_style_ironic),
                panel.findViewById(R.id.ime_style_humorous)
        };
        names = new TextView[]{
                panel.findViewById(R.id.ime_style_neutral_name),
                panel.findViewById(R.id.ime_style_polite_name),
                panel.findViewById(R.id.ime_style_ironic_name),
                panel.findViewById(R.id.ime_style_humorous_name)
        };
        hints = new TextView[]{
                panel.findViewById(R.id.ime_style_neutral_hint),
                panel.findViewById(R.id.ime_style_polite_hint),
                panel.findViewById(R.id.ime_style_ironic_hint),
                panel.findViewById(R.id.ime_style_humorous_hint)
        };
        checks = new ImageView[]{
                panel.findViewById(R.id.ime_style_neutral_check),
                panel.findViewById(R.id.ime_style_polite_check),
                panel.findViewById(R.id.ime_style_ironic_check),
                panel.findViewById(R.id.ime_style_humorous_check)
        };
        styles = new String[]{
                PostProcessingSettings.STYLE_NEUTRAL,
                PostProcessingSettings.STYLE_POLITE,
                PostProcessingSettings.STYLE_IRONIC,
                PostProcessingSettings.STYLE_HUMOROUS
        };
        processingSwitch = panel.findViewById(R.id.ime_style_switch);
        switchLabel = panel.findViewById(R.id.ime_style_switch_label);

        for (int i = 0; i < tiles.length; i++) {
            final int index = i;
            tiles[i].setOnClickListener(v -> applyStyle(styles[index]));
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

    /** Shows the style panel in place of the host panel. */
    void open() {
        refresh();
        mainPanel.setVisibility(View.GONE);
        panel.setVisibility(View.VISIBLE);
    }

    /** Returns to the host panel; does nothing when the panel is already closed. */
    void close() {
        if (!isOpen()) return;
        panel.setVisibility(View.GONE);
        mainPanel.setVisibility(View.VISIBLE);
        listener.onClosed();
    }

    /** Repaints the tiles, the switch and the label for the stored state. */
    void refresh() {
        boolean enabled = PostProcessingSettings.isEnabled(context);
        String current = PostProcessingSettings.getStyle(context);
        processingSwitch.setChecked(enabled);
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
        int onSurfaceVariant = MaterialColors.getColor(processingSwitch,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int tileFill = MaterialColors.getColor(processingSwitch,
                com.google.android.material.R.attr.colorSurfaceContainerLow, 0xFFFCFCF7);
        for (int i = 0; i < tiles.length; i++) {
            boolean selected = enabled && styles[i].equals(current);
            GradientDrawable background = new GradientDrawable();
            background.setCornerRadius((int) dp(12));
            // Only unselected tiles get a border: the selected one is told
            // apart by its container fill, and an outline on top of the fill
            // was the stray line the panel used to show.
            if (!selected) background.setStroke((int) dp(1), outlineVariant);
            background.setColor(selected ? selectedFill : tileFill);
            tiles[i].setBackground(background);
            tiles[i].setAlpha(enabled ? 1f : 0.55f);
            names[i].setTextColor(selected ? selectedInk : onSurface);
            hints[i].setTextColor(selected ? selectedInk : onSurfaceVariant);
            checks[i].setVisibility(selected ? View.VISIBLE : View.GONE);
            checks[i].setImageTintList(android.content.res.ColorStateList.valueOf(selectedInk));
        }
        // At large system fonts the title, the edit icon and the switch leave
        // no room for a visible label, so hide the word and let the switch keep
        // its content description.
        boolean roomForLabel = context.getResources().getConfiguration().fontScale < 1.15f;
        switchLabel.setVisibility(roomForLabel ? View.VISIBLE : View.GONE);
    }

    private void applyStyle(String style) {
        PostProcessingSettings.setStyle(context, style);
        PostProcessingSettings.setEnabled(context, true);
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

    private float dp(float value) {
        return value * context.getResources().getDisplayMetrics().density;
    }
}
