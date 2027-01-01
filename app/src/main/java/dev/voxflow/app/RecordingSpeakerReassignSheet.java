package dev.voxflow.app;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.color.MaterialColors;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Bottom sheet for reassigning or renaming a speaker on a transcript turn
 * (extracted from {@link RecordingDetailActivity}).
 */
final class RecordingSpeakerReassignSheet {
    interface Host {
        boolean hasAudioFile();
        boolean isPlayerPrepared();
        boolean isPlayerPlaying();
        void playTurnPreview(TranscriptTurns.Turn turn, Runnable onStopped);
        void stopPreviewPlayback();
        int speakerColorFor(String speakerName);
        GradientDrawable createColorDotDrawable(int color, float sizeDp);
        void resetSpeakerToGeneric(List<SpeakerMatcher.RecordingSpeaker> recordingSpeakers, int pos);
        void applySpeakerAssignment(TranscriptTurns.Turn turn,
                                    String newSpeakerName,
                                    long matchedProfileId,
                                    boolean applyToAllOfOldSpeaker,
                                    boolean rememberVoice);
    }

    private RecordingSpeakerReassignSheet() {}

    static void show(Activity activity,
                     Host host,
                     JournalEntry entry,
                     TranscriptTurns.Turn turn,
                     List<TranscriptTurns.Turn> parsedTurns,
                     List<SpeakerMatcher.SpeakerProfile> voiceProfiles) {
        if (entry == null) return;
        BottomSheetDialog sheet = new BottomSheetDialog(activity);
        View content = LayoutInflater.from(activity).inflate(R.layout.sheet_reassign_speaker, null, false);
        sheet.setContentView(content);
        sheet.getBehavior().setSkipCollapsed(true);
        sheet.getBehavior().setState(BottomSheetBehavior.STATE_EXPANDED);

        TextView sheetTitle = content.findViewById(R.id.txt_reassign_title);
        TextView previewBtn = content.findViewById(R.id.btn_reassign_preview);
        TextView excerptView = content.findViewById(R.id.txt_reassign_excerpt);
        View scopeTrack = content.findViewById(R.id.scope_reassign_track);
        TextView scopeOneBtn = content.findViewById(R.id.btn_reassign_scope_one);
        TextView scopeAllBtn = content.findViewById(R.id.btn_reassign_scope_all);
        EditText nameInput = content.findViewById(R.id.input_reassign_name);
        TextView applyBtn = content.findViewById(R.id.btn_reassign_apply);
        CheckBox rememberCheck = content.findViewById(R.id.chk_reassign_remember);
        TextView resetBtn = content.findViewById(R.id.btn_reassign_reset);
        View dbSection = content.findViewById(R.id.reassign_db_section);
        LinearLayout extraChips = content.findViewById(R.id.reassign_extra_chips);
        View participantsLabel = content.findViewById(R.id.lbl_reassign_participants);
        LinearLayout recordingList = content.findViewById(R.id.reassign_recording_speakers);

        String tsLabel = turn.hasTimestamp() ? turn.timestampLabel : "#" + (turn.index + 1);
        sheetTitle.setText(activity.getString(R.string.diar_reassign_title, tsLabel));
        excerptView.setText("«" + turn.text + "»");

        final boolean[] startedPreview = {false};
        boolean canPreview = host.hasAudioFile() && host.isPlayerPrepared() && turn.hasTimestamp();
        if (canPreview) {
            previewBtn.setVisibility(View.VISIBLE);
            previewBtn.setText(R.string.diar_reassign_listen);
            previewBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                if (startedPreview[0] && host.isPlayerPlaying()) {
                    startedPreview[0] = false;
                    host.stopPreviewPlayback();
                    previewBtn.setText(R.string.diar_reassign_listen);
                } else {
                    startedPreview[0] = true;
                    previewBtn.setText(R.string.diar_reassign_stop);
                    host.playTurnPreview(turn, () -> {
                        startedPreview[0] = false;
                        previewBtn.setText(R.string.diar_reassign_listen);
                    });
                }
            });
        } else {
            previewBtn.setVisibility(View.GONE);
        }

        sheet.setOnDismissListener(d -> {
            if (startedPreview[0]) {
                startedPreview[0] = false;
                host.stopPreviewPlayback();
            }
        });

        List<SpeakerMatcher.RecordingSpeaker> recordingSpeakers =
                SpeakerMatcher.decodeRecordingSpeakers(entry.speakersJson);
        SpeakerMatcher.RecordingSpeaker currentRecSpk = null;
        int currentRecSpkPos = -1;
        if (turn.hasSpeaker()) {
            String curKey = TranscriptTurns.normalizeSpeakerKey(turn.speakerName);
            for (int i = 0; i < recordingSpeakers.size(); i++) {
                SpeakerMatcher.RecordingSpeaker rs = recordingSpeakers.get(i);
                if (rs != null && TranscriptTurns.normalizeSpeakerKey(rs.name).equals(curKey)) {
                    currentRecSpk = rs;
                    currentRecSpkPos = i;
                    break;
                }
            }
        }
        final SpeakerMatcher.RecordingSpeaker matchedCurrentSpk = currentRecSpk;
        final int matchedCurrentSpkPos = currentRecSpkPos;
        int sameSpeakerCount = turn.hasSpeaker()
                ? TranscriptTurns.countTurnsBySpeaker(parsedTurns, turn.speakerName) : 0;
        boolean isUnrecognized = turn.hasSpeaker()
                && TranscriptTurns.isUnrecognizedSpeaker(currentRecSpk, turn.speakerName);
        final boolean[] scopeAll = {isUnrecognized};

        boolean canResetCurrent = turn.hasSpeaker() && (
                !SpeakerMatcher.isGenericSpeakerName(turn.speakerName)
                || (matchedCurrentSpk != null && (matchedCurrentSpk.autoMatched || matchedCurrentSpk.matchedProfileId > 0L)));
        if (canResetCurrent) {
            int prefIdx = matchedCurrentSpk != null ? matchedCurrentSpk.index : recordingSpeakers.size();
            String genericLabel = SpeakerMatcher.nextAvailableGenericName(
                    recordingSpeakers, parsedTurns, activity.getString(R.string.diar_speaker_default), prefIdx);
            resetBtn.setVisibility(View.VISIBLE);
            resetBtn.setText(activity.getString(R.string.diar_reassign_reset_btn, turn.speakerName, genericLabel));
            resetBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                sheet.dismiss();
                if (scopeAll[0] && matchedCurrentSpkPos >= 0) {
                    host.resetSpeakerToGeneric(recordingSpeakers, matchedCurrentSpkPos);
                } else {
                    host.applySpeakerAssignment(turn, genericLabel, -1L, false, false);
                }
            });
        } else {
            resetBtn.setVisibility(View.GONE);
        }

        long turnDurMs = turn.hasTimestamp() ? Math.max(0L, turn.endMs - turn.startMs) : 0L;
        boolean hasWholeSpkEmb = matchedCurrentSpk != null && matchedCurrentSpk.embedding.length > 0;
        boolean canExtractSlice = host.hasAudioFile()
                && DiarizationModels.isInstalled(activity)
                && turn.hasTimestamp()
                && turnDurMs >= 1_500L;

        int onSurface = MaterialColors.getColor(
                content, com.google.android.material.R.attr.colorOnSurface, 0xFFEAECEF);
        int muted = MaterialColors.getColor(
                content, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        int primary = activity.getColor(R.color.md_primary);
        int onPrimaryContainer = activity.getColor(R.color.md_on_primary_container);

        Runnable syncRememberCheck = () -> {
            if (scopeAll[0] && hasWholeSpkEmb) {
                rememberCheck.setVisibility(View.VISIBLE);
                rememberCheck.setText(R.string.diar_remember_voice);
                rememberCheck.setChecked(isUnrecognized);
            } else if (canExtractSlice) {
                int secs = Math.max(2, Math.round(turnDurMs / 1000f));
                rememberCheck.setVisibility(View.VISIBLE);
                rememberCheck.setText(activity.getString(R.string.diar_reassign_remember_slice, secs));
                rememberCheck.setChecked(true);
            } else {
                rememberCheck.setVisibility(View.GONE);
                rememberCheck.setChecked(false);
            }
        };

        Runnable syncScopeUi = () -> {
            if (scopeAll[0]) {
                scopeAllBtn.setBackgroundResource(R.drawable.bg_segment_selected);
                scopeAllBtn.setTextColor(onPrimaryContainer);
                scopeOneBtn.setBackground(null);
                scopeOneBtn.setTextColor(muted);
            } else {
                scopeOneBtn.setBackgroundResource(R.drawable.bg_segment_selected);
                scopeOneBtn.setTextColor(onPrimaryContainer);
                scopeAllBtn.setBackground(null);
                scopeAllBtn.setTextColor(muted);
            }
            syncRememberCheck.run();
        };

        if (turn.hasSpeaker() && sameSpeakerCount >= 2) {
            scopeTrack.setVisibility(View.VISIBLE);
            scopeOneBtn.setText(activity.getString(R.string.diar_reassign_scope_one, tsLabel));
            scopeAllBtn.setText(activity.getString(R.string.diar_reassign_scope_all, turn.speakerName, sameSpeakerCount));
            scopeOneBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                scopeAll[0] = false;
                syncScopeUi.run();
            });
            scopeAllBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                scopeAll[0] = true;
                syncScopeUi.run();
            });
        } else {
            scopeTrack.setVisibility(View.GONE);
        }
        syncScopeUi.run();

        Runnable submitTypedName = () -> {
            String typed = nameInput.getText() == null ? "" : nameInput.getText().toString().trim();
            if (typed.isEmpty()) {
                nameInput.requestFocus();
                InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
                if (imm != null) {
                    imm.showSoftInput(nameInput, InputMethodManager.SHOW_IMPLICIT);
                }
                return;
            }
            boolean remember = rememberCheck.getVisibility() == View.VISIBLE && rememberCheck.isChecked();
            sheet.dismiss();
            host.applySpeakerAssignment(turn, typed, -1L, scopeAll[0], remember);
        };

        applyBtn.setOnClickListener(v -> {
            Haptics.keyTap(v);
            submitTypedName.run();
        });
        nameInput.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitTypedName.run();
                return true;
            }
            return false;
        });

        List<String> participants = TranscriptTurns.collectDistinctSpeakers(recordingSpeakers, parsedTurns);
        Set<String> participantKeys = new HashSet<>();
        for (String name : participants) {
            participantKeys.add(TranscriptTurns.normalizeSpeakerKey(name));
        }

        float d = activity.getResources().getDisplayMetrics().density;
        int chipPadH = Math.round(12 * d);
        int chipPadV = Math.round(7 * d);
        int chipGap = Math.round(8 * d);

        int dbCount = 0;
        if (voiceProfiles != null) {
            for (SpeakerMatcher.SpeakerProfile prof : voiceProfiles) {
                if (prof == null || prof.name.isEmpty()) continue;
                if (participantKeys.contains(TranscriptTurns.normalizeSpeakerKey(prof.name))) continue;
                dbCount++;
                TextView chip = new TextView(activity);
                chip.setText("+ " + prof.name);
                chip.setTextSize(12.5f);
                chip.setTextColor(onSurface);
                chip.setBackgroundResource(R.drawable.bg_filter_chip);
                chip.setPadding(chipPadH, chipPadV, chipPadH, chipPadV);
                chip.setClickable(true);
                chip.setFocusable(true);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                cLp.setMarginEnd(chipGap);
                chip.setLayoutParams(cLp);
                chip.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    boolean remember = rememberCheck.getVisibility() == View.VISIBLE && rememberCheck.isChecked();
                    sheet.dismiss();
                    host.applySpeakerAssignment(turn, prof.name, prof.id, scopeAll[0], remember);
                });
                extraChips.addView(chip);
            }
        }
        dbSection.setVisibility(dbCount > 0 ? View.VISIBLE : View.GONE);

        int rowPadH = Math.round(12 * d);
        int rowPadV = Math.round(10 * d);
        int gap = Math.round(7 * d);
        participantsLabel.setVisibility(participants.isEmpty() ? View.GONE : View.VISIBLE);

        for (String name : participants) {
            boolean isCurrent = turn.hasSpeaker()
                    && TranscriptTurns.normalizeSpeakerKey(name)
                    .equals(TranscriptTurns.normalizeSpeakerKey(turn.speakerName));
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(rowPadH, rowPadV, rowPadH, rowPadV);
            row.setBackgroundResource(isCurrent ? R.drawable.bg_turn_card_active : R.drawable.bg_turn_card);
            row.setClickable(true);
            row.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = gap;
            row.setLayoutParams(lp);

            View dot = new View(activity);
            int dotPx = Math.round(8 * d);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dotPx, dotPx);
            dotLp.setMarginEnd(Math.round(10 * d));
            dot.setLayoutParams(dotLp);
            dot.setBackground(host.createColorDotDrawable(host.speakerColorFor(name), 8f));
            row.addView(dot);

            TextView nameView = new TextView(activity);
            nameView.setText(name);
            nameView.setTextSize(14f);
            nameView.setTextColor(onSurface);
            nameView.setTypeface(null, android.graphics.Typeface.BOLD);
            LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(nameView, nameLp);

            TextView badge = new TextView(activity);
            if (isCurrent) {
                badge.setText(isUnrecognized ? R.string.diar_reassign_rename_hint : R.string.diar_reassign_selected);
                badge.setTextColor(primary);
            } else {
                badge.setText(R.string.diar_reassign_assign);
                badge.setTextColor(muted);
            }
            badge.setTextSize(12f);
            badge.setTypeface(null, android.graphics.Typeface.BOLD);
            row.addView(badge);

            row.setOnClickListener(v -> {
                Haptics.keyTap(v);
                if (isCurrent) {
                    if (!isUnrecognized) {
                        nameInput.setText(name);
                        nameInput.setSelection(name.length());
                    }
                    nameInput.requestFocus();
                    InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
                    if (imm != null) {
                        imm.showSoftInput(nameInput, InputMethodManager.SHOW_IMPLICIT);
                    }
                } else {
                    boolean remember = scopeAll[0]
                            && rememberCheck.getVisibility() == View.VISIBLE
                            && rememberCheck.isChecked();
                    sheet.dismiss();
                    host.applySpeakerAssignment(turn, name, -1L, scopeAll[0], remember);
                }
            });
            recordingList.addView(row);
        }

        sheet.show();
    }
}
