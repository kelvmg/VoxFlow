package dev.voxflow.app;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;

import com.google.android.material.color.MaterialColors;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds the list rows, grouped cards, active/interrupted background job cards,
 * draft recovery banners, and date headers rendered across the {@link HomeActivity}
 * tabs (Recordings, Notes, Dialogues).
 */
final class HomeFeedRowBuilder {

    interface JobCallbacks {
        void onCancelJob(String jobId);
        void onOpenRecording(long entryId);
        void onRetryInterrupted(JournalEntry entry, String oldJobId);
    }

    interface RecordingRowCallbacks {
        void onTogglePlayback(JournalEntry entry);
        void onOpenRecording(long entryId);
        void onShowMenu(View anchor, JournalEntry entry);
    }

    interface NoteRowCallbacks {
        void onOpenNote(long entryId);
        void onShowMenu(View anchor, JournalEntry entry);
    }

    interface DialogueRowCallbacks {
        void onOpenDialogue(long entryId);
        void onShowMenu(View anchor, JournalEntry entry);
    }

    private final Context context;
    private final View themeRoot;

    HomeFeedRowBuilder(Context context, View themeRoot) {
        this.context = context;
        this.themeRoot = themeRoot;
    }

    void renderActiveJobs(LinearLayout container,
                          Map<Long, JournalEntry> entriesById,
                          List<VoxFlowJobQueue.JobSnapshot> active,
                          List<JournalStore.BackgroundJob> interrupted,
                          JobCallbacks callbacks) {
        container.removeAllViews();
        float d = density();
        int onSurface = MaterialColors.getColor(container,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(container,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);

        for (VoxFlowJobQueue.JobSnapshot snap : active) {
            JournalEntry entry = entriesById != null ? entriesById.get(snap.entryId) : null;
            if (entry == null) continue;
            LinearLayout card = makeCardLayout(d);
            LinearLayout top = new LinearLayout(context);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            TextView title = new TextView(context);
            title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            title.setText(entry.title.isEmpty() ? context.getString(R.string.nav_recordings) : entry.title);
            title.setTextColor(onSurface);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            top.addView(title);

            TextView cancelBtn = new TextView(context);
            cancelBtn.setText(android.R.string.cancel);
            cancelBtn.setTextColor(context.getColor(R.color.md_error));
            cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            cancelBtn.setTypeface(null, android.graphics.Typeface.BOLD);
            cancelBtn.setPadding(Math.round(12 * d), Math.round(6 * d), Math.round(4 * d), Math.round(6 * d));
            cancelBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                callbacks.onCancelJob(snap.jobId);
            });
            top.addView(cancelBtn);
            card.addView(top);

            TextView status = new TextView(context);
            if (JournalStore.BackgroundJob.STATUS_DIARIZING.equals(snap.status)) {
                status.setText(R.string.diar_status_diarizing);
            } else if (JournalStore.BackgroundJob.STATUS_RUNNING.equals(snap.status) && snap.totalChunks > 0) {
                int pct = Math.min(100, (snap.doneChunks * 100) / snap.totalChunks);
                status.setText(context.getString(R.string.transcribe_notif_progress, pct));
            } else {
                status.setText(R.string.transcribe_notif_queued);
            }
            status.setTextColor(muted);
            status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            card.addView(status);
            card.setOnClickListener(v -> callbacks.onOpenRecording(entry.id));
            container.addView(card);
        }

        for (JournalStore.BackgroundJob job : interrupted) {
            if (!JournalStore.BackgroundJob.KIND_TRANSCRIBE.equals(job.kind)) continue;
            JournalEntry entry = entriesById != null ? entriesById.get(job.entryId) : null;
            if (entry == null || !entry.hasAudio()) continue;
            LinearLayout card = makeCardLayout(d);
            card.setBackgroundResource(R.drawable.bg_banner_warn);
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout col = new LinearLayout(context);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView title = new TextView(context);
            title.setText(entry.title);
            title.setTextColor(context.getColor(R.color.ime_recovery_ink));
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            col.addView(title);

            TextView sub = new TextView(context);
            sub.setText(R.string.job_interrupted_by_system);
            sub.setTextColor(context.getColor(R.color.ime_recovery_ink));
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            col.addView(sub);
            row.addView(col);

            TextView retry = new TextView(context);
            retry.setText(R.string.job_retry);
            retry.setTextColor(context.getColor(R.color.ime_recovery_ink));
            retry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            retry.setTypeface(null, android.graphics.Typeface.BOLD);
            retry.setPadding(Math.round(12 * d), Math.round(8 * d), Math.round(4 * d), Math.round(8 * d));
            retry.setOnClickListener(v -> {
                Haptics.keyTap(v);
                callbacks.onRetryInterrupted(entry, job.jobId);
            });
            row.addView(retry);
            card.addView(row);
            container.addView(card);
        }
    }

    View buildRecordingRow(JournalEntry entry,
                           String recQuery,
                           HomeListAudioPlayer listAudioPlayer,
                           RecordingRowCallbacks callbacks) {
        float d = density();
        int onSurface = MaterialColors.getColor(themeRoot,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(themeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int primary = context.getColor(R.color.md_primary);

        LinearLayout card = makeCardLayout(d);
        card.setPadding(Math.round(16 * d), Math.round(14 * d), Math.round(16 * d), Math.round(14 * d));
        applySelectableForeground(card);

        // Title + subtle chevron
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(context);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        title.setText(entry.title.isEmpty() ? context.getString(R.string.nav_recordings) : entry.title);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(title);

        ImageView chevron = new ImageView(context);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(Math.round(18 * d), Math.round(18 * d));
        clp.setMarginStart(Math.round(8 * d));
        chevron.setLayoutParams(clp);
        chevron.setImageResource(R.drawable.vf_right);
        chevron.setColorFilter(muted);
        chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        top.addView(chevron);
        card.addView(top);

        // Time + optional compact status ("Без расшифровки" / "Только текст")
        StringBuilder meta = new StringBuilder(formatTimeOnly(entry.updatedAt));
        if (!entry.hasAudio()) {
            meta.append(" · ").append(context.getString(R.string.recording_status_text_only));
        } else if (entry.body == null || entry.body.trim().isEmpty()) {
            meta.append(" · ").append(context.getString(R.string.recording_status_no_transcript));
        }
        TextView metaView = new TextView(context);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = Math.round(3 * d);
        metaView.setLayoutParams(mlp);
        metaView.setText(meta.toString());
        metaView.setTextColor(muted);
        metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        card.addView(metaView);

        // Playback row with Play button + real waveform/track + duration (only if audio exists)
        if (entry.hasAudio()) {
            LinearLayout audioRow = new LinearLayout(context);
            audioRow.setOrientation(LinearLayout.HORIZONTAL);
            audioRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            alp.topMargin = Math.round(12 * d);
            audioRow.setLayoutParams(alp);

            ImageButton playBtn = new ImageButton(context);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(Math.round(48 * d), Math.round(48 * d));
            playBtn.setLayoutParams(plp);
            playBtn.setBackgroundResource(R.drawable.bg_play_circle);
            boolean blockedByRecorder = RecorderService.isActive() || MicrophoneArbiter.isPlaybackBlockedByRecorder();
            boolean isPlayingThis = !blockedByRecorder && listAudioPlayer.isPlayingEntry(entry.id);
            String recTitle = entry.title.isEmpty() ? context.getString(R.string.nav_recordings) : entry.title;
            playBtn.setImageResource(isPlayingThis ? R.drawable.vf_stop : R.drawable.vf_contour_play);
            playBtn.setColorFilter(isPlayingThis ? primary : onSurface);
            playBtn.setPadding(Math.round(13 * d), Math.round(13 * d), Math.round(13 * d), Math.round(13 * d));
            playBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
            if (blockedByRecorder) {
                playBtn.setEnabled(false);
                playBtn.setAlpha(0.38f);
                playBtn.setContentDescription(context.getString(R.string.recording_play_blocked_cd));
            } else {
                playBtn.setEnabled(true);
                playBtn.setAlpha(1f);
                playBtn.setContentDescription(context.getString(
                        isPlayingThis ? R.string.recording_stop_play_cd : R.string.recording_play_cd,
                        recTitle));
                playBtn.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    callbacks.onTogglePlayback(entry);
                });
            }
            audioRow.addView(playBtn);

            RecordingWaveBarView wave = new RecordingWaveBarView(context);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(0, Math.round(28 * d), 1f);
            wlp.setMarginStart(Math.round(12 * d));
            wlp.setMarginEnd(Math.round(12 * d));
            wave.setLayoutParams(wlp);
            wave.setPeaks(JournalEntry.decodePeaks(entry.peaksJson));
            if (isPlayingThis) {
                listAudioPlayer.bindWaveView(entry.id, wave);
            }
            audioRow.addView(wave);

            TextView durView = new TextView(context);
            durView.setText(RecorderMark.formatTime(entry.durationMs));
            durView.setTextColor(muted);
            durView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            durView.setFontFeatureSettings("tnum");
            audioRow.addView(durView);

            card.addView(audioRow);
        }

        if (!recQuery.trim().isEmpty()) {
            JournalSearchMatch match = JournalSearchMatch.findMatch(entry, recQuery);
            if (match != null && !match.snippet.isEmpty()) {
                TextView snippetView = new TextView(context);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                slp.topMargin = Math.round(10 * d);
                snippetView.setLayoutParams(slp);
                snippetView.setPadding(Math.round(10 * d), Math.round(7 * d), Math.round(10 * d), Math.round(7 * d));
                snippetView.setBackgroundResource(R.drawable.bg_filter_chip);
                snippetView.setTextColor(muted);
                snippetView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                snippetView.setMaxLines(2);
                snippetView.setEllipsize(TextUtils.TruncateAt.END);
                snippetView.setText(JournalSearchMatch.highlightMatch(
                        match.snippet,
                        recQuery,
                        context.getColor(R.color.md_primary_container),
                        context.getColor(R.color.md_on_primary_container)));
                card.addView(snippetView);
            }
        }

        card.setOnClickListener(v -> callbacks.onOpenRecording(entry.id));
        card.setOnLongClickListener(v -> {
            callbacks.onShowMenu(v, entry);
            return true;
        });
        ViewCompat.addAccessibilityAction(card, context.getString(R.string.home_item_actions), (v, args) -> {
            callbacks.onShowMenu(v, entry);
            return true;
        });
        return card;
    }

    View buildDraftBannerCard(JournalStore.NoteDraft draft, Runnable onClick) {
        float d = density();
        LinearLayout card = makeCardLayout(d);
        card.setBackgroundResource(R.drawable.bg_banner_warn);
        TextView label = new TextView(context);
        label.setText(R.string.note_draft_restored);
        label.setTextColor(context.getColor(R.color.ime_recovery_ink));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        label.setTypeface(null, android.graphics.Typeface.BOLD);
        card.addView(label);

        TextView preview = new TextView(context);
        String previewTxt = JournalEntry.deriveNoteTitle(
                draft.title, draft.body, context.getString(R.string.note_editor_title_new));
        preview.setText(previewTxt);
        preview.setTextColor(context.getColor(R.color.ime_recovery_ink));
        preview.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        preview.setMaxLines(2);
        card.addView(preview);

        card.setOnClickListener(v -> onClick.run());
        return card;
    }

    View buildNoteGroupRow(JournalEntry entry, NoteRowCallbacks callbacks) {
        float d = density();
        int onSurface = MaterialColors.getColor(themeRoot,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(themeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int primary = context.getColor(R.color.md_primary);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(Math.round(16 * d), Math.round(14 * d), Math.round(16 * d), Math.round(14 * d));
        row.setMinimumHeight(Math.round(56 * d));
        row.setClickable(true);
        row.setFocusable(true);
        applySelectableForeground(row);

        // Top line: Title + HH:mm
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(context);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        String displayTitle = JournalEntry.deriveNoteTitle(
                entry.title, entry.body, context.getString(R.string.note_editor_title_new));
        title.setText(displayTitle);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(title);

        TextView timeView = new TextView(context);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.setMarginStart(Math.round(12 * d));
        timeView.setLayoutParams(tlp);
        timeView.setText(formatTimeOnly(entry.updatedAt));
        timeView.setTextColor(muted);
        timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        timeView.setFontFeatureSettings("tnum");
        top.addView(timeView);
        row.addView(top);

        // Second line: task progress bar / checkmark OR single-line snippet
        RecordingTasks.Progress tasks = RecordingTasks.countMarkdownTasks(entry.body);
        if (tasks.total > 0) {
            LinearLayout progressRow = new LinearLayout(context);
            progressRow.setOrientation(LinearLayout.HORIZONTAL);
            progressRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            plp.topMargin = Math.round(7 * d);
            progressRow.setLayoutParams(plp);

            if (tasks.done >= tasks.total) {
                ImageView check = new ImageView(context);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(Math.round(16 * d), Math.round(16 * d));
                clp.setMarginEnd(Math.round(6 * d));
                check.setLayoutParams(clp);
                check.setImageResource(R.drawable.vf_check);
                check.setColorFilter(primary);
                check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                progressRow.addView(check);

                TextView doneLabel = new TextView(context);
                doneLabel.setText(context.getString(R.string.tasks_done_of_total, tasks.done, tasks.total));
                doneLabel.setTextColor(primary);
                doneLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                doneLabel.setTypeface(null, android.graphics.Typeface.BOLD);
                progressRow.addView(doneLabel);
            } else {
                int trackW = Math.round(84 * d);
                int trackH = Math.round(5 * d);
                FrameLayout track = new FrameLayout(context);
                LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(trackW, trackH);
                trlp.setMarginEnd(Math.round(10 * d));
                track.setLayoutParams(trlp);
                GradientDrawable trackBg = new GradientDrawable();
                trackBg.setColor(context.getColor(R.color.note_progress_track));
                trackBg.setCornerRadius(trackH * 0.5f);
                track.setBackground(trackBg);

                if (tasks.done > 0) {
                    int fillW = Math.max(trackH, Math.round(trackW * ((float) tasks.done / (float) tasks.total)));
                    View fill = new View(context);
                    fill.setLayoutParams(new FrameLayout.LayoutParams(fillW, trackH));
                    GradientDrawable fillBg = new GradientDrawable();
                    fillBg.setColor(primary);
                    fillBg.setCornerRadius(trackH * 0.5f);
                    fill.setBackground(fillBg);
                    track.addView(fill);
                }
                progressRow.addView(track);

                TextView progressLabel = new TextView(context);
                progressLabel.setText(context.getString(R.string.tasks_done_of_total, tasks.done, tasks.total));
                progressLabel.setTextColor(muted);
                progressLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                progressRow.addView(progressLabel);
            }
            row.addView(progressRow);
        } else {
            String snippet = JournalEntry.buildSnippet(displayTitle, entry.body);
            if (!snippet.isEmpty()) {
                TextView body = new TextView(context);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                blp.topMargin = Math.round(5 * d);
                body.setLayoutParams(blp);
                body.setText(snippet);
                body.setTextColor(muted);
                body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                body.setMaxLines(1);
                body.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(body);
            }
        }

        row.setOnClickListener(v -> callbacks.onOpenNote(entry.id));
        row.setOnLongClickListener(v -> {
            callbacks.onShowMenu(v, entry);
            return true;
        });
        ViewCompat.addAccessibilityAction(row, context.getString(R.string.home_item_actions), (v, args) -> {
            callbacks.onShowMenu(v, entry);
            return true;
        });
        return row;
    }

    View buildDialogueGroupRow(JournalEntry entry, DialogueRowCallbacks callbacks) {
        float d = density();
        int onSurface = MaterialColors.getColor(themeRoot,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(themeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int primary = context.getColor(R.color.md_primary);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(Math.round(16 * d), Math.round(14 * d), Math.round(16 * d), Math.round(14 * d));
        row.setMinimumHeight(Math.round(56 * d));
        row.setClickable(true);
        row.setFocusable(true);
        applySelectableForeground(row);

        List<DialogueTurn> turns = entry.parseTurns();
        List<String> langTags = JournalEntry.distinctLanguageTags(entry.langA, entry.langB, turns);
        boolean autoTitle = JournalEntry.isAutoDialogueTitle(entry.title, entry.langA, entry.langB);
        String displayTitle;
        if (autoTitle) {
            String nameA = context.getString(DialogueSettings.languageFor(entry.langA).ruNameRes);
            String nameB = context.getString(DialogueSettings.languageFor(entry.langB).ruNameRes);
            displayTitle = nameA + " \u21C4 " + nameB;
        } else {
            displayTitle = entry.title;
        }

        // Top line: Title + HH:mm
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(context);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        title.setText(displayTitle);
        title.setTextColor(onSurface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(title);

        TextView timeView = new TextView(context);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.setMarginStart(Math.round(12 * d));
        timeView.setLayoutParams(tlp);
        timeView.setText(formatTimeOnly(entry.updatedAt));
        timeView.setTextColor(muted);
        timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        timeView.setFontFeatureSettings("tnum");
        top.addView(timeView);
        row.addView(top);

        // Second line: accented "RU ⇄ ZH" (+ "ещё N") + " · 5 реплик" (or just "2 реплики" for autoTitle)
        int turnCount = entry.turnCount > 0 ? entry.turnCount : turns.size();
        String turnsText = context.getResources().getQuantityString(R.plurals.dialogue_turns_count, turnCount, turnCount);
        SpannableStringBuilder sub = new SpannableStringBuilder();
        if (!autoTitle && !langTags.isEmpty()) {
            StringBuilder pair = new StringBuilder();
            int shown = Math.min(2, langTags.size());
            for (int i = 0; i < shown; i++) {
                if (i > 0) pair.append(" \u21C4 ");
                pair.append(DialogueSettings.shortCode(langTags.get(i)));
            }
            if (langTags.size() > 2) {
                pair.append(" · ").append(context.getString(R.string.dialogue_more_langs, langTags.size() - 2));
            }
            int start = sub.length();
            sub.append(pair);
            sub.setSpan(new ForegroundColorSpan(primary), start, sub.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sub.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), start, sub.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sub.append(" · ");
        }
        sub.append(turnsText);

        TextView subView = new TextView(context);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Math.round(5 * d);
        subView.setLayoutParams(slp);
        subView.setText(sub);
        subView.setTextColor(muted);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        row.addView(subView);

        row.setOnClickListener(v -> callbacks.onOpenDialogue(entry.id));
        row.setOnLongClickListener(v -> {
            callbacks.onShowMenu(v, entry);
            return true;
        });
        ViewCompat.addAccessibilityAction(row, context.getString(R.string.home_item_actions), (v, args) -> {
            callbacks.onShowMenu(v, entry);
            return true;
        });
        return row;
    }

    TextView makeDateGroupHeader(String bucket, boolean first) {
        float d = density();
        int muted = MaterialColors.getColor(themeRoot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        TextView header = new TextView(context);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Math.round((first ? 4 : 14) * d);
        hlp.bottomMargin = Math.round(8 * d);
        hlp.setMarginStart(Math.round(4 * d));
        header.setLayoutParams(hlp);
        header.setText(bucket);
        header.setTextColor(muted);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        header.setTypeface(null, android.graphics.Typeface.BOLD);
        return header;
    }

    LinearLayout makeGroupCardContainer() {
        float d = density();
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_group_card);
        card.setClipToOutline(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Math.round(6 * d);
        card.setLayoutParams(lp);
        return card;
    }

    View makeInsetDivider() {
        float d = density();
        View div = new View(context);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(1 * d)));
        lp.setMarginStart(Math.round(16 * d));
        lp.setMarginEnd(Math.round(16 * d));
        div.setLayoutParams(lp);
        int color = MaterialColors.getColor(themeRoot,
                com.google.android.material.R.attr.colorOutlineVariant, 0xFFDADBD2);
        div.setBackgroundColor(color);
        return div;
    }

    String dateGroupHeader(long ts) {
        Calendar now = Calendar.getInstance();
        Calendar item = Calendar.getInstance();
        item.setTimeInMillis(ts);
        int currentYear = now.get(Calendar.YEAR);
        if (currentYear == item.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == item.get(Calendar.DAY_OF_YEAR)) {
            return context.getString(R.string.journal_group_today);
        }
        now.add(Calendar.DAY_OF_YEAR, -1);
        if (now.get(Calendar.YEAR) == item.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == item.get(Calendar.DAY_OF_YEAR)) {
            return context.getString(R.string.journal_group_yesterday);
        }
        String pattern = item.get(Calendar.YEAR) == currentYear ? "d MMMM" : "d MMM yyyy";
        return new SimpleDateFormat(pattern, Locale.getDefault()).format(new Date(ts));
    }

    static String formatTimeOnly(long ts) {
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(ts));
    }

    private float density() {
        return context.getResources().getDisplayMetrics().density;
    }

    private void applySelectableForeground(View view) {
        TypedValue ripple = new TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                && ripple.resourceId != 0) {
            view.setForeground(ContextCompat.getDrawable(context, ripple.resourceId));
        }
    }

    private LinearLayout makeCardLayout(float d) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_group_card);
        card.setClipToOutline(true);
        card.setPadding(Math.round(14 * d), Math.round(12 * d), Math.round(14 * d), Math.round(12 * d));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Math.round(12 * d);
        card.setLayoutParams(lp);
        card.setClickable(true);
        card.setFocusable(true);
        return card;
    }
}
