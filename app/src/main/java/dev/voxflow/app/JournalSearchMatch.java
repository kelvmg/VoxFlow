package dev.voxflow.app;

import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;

import java.util.List;
import java.util.Locale;

/**
 * Query-aware search match and snippet extractor for {@link JournalEntry}.
 *
 * <p>Pure-Java matching logic (safe to unit-test on JVM) that prioritizes
 * timestamped transcript turns for recordings so search results can show the
 * exact matching replica and offer audio jump ONLY when audio exists and the
 * match belongs to a specific timestamped turn.
 */
final class JournalSearchMatch {
    final String snippet;
    final long matchedStartMs;
    final String matchedTimestampLabel;
    final boolean hasTurnTimestamp;

    JournalSearchMatch(String snippet, long matchedStartMs,
                       String matchedTimestampLabel, boolean hasTurnTimestamp) {
        this.snippet = snippet == null ? "" : snippet;
        this.matchedStartMs = matchedStartMs;
        this.matchedTimestampLabel = matchedTimestampLabel == null ? "" : matchedTimestampLabel;
        this.hasTurnTimestamp = hasTurnTimestamp;
    }

    static JournalSearchMatch findMatch(JournalEntry entry, String rawQuery) {
        if (entry == null) return null;
        String needle = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return null;

        if (entry.isRecording()) {
            // 1. Check timestamped transcript turns first (text or displayed speaker label).
            List<TranscriptTurns.Turn> turns = TranscriptTurns.parse(entry.body, entry.durationMs);
            for (TranscriptTurns.Turn turn : turns) {
                if (turn == null) continue;
                boolean textHit = turn.text != null
                        && turn.text.toLowerCase(Locale.ROOT).contains(needle);
                boolean speakerHit = turn.hasSpeaker()
                        && turn.speakerName.toLowerCase(Locale.ROOT).contains(needle);
                if (textHit || speakerHit) {
                    String base = turn.hasSpeaker()
                            ? turn.speakerName + ": " + turn.text
                            : turn.text;
                    String excerpt = extractExcerpt(base, needle, 150);
                    return new JournalSearchMatch(
                            excerpt,
                            turn.hasTimestamp() ? turn.startMs : -1L,
                            turn.hasTimestamp() ? turn.timestampLabel : "",
                            turn.hasTimestamp());
                }
            }
            // 2. Summary match: never attach a fake timestamp.
            if (entry.summary != null && entry.summary.toLowerCase(Locale.ROOT).contains(needle)) {
                String clean = JournalMarkdownFormatter.stripForPreview(entry.summary);
                return new JournalSearchMatch(extractExcerpt(clean, needle, 150), -1L, "", false);
            }
            // 3. Raw body match (unformatted transcript without timestamps).
            if (entry.body != null && entry.body.toLowerCase(Locale.ROOT).contains(needle)) {
                return new JournalSearchMatch(extractExcerpt(entry.body, needle, 150), -1L, "", false);
            }
            // 4. Title or displayed speaker name match (no timestamp).
            if ((entry.title != null && entry.title.toLowerCase(Locale.ROOT).contains(needle))
                    || SpeakerMatcher.matchesDisplayedSpeakerName(entry.speakersJson, needle)) {
                String fallback = !entry.summary.trim().isEmpty() ? entry.summary : entry.body;
                return new JournalSearchMatch(
                        JournalEntry.buildSnippet(entry.title, fallback), -1L, "", false);
            }
            return null;
        }

        if (entry.isDialogue()) {
            List<DialogueTurn> turns = entry.parseTurns();
            for (DialogueTurn t : turns) {
                if (t == null) continue;
                if (t.originalText != null && t.originalText.toLowerCase(Locale.ROOT).contains(needle)) {
                    return new JournalSearchMatch(extractExcerpt(t.originalText, needle, 150), -1L, "", false);
                }
                if (t.translatedText != null && t.translatedText.toLowerCase(Locale.ROOT).contains(needle)) {
                    return new JournalSearchMatch(extractExcerpt(t.translatedText, needle, 150), -1L, "", false);
                }
            }
            if (entry.body != null && entry.body.toLowerCase(Locale.ROOT).contains(needle)) {
                return new JournalSearchMatch(extractExcerpt(entry.body, needle, 150), -1L, "", false);
            }
            if (entry.title != null && entry.title.toLowerCase(Locale.ROOT).contains(needle)) {
                return new JournalSearchMatch(
                        JournalEntry.buildDialoguePreview(turns), -1L, "", false);
            }
            return null;
        }

        // Note
        if (entry.body != null && entry.body.toLowerCase(Locale.ROOT).contains(needle)) {
            String clean = JournalMarkdownFormatter.stripForPreview(entry.body);
            return new JournalSearchMatch(extractExcerpt(clean, needle, 150), -1L, "", false);
        }
        if (entry.title != null && entry.title.toLowerCase(Locale.ROOT).contains(needle)) {
            return new JournalSearchMatch(
                    JournalEntry.buildSnippet(entry.title, entry.body), -1L, "", false);
        }
        return null;
    }

    static String extractExcerpt(String source, String lowerNeedle, int maxLen) {
        if (source == null) return "";
        String flat = source.replaceAll("\\s+", " ").trim();
        if (flat.isEmpty()) return "";
        if (flat.length() <= maxLen || lowerNeedle == null || lowerNeedle.isEmpty()) {
            return flat.length() > maxLen ? flat.substring(0, maxLen - 3).trim() + "..." : flat;
        }
        int idx = flat.toLowerCase(Locale.ROOT).indexOf(lowerNeedle);
        if (idx < 0) {
            return flat.substring(0, maxLen - 3).trim() + "...";
        }
        int lead = Math.max(0, idx - maxLen / 3);
        int end = Math.min(flat.length(), lead + maxLen);
        if (end - lead < maxLen && lead > 0) {
            lead = Math.max(0, end - maxLen);
        }
        String piece = flat.substring(lead, end).trim();
        if (lead > 0) piece = "…" + piece;
        if (end < flat.length()) piece = piece + "…";
        return piece;
    }

    static CharSequence highlightMatch(String text, String rawQuery, int bgColor, int inkColor) {
        if (text == null || text.isEmpty()) return "";
        String needle = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return text;
        String lower = text.toLowerCase(Locale.ROOT);
        int idx = lower.indexOf(needle);
        if (idx < 0) return text;
        SpannableString span = new SpannableString(text);
        int pos = idx;
        while (pos >= 0 && pos + needle.length() <= text.length()) {
            span.setSpan(new BackgroundColorSpan(bgColor), pos, pos + needle.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new ForegroundColorSpan(inkColor), pos, pos + needle.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            pos = lower.indexOf(needle, pos + needle.length());
        }
        return span;
    }
}
