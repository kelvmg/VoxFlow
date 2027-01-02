package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.widget.NestedScrollView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;

/**
 * Manages the interactive transcript replica cards in {@link RecordingDetailActivity}
 * backed by a recycling {@link RecyclerView}: speaker color accents, 48dp expanded
 * speaker-badge touch delegates, O(1) live playback highlight tracking, user-scroll
 * cooldown auto-scrolling, and single-turn clipboard copy.
 */
final class RecordingTranscriptCardsController {

    private static final long AUTO_SCROLL_COOLDOWN_MS = 4_000L;
    private static final Object PAYLOAD_HIGHLIGHT = new Object();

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

    static final class TurnViewHolder extends RecyclerView.ViewHolder {
        final View stripe;
        final TextView tsView;
        final TextView speakerBtn;
        final TextView stateView;
        final TextView bodyView;

        TurnViewHolder(@NonNull View itemView) {
            super(itemView);
            stripe = itemView.findViewById(R.id.view_turn_stripe);
            tsView = itemView.findViewById(R.id.txt_turn_timestamp);
            speakerBtn = itemView.findViewById(R.id.btn_turn_speaker);
            stateView = itemView.findViewById(R.id.txt_turn_state);
            bodyView = itemView.findViewById(R.id.txt_turn_body);
        }
    }

    private final Context context;
    private final RecyclerView recyclerView;
    private final LinearLayoutManager layoutManager;
    private final TurnAdapter adapter;
    private final Host host;

    private final List<TranscriptTurns.Turn> turns = new ArrayList<>();
    private boolean hasAnySpeakers = false;
    private String searchQuery = "";
    private int activeTurnIndex = -1;
    private boolean activeTurnWasPlaying = false;
    private int lastAutoScrolledTurnIndex = -1;
    private long lastUserScrollMs = 0L;

    RecordingTranscriptCardsController(Context context,
                                       RecyclerView recyclerView,
                                       Host host) {
        this.context = context;
        this.recyclerView = recyclerView;
        this.host = host;
        this.layoutManager = new LinearLayoutManager(context);
        this.adapter = new TurnAdapter();
        this.adapter.setHasStableIds(true);

        recyclerView.setLayoutManager(layoutManager);
        recyclerView.setAdapter(adapter);
        recyclerView.setItemAnimator(null);
        recyclerView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    markUserScrolled();
                }
            }
        });
    }

    void clear() {
        turns.clear();
        activeTurnIndex = -1;
        activeTurnWasPlaying = false;
        lastAutoScrolledTurnIndex = -1;
        adapter.notifyDataSetChanged();
    }

    boolean isEmpty() {
        return turns.isEmpty();
    }

    int size() {
        return turns.size();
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
        turns.clear();
        if (parsedTurns != null) {
            turns.addAll(parsedTurns);
        }
        searchQuery = activeSearchQuery == null ? "" : activeSearchQuery;
        activeTurnIndex = -1;
        activeTurnWasPlaying = false;
        lastAutoScrolledTurnIndex = -1;

        boolean speakersPresent = recordingSpeakers != null && !recordingSpeakers.isEmpty();
        if (!speakersPresent) {
            for (TranscriptTurns.Turn t : turns) {
                if (t.hasSpeaker()) {
                    speakersPresent = true;
                    break;
                }
            }
        }
        hasAnySpeakers = speakersPresent;
        adapter.notifyDataSetChanged();

        long pos = host.getCurrentPlaybackPositionMs();
        if (pos > 0L || host.isPlayerPlaying()) {
            updateActiveHighlight(turns, pos, host.isPlayerPlaying(), false);
        }
    }

    void updateActiveHighlight(List<TranscriptTurns.Turn> parsedTurns,
                               long positionMs,
                               boolean isPlaying,
                               boolean allowAutoScroll) {
        if (turns.isEmpty()) return;
        int nextIndex = TranscriptTurns.findActiveTurnIndex(parsedTurns, positionMs);
        if (nextIndex == activeTurnIndex && isPlaying == activeTurnWasPlaying) {
            return;
        }
        int prevIndex = activeTurnIndex;
        activeTurnIndex = nextIndex;
        activeTurnWasPlaying = isPlaying;

        if (prevIndex >= 0 && prevIndex < turns.size() && prevIndex != nextIndex) {
            adapter.notifyItemChanged(prevIndex, PAYLOAD_HIGHLIGHT);
        }
        if (nextIndex >= 0 && nextIndex < turns.size()) {
            adapter.notifyItemChanged(nextIndex, PAYLOAD_HIGHLIGHT);
            if (allowAutoScroll && host.isTextTabReadingMode()
                    && nextIndex != lastAutoScrolledTurnIndex
                    && (SystemClock.uptimeMillis() - lastUserScrollMs > AUTO_SCROLL_COOLDOWN_MS)) {
                lastAutoScrolledTurnIndex = nextIndex;
                scrollTurnIntoViewIfNeeded(nextIndex);
            }
        }
    }

    void scrollTurnIntoViewIfNeeded(int position) {
        if (position < 0 || position >= turns.size()) return;
        recyclerView.post(() -> {
            if (host.isFinishing()) return;
            int first = layoutManager.findFirstCompletelyVisibleItemPosition();
            int last = layoutManager.findLastCompletelyVisibleItemPosition();
            if (first != RecyclerView.NO_POSITION && position >= first && position <= last) {
                return;
            }
            int offset = Math.max(0, recyclerView.getHeight() / 4);
            layoutManager.scrollToPositionWithOffset(position, offset);
        });
    }

    static void scrollViewInNestedScroll(NestedScrollView scroll, View target, boolean isFinishing) {
        if (scroll == null || target == null) return;
        scroll.post(() -> {
            if (isFinishing) return;
            int[] cardLoc = new int[2];
            int[] scrollLoc = new int[2];
            target.getLocationInWindow(cardLoc);
            scroll.getLocationInWindow(scrollLoc);
            int relTop = cardLoc[1] - scrollLoc[1];
            int relBottom = relTop + target.getHeight();
            int viewportH = scroll.getHeight();
            if (viewportH <= 0) return;
            int margin = Math.round(24 * scroll.getResources().getDisplayMetrics().density);
            if (relTop < margin || relBottom > viewportH - margin) {
                int targetScrollY = Math.max(0, scroll.getScrollY() + relTop - viewportH / 4);
                scroll.smoothScrollTo(0, targetScrollY);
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

    private void applyHighlightState(@NonNull TurnViewHolder holder,
                                     @NonNull TranscriptTurns.Turn turn,
                                     int position) {
        boolean isActive = (position == activeTurnIndex);
        boolean audioAvailable = host.hasAudioFile();
        if (isActive) {
            holder.itemView.setBackgroundResource(R.drawable.bg_turn_card_active);
            if (audioAvailable) {
                holder.stateView.setText(activeTurnWasPlaying
                        ? R.string.turn_state_playing : R.string.turn_state_paused);
                holder.stateView.setTextColor(context.getColor(R.color.md_primary));
            } else {
                holder.stateView.setText("");
            }
        } else {
            TypedValue sel = new TypedValue();
            if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, sel, true)) {
                holder.itemView.setBackgroundResource(sel.resourceId);
            } else {
                holder.itemView.setBackground(null);
            }
            int mutedColor = MaterialColors.getColor(
                    recyclerView, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
            holder.stateView.setText(audioAvailable && turn.hasTimestamp() ? "\u25B6" : "");
            holder.stateView.setTextColor(mutedColor);
        }
    }

    private final class TurnAdapter extends RecyclerView.Adapter<TurnViewHolder> {

        @Override
        public long getItemId(int position) {
            return turns.get(position).index;
        }

        @NonNull
        @Override
        public TurnViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View card = LayoutInflater.from(context).inflate(R.layout.item_transcript_turn, parent, false);
            return new TurnViewHolder(card);
        }

        @Override
        public void onBindViewHolder(@NonNull TurnViewHolder holder, int position) {
            TranscriptTurns.Turn turn = turns.get(position);
            float d = context.getResources().getDisplayMetrics().density;
            int dotPad = Math.round(6 * d);
            int color = host.speakerColorFor(turn.speakerName);

            GradientDrawable stripeBg = new GradientDrawable();
            stripeBg.setShape(GradientDrawable.RECTANGLE);
            stripeBg.setCornerRadius(3f * d);
            stripeBg.setColor(color);
            holder.stripe.setBackground(stripeBg);

            if (turn.hasTimestamp()) {
                holder.tsView.setVisibility(View.VISIBLE);
                holder.tsView.setText(turn.timestampLabel);
            } else {
                holder.tsView.setVisibility(View.GONE);
            }

            if (turn.hasSpeaker() || hasAnySpeakers) {
                holder.speakerBtn.setVisibility(View.VISIBLE);
                String label = turn.hasSpeaker()
                        ? turn.speakerName
                        : context.getString(R.string.turn_speaker_assign_placeholder);
                holder.speakerBtn.setText(label + " \u25BE");
                holder.speakerBtn.setContentDescription(
                        context.getString(R.string.a11y_speaker_badge_cd, label));
                if (turn.hasSpeaker()) {
                    holder.speakerBtn.setCompoundDrawablesWithIntrinsicBounds(
                            host.createColorDotDrawable(color, 7f), null, null, null);
                    holder.speakerBtn.setCompoundDrawablePadding(dotPad);
                } else {
                    holder.speakerBtn.setCompoundDrawablesWithIntrinsicBounds(null, null, null, null);
                }
                holder.speakerBtn.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    host.onReassignTurnSpeaker(turn);
                });
                TouchDelegateGroup.expandSingleTarget(holder.itemView, holder.speakerBtn, 48);
            } else {
                holder.speakerBtn.setVisibility(View.GONE);
                holder.speakerBtn.setOnClickListener(null);
                TouchDelegateGroup.clearSingleTarget(holder.itemView);
            }

            if (!searchQuery.isEmpty()) {
                holder.bodyView.setText(JournalSearchMatch.highlightMatch(
                        turn.text,
                        searchQuery,
                        context.getColor(R.color.md_primary_container),
                        context.getColor(R.color.md_on_primary_container)));
            } else {
                holder.bodyView.setText(turn.text);
            }

            holder.itemView.setOnClickListener(v -> {
                if (!turn.hasTimestamp() || !host.hasAudioFile()) return;
                Haptics.keyTap(v);
                if (turn.index == activeTurnIndex && host.isPlayerPlaying()) {
                    host.onPausePlayback();
                } else {
                    lastUserScrollMs = 0L;
                    host.onSeekAndPlay(turn.startMs);
                }
            });

            holder.itemView.setOnLongClickListener(v -> {
                Haptics.keyTap(v);
                copySingleTurn(turn);
                return true;
            });

            applyHighlightState(holder, turn, position);
        }

        @Override
        public void onBindViewHolder(@NonNull TurnViewHolder holder, int position,
                                     @NonNull List<Object> payloads) {
            if (!payloads.isEmpty() && payloads.contains(PAYLOAD_HIGHLIGHT)) {
                applyHighlightState(holder, turns.get(position), position);
                return;
            }
            onBindViewHolder(holder, position);
        }

        @Override
        public int getItemCount() {
            return turns.size();
        }
    }
}
