package dev.voxflow.app;

import android.content.Context;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;

/**
 * Dialog for renaming a speaker chip on a recording, with voice-DB quick-pick
 * suggestions, optional voiceprint persistence, and reset-to-generic action.
 */
final class RecordingSpeakerRenameDialog {

    interface Callbacks {
        String getCurrentTranscript();
        void onSpeakerRenamed(String updatedTranscript, List<SpeakerMatcher.RecordingSpeaker> updatedSpeakers);
        void onResetSpeakerToGeneric(List<SpeakerMatcher.RecordingSpeaker> speakers, int pos);
    }

    private RecordingSpeakerRenameDialog() {}

    static void show(Context context,
                     View themeAnchor,
                     JournalStore store,
                     JournalEntry entry,
                     List<SpeakerMatcher.RecordingSpeaker> speakers,
                     List<TranscriptTurns.Turn> parsedTurns,
                     int pos,
                     Callbacks callbacks) {
        if (entry == null || pos < 0 || pos >= speakers.size()) return;
        SpeakerMatcher.RecordingSpeaker spk = speakers.get(pos);
        float d = context.getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);
        int onSurface = MaterialColors.getColor(themeAnchor,
                com.google.android.material.R.attr.colorOnSurface, 0xFFEAECEF);

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(pad, Math.round(10 * d), pad, 0);

        EditText input = new EditText(context);
        input.setSingleLine(true);
        input.setHint(R.string.diar_rename_speaker_hint);
        input.setText(spk.name);
        input.setSelection(input.getText().length());
        container.addView(input);

        // Quick-pick suggestion chips from the voice database
        List<SpeakerMatcher.SpeakerProfile> profiles = store.listSpeakerProfiles();
        boolean hasSuggestion = spk.suggestedName != null && !spk.suggestedName.isEmpty();
        if (hasSuggestion || !profiles.isEmpty()) {
            HorizontalScrollView chipsScroll = new HorizontalScrollView(context);
            chipsScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            sLp.topMargin = Math.round(10 * d);

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            chipsScroll.addView(row);

            if (hasSuggestion) {
                int pct = Math.round(spk.matchConfidence * 100f);
                TextView sugChip = new TextView(context);
                sugChip.setText(context.getString(R.string.diar_suggest_chip, spk.suggestedName, pct));
                sugChip.setTextSize(12.5f);
                sugChip.setTextColor(context.getColor(R.color.md_on_primary_container));
                sugChip.setBackgroundResource(R.drawable.bg_pill_lime);
                sugChip.setPadding(Math.round(12 * d), Math.round(6 * d), Math.round(12 * d), Math.round(6 * d));
                sugChip.setClickable(true);
                sugChip.setFocusable(true);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                cLp.setMarginEnd(Math.round(8 * d));
                sugChip.setLayoutParams(cLp);
                sugChip.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    input.setText(spk.suggestedName);
                    input.setSelection(input.getText().length());
                });
                row.addView(sugChip);
            }

            for (SpeakerMatcher.SpeakerProfile p : profiles) {
                if (hasSuggestion && p.name.equalsIgnoreCase(spk.suggestedName)) continue;
                TextView pChip = new TextView(context);
                pChip.setText(p.name);
                pChip.setTextSize(12.5f);
                pChip.setTextColor(onSurface);
                pChip.setBackgroundResource(R.drawable.bg_filter_chip);
                pChip.setPadding(Math.round(12 * d), Math.round(6 * d), Math.round(12 * d), Math.round(6 * d));
                pChip.setClickable(true);
                pChip.setFocusable(true);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                cLp.setMarginEnd(Math.round(8 * d));
                pChip.setLayoutParams(cLp);
                pChip.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    input.setText(p.name);
                    input.setSelection(input.getText().length());
                });
                row.addView(pChip);
            }
            container.addView(chipsScroll, sLp);
        }

        CheckBox rememberVoice = new CheckBox(context);
        rememberVoice.setText(R.string.diar_remember_voice);
        rememberVoice.setChecked(spk.embedding.length > 0);
        rememberVoice.setVisibility(spk.embedding.length > 0 ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cbLp.topMargin = Math.round(10 * d);
        container.addView(rememberVoice, cbLp);

        boolean canReset = spk.autoMatched || spk.confirmed || spk.matchedProfileId > 0L
                || !SpeakerMatcher.isGenericSpeakerName(spk.name);
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.diar_rename_speaker_title)
                .setView(container)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_save, (d2, w) -> {
                    String nextName = input.getText() == null ? "" : input.getText().toString().trim();
                    if (nextName.isEmpty()) return;
                    String oldName = spk.name;
                    boolean wasConfirmed = spk.confirmed;
                    long prevProfileId = spk.matchedProfileId;
                    boolean genericTarget = SpeakerMatcher.isGenericSpeakerName(nextName);
                    spk.name = nextName;
                    spk.confirmed = !genericTarget;
                    spk.autoMatched = false;
                    if (genericTarget) {
                        spk.matchedProfileId = -1L;
                        spk.suggestedName = "";
                        spk.matchConfidence = 0f;
                    }

                    if (rememberVoice.isChecked() && spk.embedding.length > 0 && !genericTarget) {
                        boolean sameAlreadySaved = wasConfirmed && prevProfileId > 0
                                && nextName.equalsIgnoreCase(oldName);
                        if (!sameAlreadySaved) {
                            long targetProfileId = nextName.equalsIgnoreCase(spk.suggestedName)
                                    ? spk.matchedProfileId : -1L;
                            long savedProfileId = store.upsertSpeakerProfile(targetProfileId, nextName, spk.embedding);
                            if (savedProfileId > 0) {
                                spk.matchedProfileId = savedProfileId;
                            }
                        }
                    }

                    String updatedTranscript = SpeakerMatcher.renameSpeakerInTranscript(
                            callbacks.getCurrentTranscript(), oldName, nextName);
                    callbacks.onSpeakerRenamed(updatedTranscript, speakers);
                });
        if (canReset) {
            String genericLabel = SpeakerMatcher.nextAvailableGenericName(
                    speakers, parsedTurns, context.getString(R.string.diar_speaker_default), spk.index);
            builder.setNeutralButton(
                    context.getString(R.string.diar_reset_speaker_btn, genericLabel),
                    (d2, w) -> callbacks.onResetSpeakerToGeneric(speakers, pos));
        }
        builder.show();
    }
}
