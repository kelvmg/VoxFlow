package dev.voxflow.app;

import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.PopupMenu;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Wires the compact {@code view_markdown_toolbar} (Undo/Redo, quick formatting chips,
 * and "Aa" menu with all 8 Markdown formats) to an {@link EditText}.
 */
final class MarkdownToolbarHelper {
    private static final int MAX_HISTORY = 40;

    private MarkdownToolbarHelper() {}

    static void bind(View toolbarRoot, EditText target) {
        if (toolbarRoot == null || target == null) return;

        final Deque<String> undoStack = new ArrayDeque<>();
        final Deque<String> redoStack = new ArrayDeque<>();
        final String[] lastSnapshot = { target.getText() == null ? "" : target.getText().toString() };
        final boolean[] applyingHistory = { false };

        View undoBtn = toolbarRoot.findViewById(R.id.btn_md_undo);
        View redoBtn = toolbarRoot.findViewById(R.id.btn_md_redo);

        Runnable syncHistoryButtons = () -> {
            if (undoBtn != null) {
                boolean canUndo = !undoStack.isEmpty();
                undoBtn.setEnabled(canUndo);
                undoBtn.setAlpha(canUndo ? 1f : 0.38f);
            }
            if (redoBtn != null) {
                boolean canRedo = !redoStack.isEmpty();
                redoBtn.setEnabled(canRedo);
                redoBtn.setAlpha(canRedo ? 1f : 0.38f);
            }
        };
        syncHistoryButtons.run();

        target.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (applyingHistory[0]) return;
                String current = s == null ? "" : s.toString();
                if (!current.equals(lastSnapshot[0])) {
                    if (undoStack.size() >= MAX_HISTORY) undoStack.removeLast();
                    undoStack.push(lastSnapshot[0]);
                    redoStack.clear();
                    lastSnapshot[0] = current;
                    syncHistoryButtons.run();
                }
            }
        });

        if (undoBtn != null) {
            undoBtn.setOnClickListener(v -> {
                if (undoStack.isEmpty()) return;
                Haptics.keyTap(v);
                String prev = undoStack.pop();
                String cur = target.getText() == null ? "" : target.getText().toString();
                redoStack.push(cur);
                applyingHistory[0] = true;
                try {
                    target.setText(prev);
                    target.setSelection(prev.length());
                    lastSnapshot[0] = prev;
                } finally {
                    applyingHistory[0] = false;
                }
                syncHistoryButtons.run();
            });
        }

        if (redoBtn != null) {
            redoBtn.setOnClickListener(v -> {
                if (redoStack.isEmpty()) return;
                Haptics.keyTap(v);
                String next = redoStack.pop();
                String cur = target.getText() == null ? "" : target.getText().toString();
                undoStack.push(cur);
                applyingHistory[0] = true;
                try {
                    target.setText(next);
                    target.setSelection(next.length());
                    lastSnapshot[0] = next;
                } finally {
                    applyingHistory[0] = false;
                }
                syncHistoryButtons.run();
            });
        }

        wire(toolbarRoot, R.id.btn_md_bold, target, JournalMarkdownFormatter.FormatAction.BOLD);
        wire(toolbarRoot, R.id.btn_md_italic, target, JournalMarkdownFormatter.FormatAction.ITALIC);
        wire(toolbarRoot, R.id.btn_md_check, target, JournalMarkdownFormatter.FormatAction.CHECKLIST);
        wire(toolbarRoot, R.id.btn_md_bullet, target, JournalMarkdownFormatter.FormatAction.BULLET);

        // Keep every visible button at >= 48x48dp on narrow widths (e.g. 320dp) by moving
        // secondary inline shortcuts into the "Aa" menu (which always exposes all 8 formats).
        int widthDp = toolbarRoot.getResources().getConfiguration().screenWidthDp;
        if (widthDp > 0 && widthDp < 380) {
            View italicBtn = toolbarRoot.findViewById(R.id.btn_md_italic);
            View bulletBtn = toolbarRoot.findViewById(R.id.btn_md_bullet);
            if (italicBtn != null) italicBtn.setVisibility(View.GONE);
            if (bulletBtn != null) bulletBtn.setVisibility(View.GONE);
        }

        View aaBtn = toolbarRoot.findViewById(R.id.btn_md_formats_aa);
        if (aaBtn != null) {
            aaBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                PopupMenu menu = new PopupMenu(v.getContext(), v);
                JournalMarkdownFormatter.FormatAction[] actions = {
                        JournalMarkdownFormatter.FormatAction.H2,
                        JournalMarkdownFormatter.FormatAction.BOLD,
                        JournalMarkdownFormatter.FormatAction.ITALIC,
                        JournalMarkdownFormatter.FormatAction.CHECKLIST,
                        JournalMarkdownFormatter.FormatAction.BULLET,
                        JournalMarkdownFormatter.FormatAction.QUOTE,
                        JournalMarkdownFormatter.FormatAction.CODE,
                        JournalMarkdownFormatter.FormatAction.STRIKE
                };
                int[] labels = {
                        R.string.md_fmt_h2,
                        R.string.md_fmt_bold,
                        R.string.md_fmt_italic,
                        R.string.md_fmt_check,
                        R.string.md_fmt_bullet,
                        R.string.md_fmt_quote,
                        R.string.md_fmt_code,
                        R.string.md_fmt_strike
                };
                for (int i = 0; i < actions.length; i++) {
                    menu.getMenu().add(0, i, i, labels[i]);
                }
                menu.setOnMenuItemClickListener(item -> {
                    int idx = item.getItemId();
                    if (idx >= 0 && idx < actions.length) {
                        target.requestFocus();
                        VoxFlowMarkdown.applyFormatToEditText(target, actions[idx]);
                        return true;
                    }
                    return false;
                });
                menu.show();
            });
        }
    }

    private static void wire(View root, int id, EditText target, JournalMarkdownFormatter.FormatAction action) {
        View btn = root.findViewById(id);
        if (btn != null) {
            btn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                target.requestFocus();
                VoxFlowMarkdown.applyFormatToEditText(target, action);
            });
        }
    }
}
