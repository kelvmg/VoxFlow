package dev.voxflow.app;

import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;

import androidx.annotation.Nullable;

/**
 * Executes Edit-tab actions from {@link ImeSheetController} with strict session
 * checks, privacy enforcement for clipboard actions, deterministic horizontal
 * selection via {@link ImeDeleteSlideSession#computeHorizontalSelectionStep},
 * Shift-bracketed vertical/line navigation, and mismatch-safe word deletion.
 */
final class ImeEditActionExecutor {
    interface Host {
        int currentSession();
        boolean isInputActive();
        boolean isClipboardAllowed();
        void prepareForManualEdit();
        @Nullable InputConnection getInputConnection();
        void onClipboardMutated();
        ImeDeleteSlideSession.DeleteWordResult deleteOneWord(@Nullable InputConnection ic, int session);
        void deleteBackward();
    }

    interface NavOps {
        @Nullable int[] readAbsoluteSelection();
        @Nullable CharSequence getTextBeforeCursor(int n);
        @Nullable CharSequence getSelectedText();
        @Nullable CharSequence getTextAfterCursor(int n);
        boolean setSelection(int start, int end);
        void dispatchNavKey(int keyCode, boolean withShift);
        void performContextMenuAction(int id);
    }

    private int selectionAnchor = -1;
    private int selectionSession = -1;

    void resetSelectionAnchor() {
        selectionAnchor = -1;
        selectionSession = -1;
    }

    void execute(ImeSheetController.EditAction action,
                 boolean selecting,
                 int expectedSession,
                 Host host) {
        if (expectedSession != host.currentSession() || !host.isInputActive()) return;
        InputConnection ic = host.getInputConnection();
        if (ic == null) return;
        executeWithOps(action, selecting, expectedSession, host, ic, wrap(ic));
    }

    /** Pure-Java testable entry point using injectable {@link NavOps}. */
    void executeWithOps(ImeSheetController.EditAction action,
                        boolean selecting,
                        int expectedSession,
                        Host host,
                        @Nullable InputConnection ic,
                        NavOps ops) {
        int session = host.currentSession();
        if (expectedSession != session || !host.isInputActive()) return;
        host.prepareForManualEdit();
        if (expectedSession != host.currentSession() || !host.isInputActive()) return;
        if (!selecting || selectionSession != session) {
            selectionAnchor = -1;
            selectionSession = selecting ? session : -1;
        }
        switch (action) {
            case LEFT:
                performHorizontalNav(ops, session, false, selecting);
                break;
            case RIGHT:
                performHorizontalNav(ops, session, true, selecting);
                break;
            case UP:
                ops.dispatchNavKey(KeyEvent.KEYCODE_DPAD_UP, selecting);
                break;
            case DOWN:
                ops.dispatchNavKey(KeyEvent.KEYCODE_DPAD_DOWN, selecting);
                break;
            case HOME:
                ops.dispatchNavKey(KeyEvent.KEYCODE_MOVE_HOME, selecting);
                break;
            case END:
                ops.dispatchNavKey(KeyEvent.KEYCODE_MOVE_END, selecting);
                break;
            case SELECT_ALL:
                selectionAnchor = -1;
                ops.performContextMenuAction(android.R.id.selectAll);
                break;
            case COPY: {
                if (!host.isClipboardAllowed()) return;
                CharSequence sel = ops.getSelectedText();
                if (sel == null || sel.length() == 0) return;
                ops.performContextMenuAction(android.R.id.copy);
                host.onClipboardMutated();
                break;
            }
            case CUT: {
                if (!host.isClipboardAllowed()) return;
                CharSequence sel = ops.getSelectedText();
                if (sel == null || sel.length() == 0) return;
                ops.performContextMenuAction(android.R.id.cut);
                host.onClipboardMutated();
                break;
            }
            case PASTE:
                if (!host.isClipboardAllowed()) return;
                ops.performContextMenuAction(android.R.id.paste);
                break;
            case DELETE_WORD: {
                ImeDeleteSlideSession.DeleteWordResult res = host.deleteOneWord(ic, session);
                if (res == ImeDeleteSlideSession.DeleteWordResult.UNSUPPORTED) {
                    host.deleteBackward();
                }
                break;
            }
        }
    }

    private void performHorizontalNav(NavOps ops, int session, boolean moveRight, boolean selecting) {
        if (!selecting) {
            selectionAnchor = -1;
            ops.dispatchNavKey(moveRight ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT, false);
            return;
        }
        int[] curSel = ops.readAbsoluteSelection();
        if (curSel != null) {
            CharSequence before = ops.getTextBeforeCursor(4);
            CharSequence selected = ops.getSelectedText();
            CharSequence after = ops.getTextAfterCursor(4);
            int[] next = ImeDeleteSlideSession.computeHorizontalSelectionStep(
                    curSel, selectionAnchor, moveRight, before, selected, after);
            if (next != null && ops.setSelection(next[0], next[1])) {
                selectionAnchor = next[0];
                selectionSession = session;
                return;
            }
        }
        ops.dispatchNavKey(moveRight ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT, true);
    }

    private static NavOps wrap(final InputConnection ic) {
        return new NavOps() {
            @Override public int[] readAbsoluteSelection() {
                return ImeDeleteSlideSession.readAbsoluteSelection(ic);
            }
            @Override public CharSequence getTextBeforeCursor(int n) {
                return ic.getTextBeforeCursor(n, 0);
            }
            @Override public CharSequence getSelectedText() {
                return ic.getSelectedText(0);
            }
            @Override public CharSequence getTextAfterCursor(int n) {
                return ic.getTextAfterCursor(n, 0);
            }
            @Override public boolean setSelection(int start, int end) {
                return ic.setSelection(start, end);
            }
            @Override public void dispatchNavKey(int keyCode, boolean withShift) {
                dispatchNavKeyEvents(ic, keyCode, withShift);
            }
            @Override public void performContextMenuAction(int id) {
                ic.performContextMenuAction(id);
            }
        };
    }

    static void dispatchNavKeyEvents(InputConnection ic, int keyCode, boolean withShift) {
        long now = SystemClock.uptimeMillis();
        if (!withShift) {
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0));
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0));
            return;
        }
        int shiftMeta = KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        ic.beginBatchEdit();
        try {
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, shiftMeta));
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, shiftMeta));
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, shiftMeta));
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0));
        } finally {
            ic.endBatchEdit();
        }
    }
}
