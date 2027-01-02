package dev.voxflow.app;

import android.content.Context;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;

import java.util.List;

/**
 * Renders the interactive task checklist rows inside {@link RecordingDetailActivity}'s
 * Tasks tab, including search match highlighting, narrow/large-font vertical stacking,
 * completion toggles, and clickable timestamp pills.
 */
final class RecordingTasksViewRenderer {

    interface Callbacks {
        void onToggleTask(List<RecordingTasks.TaskItem> allTasks, RecordingTasks.TaskItem item);
        void onJumpToTimecode(long timeMs);
    }

    private RecordingTasksViewRenderer() {}

    static void renderRows(Context context,
                           LinearLayout container,
                           List<RecordingTasks.TaskItem> tasks,
                           String activeSearchQuery,
                           boolean stackTimeBelow,
                           Callbacks callbacks) {
        container.removeAllViews();
        float d = context.getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(container,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(container,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int highlightBg = context.getColor(R.color.md_primary_container);
        int highlightInk = context.getColor(R.color.md_on_primary_container);

        container.setPadding(
                container.getPaddingLeft(),
                container.getPaddingTop(),
                container.getPaddingRight(),
                Math.round(16 * d));

        for (RecordingTasks.TaskItem item : tasks) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(stackTimeBelow ? Gravity.TOP : Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Math.round(48 * d));
            row.setPadding(Math.round(12 * d), Math.round(8 * d), Math.round(12 * d), Math.round(8 * d));

            TextView box = new TextView(context);
            box.setText(item.done ? "\u2611" : "\u2610");
            box.setTextSize(19f);
            box.setTextColor(item.done ? context.getColor(R.color.md_primary) : onSurface);
            box.setGravity(Gravity.CENTER);
            box.setMinimumWidth(Math.round(36 * d));
            box.setMinimumHeight(Math.round(36 * d));
            box.setClickable(true);
            box.setFocusable(true);
            row.addView(box);

            TextView label = new TextView(context);
            String displayTaskText = item.timeMs >= 0
                    ? RecordingDetailActivity.cleanTaskText(item.text)
                    : item.text;
            label.setText(!activeSearchQuery.isEmpty()
                    ? JournalSearchMatch.highlightMatch(displayTaskText, activeSearchQuery, highlightBg, highlightInk)
                    : displayTaskText);
            label.setTextColor(item.done ? muted : onSurface);
            if (item.done) {
                label.setPaintFlags(label.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            }
            label.setTextSize(15f);

            View.OnClickListener toggleAction = v -> {
                Haptics.keyTap(v);
                callbacks.onToggleTask(tasks, item);
            };
            box.setOnClickListener(toggleAction);
            label.setOnClickListener(toggleAction);

            TextView timeChip = null;
            if (item.timeMs >= 0) {
                timeChip = new TextView(context);
                timeChip.setText("\u25B6 " + RecorderMark.formatTime(item.timeMs));
                timeChip.setTextSize(12f);
                timeChip.setTextColor(context.getColor(R.color.md_on_primary_container));
                timeChip.setBackgroundResource(R.drawable.bg_pill_lime);
                timeChip.setPadding(Math.round(10 * d), Math.round(5 * d), Math.round(10 * d), Math.round(5 * d));
                timeChip.setClickable(true);
                timeChip.setFocusable(true);
                timeChip.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    callbacks.onJumpToTimecode(item.timeMs);
                });
            }

            if (stackTimeBelow) {
                LinearLayout col = new LinearLayout(context);
                col.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                clp.setMarginStart(Math.round(6 * d));
                col.setLayoutParams(clp);
                label.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                col.addView(label);
                if (timeChip != null) {
                    LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    tp.topMargin = Math.round(6 * d);
                    timeChip.setLayoutParams(tp);
                    col.addView(timeChip);
                }
                row.addView(col);
            } else {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                lp.setMarginStart(Math.round(6 * d));
                label.setLayoutParams(lp);
                row.addView(label);
                if (timeChip != null) {
                    LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    tp.setMarginStart(Math.round(8 * d));
                    timeChip.setLayoutParams(tp);
                    row.addView(timeChip);
                }
            }

            container.addView(row);
        }
    }
}
