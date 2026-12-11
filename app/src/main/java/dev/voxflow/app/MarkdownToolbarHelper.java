package dev.voxflow.app;

import android.view.View;
import android.widget.EditText;

/** Wires the reusable {@code view_markdown_toolbar} chips to an {@link EditText}. */
final class MarkdownToolbarHelper {
    private MarkdownToolbarHelper() {}

    static void bind(View toolbarRoot, EditText target) {
        if (toolbarRoot == null || target == null) return;
        wire(toolbarRoot, R.id.btn_md_h2, target, JournalMarkdownFormatter.FormatAction.H2);
        wire(toolbarRoot, R.id.btn_md_bold, target, JournalMarkdownFormatter.FormatAction.BOLD);
        wire(toolbarRoot, R.id.btn_md_italic, target, JournalMarkdownFormatter.FormatAction.ITALIC);
        wire(toolbarRoot, R.id.btn_md_check, target, JournalMarkdownFormatter.FormatAction.CHECKLIST);
        wire(toolbarRoot, R.id.btn_md_bullet, target, JournalMarkdownFormatter.FormatAction.BULLET);
        wire(toolbarRoot, R.id.btn_md_quote, target, JournalMarkdownFormatter.FormatAction.QUOTE);
        wire(toolbarRoot, R.id.btn_md_code, target, JournalMarkdownFormatter.FormatAction.CODE);
        wire(toolbarRoot, R.id.btn_md_strike, target, JournalMarkdownFormatter.FormatAction.STRIKE);
    }

    private static void wire(View root, int id, EditText target, JournalMarkdownFormatter.FormatAction action) {
        View btn = root.findViewById(id);
        if (btn != null) {
            btn.setOnClickListener(v -> {
                target.requestFocus();
                VoxFlowMarkdown.applyFormatToEditText(target, action);
            });
        }
    }
}
