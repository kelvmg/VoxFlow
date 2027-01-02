package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;

/**
 * Manages the interactive transcript replica cards in {@link RecordingDetailActivity}:
 * card inflation, speaker color accents, live playback highlight tracking,
 * user-scroll cooldown auto-scrolling, and single-turn clipboard copy.
 */
final class RecordingTranscriptCardsController {

    private static final long AUTO_SCROLL_COOLDOWN_MS = 4_000L;

    static final class TurnCardHolder {
        final TranscriptTurns.Turn turn;
        final View root;
        final TextView bodyView;
        final TextView stateView;
        final int speakerColor;

        TurnCardHolder(TranscriptTurns.Turn turn, View root, TextView bodyView,
                       TextView stateView, int speakerColor) {
            this.turn = turn;
            this.root = root;
            this.bodyView = bodyView;
            this.stateView = stateView;
            this.speakerColor = speakerColor;
        }
    }

    interface Host {
        boolean isFinishing();
        boolean hasAudioFile();
        boolean isPlayerPlaying();
        long getCurrentPlaybackPositionMs();
        boolean isTextTabReadingMode();
        int speakerColorFor(String speakerName);
        GradientDrawable createColorDotDrawable(int color, float sizeDp);
        void onReassignTurnSpeaker(TranscriptTurns.Turn turn);
        void onPausePlayback();
        void onSeekAndPlay(long timeMs);
        void onTurnCopied();
    }

    private final Context context;
    private final LinearLayout container;
    private final ScrollView detailScroll;
    private final Host host;
    private final List<TurnCardHolder> turnCards = new ArrayList<>();

    private int activeTurnIndex = -1;
    private boolean activeTurnWasPlaying = false;
    private int lastAutoScrolledTurnIndex = -1;
    private long lastUserScrollMs = 0L;

    RecordingTranscriptCardsController(Context context,
                                       LinearLayout container,
                                       ScrollView detailScroll,
                                       Host host) {
        this.context = context;
        this.container = container;
        this.detailScroll = detailScroll;
        this.host = host;
    }

    void clear() {
        turnCards.clear();
    }

    boolean isEmpty() {
        return turnCards.isEmpty();
    }

    int size() {
        return turnCards.size();
    }

    TurnCardHolder get(int index) {
        return turnCards.get(index);
    }

    void markUserScrolled() {
        lastUserScrollMs = SystemClock.uptimeMillis();
    }

    void resetUserScrollCooldown() {
        lastUserScrollMs = 0L;
    }

    void renderCards(List<TranscriptTurns.Turn> parsedTurns,
                     List<SpeakerMatcher.RecordingSpeaker> recordingSpeakers,
                     String activeSearchQuery) {
        container.removeAllViews();
        turnCards.clear();
        activeTurnIndex = -1;
        activeTurnWasPlaying = false;
        lastAutoScrolledTurnIndex = -1;

        boolean hasAnySpeakers = !recordingSpeakers.isEmpty();
        if (!hasAnySpeakers) {
            for (TranscriptTurns.Turn t : parsedTurns) {
                if (t.hasSpeaker()) {
                    hasAnySpeakers = true;
                    break;
                }
            }
        }

        LayoutInflater inflater = LayoutInflater.from(context);
        float d = context.getResources().getDisplayMetrics().density;
        int dotPad = Math.round(6 * d);
        boolean audioAvailable = host.hasAudioFile();

        for (TranscriptTurns.Turn turn : parsedTurns) {
            View card = inflater.inflate(R.layout.item_transcript_turn, container, false);
            View stripe = card.findViewById(R.id.view_turn_stripe);
            TextView tsView = card.findViewById(R.id.txt_turn_timestamp);
            TextView speakerBtn = card.findViewById(R.id.btn_turn_speaker);
            TextView stateView = card.findViewById(R.id.txt_turn_state);
            TextView bodyView = card.findViewById(R.id.txt_turn_body);

            int color = host.speakerColorFor(turn.speakerName);
            GradientDrawable stripeBg = new GradientDrawable();
            stripeBg.setShape(GradientDrawable.RECTANGLE);
            stripeBg.setCornerRadius(3f * d);
            stripeBg.setColor(color);
            stripe.setBackground(stripeBg);

            if (turn.hasTimestamp()) {
                tsView.setVisibility(View.VISIBLE);
                tsView.setText(turn.timestampLabel);
            } else {
                tsView.setVisibility(View.GONE);
            }

            if (turn.hasSpeaker() || hasAnySpeakers) {
                speakerBtn.setVisibility(View.VISIBLE);
                String label = turn.hasSpeaker()
                        ? turn.speakerName
                        : context.getString(R.string.turn_speaker_assign_placeholder);
                speakerBtn.setText(label + " \u25BE");
                if (turn.hasSpeaker()) {
                    speakerBtn.setCompoundDrawablesWithIntrinsicBounds(
                            host.createColorDotDrawable(color, 7f), null, null, null);
                    speakerBtn.setCompoundDrawablePadding(dotPad);
                } else {
                    speakerBtn.setCompoundDrawablesWithIntrinsicBounds(null, null, null, null);
                }
                speakerBtn.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    host.onReassignTurnSpeaker(turn);
                });
            } else {
                speakerBtn.setVisibility(View.GONE);
            }

            stateView.setText(audioAvailable && turn.hasTimestamp() ? "\u25B6" : "");
            if (!activeSearchQuery.isEmpty()) {
                bodyView.setText(JournalSearchMatch.highlightMatch(
                        turn.text,
                        activeSearchQuery,
                        context.getColor(R.color.md_primary_container),
                        context.getColor(R.color.md_on_primary_container)));
            } else {
                bodyView.setText(turn.text);
            }

            card.setOnClickListener(v -> {
                if (!turn.hasTimestamp() || !host.hasAudioFile()) return;
                Haptics.keyTap(v);
                if (turn.index == activeTurnIndex && host.isPlayerPlaying()) {
                    host.onPausePlayback();
                } else {
                    lastUserScrollMs = 0L;
                    host.onSeekAndPlay(turn.startMs);
                }
            });

            card.setOnLongClickListener(v -> {
                Haptics.keyTap(v);
                copySingleTurn(turn);
                return true;
            });

            container.addView(card);
            turnCards.add(new TurnCardHolder(turn, card, bodyView, stateView, color));
        }

        long pos = host.getCurrentPlaybackPositionMs();
        if (pos > 0L || host.isPlayerPlaying()) {
            updateActiveHighlight(parsedTurns, pos, host.isPlayerPlaying(), false);
        }
    }

    void updateActiveHighlight(List<TranscriptTurns.Turn> parsedTurns,
                               long positionMs,
                               boolean isPlaying,
                               boolean allowAutoScroll) {
        if (turnCards.isEmpty()) return;
        int nextIndex = TranscriptTurns.findActiveTurnIndex(parsedTurns, positionMs);
        if (nextIndex == activeTurnIndex && isPlaying == activeTurnWasPlaying) {
            return;
        }
        int prevIndex = activeTurnIndex;
        activeTurnIndex = nextIndex;
        activeTurnWasPlaying = isPlaying;

        int mutedColor = MaterialColors.getColor(
                container, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        int activeAccent = context.getColor(R.color.md_primary);
        boolean audioAvailable = host.hasAudioFile();

        if (prevIndex >= 0 && prevIndex < turnCards.size() && prevIndex != nextIndex) {
            TurnCardHolder prev = turnCards.get(prevIndex);
            TypedValue sel = new TypedValue();
            if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, sel, true)) {
                prev.root.setBackgroundResource(sel.resourceId);
            } else {
                prev.root.setBackground(null);
            }
            prev.stateView.setText(audioAvailable && prev.turn.hasTimestamp() ? "\u25B6" : "");
            prev.stateView.setTextColor(mutedColor);
        }

        if (nextIndex >= 0 && nextIndex < turnCards.size()) {
            TurnCardHolder cur = turnCards.get(nextIndex);
            cur.root.setBackgroundResource(R.drawable.bg_turn_card_active);
            if (audioAvailable) {
                cur.stateView.setText(isPlaying ? R.string.turn_state_playing : R.string.turn_state_paused);
                cur.stateView.setTextColor(activeAccent);
            }
            if (allowAutoScroll && host.isTextTabReadingMode()
                    && nextIndex != lastAutoScrolledTurnIndex
                    && (SystemClock.uptimeMillis() - lastUserScrollMs > AUTO_SCROLL_COOLDOWN_MS)) {
                lastAutoScrolledTurnIndex = nextIndex;
                scrollCardIntoViewIfNeeded(cur.root);
            }
        }
    }

    void scrollCardIntoViewIfNeeded(View card) {
        if (detailScroll == null || card == null) return;
        detailScroll.post(() -> {
            if (host.isFinishing()) return;
            int[] cardLoc = new int[2];
            int[] scrollLoc = new int[2];
            card.getLocationInWindow(cardLoc);
            detailScroll.getLocationInWindow(scrollLoc);
            int relTop = cardLoc[1] - scrollLoc[1];
            int relBottom = relTop + card.getHeight();
            int viewportH = detailScroll.getHeight();
            if (viewportH <= 0) return;
            int margin = Math.round(24 * context.getResources().getDisplayMetrics().density);
            if (relTop < margin || relBottom > viewportH - margin) {
                int targetScrollY = Math.max(0, detailScroll.getScrollY() + relTop - viewportH / 4);
                detailScroll.smoothScrollTo(0, targetScrollY);
            }
        });
    }

    private void copySingleTurn(TranscriptTurns.Turn turn) {
        StringBuilder sb = new StringBuilder();
        if (turn.hasTimestamp()) {
            sb.append('[').append(turn.timestampLabel).append("] ");
        }
        if (turn.hasSpeaker()) {
            sb.append(turn.speakerName).append(": ");
        }
        sb.append(turn.text);
        ClipboardManager cm = context.getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("VoxFlow turn", sb.toString().trim()));
            host.onTurnCopied();
        }
    }
}
