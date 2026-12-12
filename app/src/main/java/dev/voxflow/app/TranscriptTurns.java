package dev.voxflow.app;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser and surgical editor for timestamped Markdown transcripts
 * (e.g. {@code [02:19] **Мария:** Текст реплики}).
 *
 * <p>Keeps 100% compatibility with existing plain-Markdown storage in
 * {@link JournalEntry#body} and {@code .md} mirroring: interactive replica cards,
 * YouTube-style speaker timelines, and per-turn speaker reassignment all operate
 * directly on the canonical Markdown text.
 */
final class TranscriptTurns {
    /** Matches leading timestamp at the start of a paragraph: [MM:SS] or [HH:MM:SS]. */
    private static final Pattern LEADING_TIMESTAMP =
            Pattern.compile("^\\[(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\]\\s*");

    /** Matches bold speaker prefix right after timestamp: **Name:** */
    private static final Pattern BOLD_SPEAKER =
            Pattern.compile("^\\*\\*([^\\*\\n]{1,60}?):\\*\\*\\s*");

    /** Matches plain unbolded speaker prefix right after timestamp: Name: */
    private static final Pattern PLAIN_SPEAKER =
            Pattern.compile("^([^\\n\\[:]{1,40}):\\s+");

    static final class Turn {
        final int index;
        final long startMs;
        final long endMs;
        final String timestampLabel;
        final String speakerName;
        final String text;
        final int paragraphStart;
        final int paragraphEnd;
        final int afterTimestampOffset;
        final int speakerPrefixEnd;

        Turn(
                int index,
                long startMs,
                long endMs,
                String timestampLabel,
                String speakerName,
                String text,
                int paragraphStart,
                int paragraphEnd,
                int afterTimestampOffset,
                int speakerPrefixEnd) {
            this.index = index;
            this.startMs = startMs;
            this.endMs = endMs;
            this.timestampLabel = timestampLabel;
            this.speakerName = speakerName;
            this.text = text;
            this.paragraphStart = paragraphStart;
            this.paragraphEnd = paragraphEnd;
            this.afterTimestampOffset = afterTimestampOffset;
            this.speakerPrefixEnd = speakerPrefixEnd;
        }

        boolean hasTimestamp() {
            return startMs >= 0L;
        }

        boolean hasSpeaker() {
            return speakerName != null && !speakerName.isEmpty();
        }
    }

    private TranscriptTurns() {}

    /**
     * Parses a transcript into structured turns. Returns an empty list if the transcript
     * contains no leading {@code [MM:SS]} / {@code [HH:MM:SS]} timestamps (so callers
     * can gracefully fall back to plain text rendering).
     */
    static List<Turn> parse(@Nullable String transcript, long totalDurationMs) {
        List<Turn> raw = new ArrayList<>();
        if (transcript == null || transcript.trim().isEmpty()) {
            return raw;
        }

        int len = transcript.length();
        int cursor = 0;
        boolean foundAnyTimestamp = false;

        while (cursor < len) {
            // Skip blank lines / leading newlines between paragraphs
            while (cursor < len && (transcript.charAt(cursor) == '\n' || transcript.charAt(cursor) == '\r')) {
                cursor++;
            }
            if (cursor >= len) break;

            int paraStart = cursor;
            int paraEnd = findParagraphEnd(transcript, paraStart);
            cursor = paraEnd;

            String rawPara = transcript.substring(paraStart, paraEnd);
            int leadWs = 0;
            while (leadWs < rawPara.length() && (rawPara.charAt(leadWs) == ' ' || rawPara.charAt(leadWs) == '\t')) {
                leadWs++;
            }
            String trimmedStart = rawPara.substring(leadWs);
            if (trimmedStart.trim().isEmpty()) continue;

            int contentAbsStart = paraStart + leadWs;
            long startMs = -1L;
            String tsLabel = "";
            int afterTsLocal = 0;

            Matcher tsMatcher = LEADING_TIMESTAMP.matcher(trimmedStart);
            if (tsMatcher.find()) {
                long parsed = parseTimestampMs(tsMatcher.group(1), tsMatcher.group(2), tsMatcher.group(3));
                if (parsed >= 0L) {
                    startMs = parsed;
                    foundAnyTimestamp = true;
                    if (tsMatcher.group(3) != null) {
                        tsLabel = tsMatcher.group(1) + ":" + tsMatcher.group(2) + ":" + tsMatcher.group(3);
                    } else {
                        tsLabel = tsMatcher.group(1) + ":" + tsMatcher.group(2);
                    }
                    afterTsLocal = tsMatcher.end();
                }
            }

            String afterTs = trimmedStart.substring(afterTsLocal);
            String speakerName = "";
            int speakerEndLocal = afterTsLocal;

            Matcher boldMatcher = BOLD_SPEAKER.matcher(afterTs);
            if (boldMatcher.find()) {
                speakerName = boldMatcher.group(1).trim();
                speakerEndLocal = afterTsLocal + boldMatcher.end();
            } else if (startMs >= 0L) {
                Matcher plainMatcher = PLAIN_SPEAKER.matcher(afterTs);
                if (plainMatcher.find()) {
                    String candidate = plainMatcher.group(1).trim();
                    if (!candidate.isEmpty() && !candidate.contains("http")) {
                        speakerName = candidate;
                        speakerEndLocal = afterTsLocal + plainMatcher.end();
                    }
                }
            }

            String bodyText = trimmedStart.substring(speakerEndLocal).trim();
            raw.add(new Turn(
                    raw.size(),
                    startMs,
                    startMs,
                    tsLabel,
                    speakerName,
                    bodyText,
                    paraStart,
                    paraEnd,
                    contentAbsStart + afterTsLocal,
                    contentAbsStart + speakerEndLocal));
        }

        if (!foundAnyTimestamp) {
            return new ArrayList<>();
        }

        // Compute endMs for each turn using the next timestamped turn or totalDurationMs.
        List<Turn> resolved = new ArrayList<>(raw.size());
        long maxTs = totalDurationMs;
        for (Turn t : raw) {
            if (t.startMs > maxTs) {
                maxTs = t.startMs;
            }
        }
        for (int i = 0; i < raw.size(); i++) {
            Turn t = raw.get(i);
            long endMs = t.startMs;
            if (t.hasTimestamp()) {
                long nextStart = -1L;
                for (int j = i + 1; j < raw.size(); j++) {
                    if (raw.get(j).hasTimestamp() && raw.get(j).startMs > t.startMs) {
                        nextStart = raw.get(j).startMs;
                        break;
                    }
                }
                if (nextStart > t.startMs) {
                    endMs = nextStart;
                } else {
                    endMs = Math.max(t.startMs + 1000L, maxTs);
                }
            }
            resolved.add(new Turn(
                    i,
                    t.startMs,
                    endMs,
                    t.timestampLabel,
                    t.speakerName,
                    t.text,
                    t.paragraphStart,
                    t.paragraphEnd,
                    t.afterTimestampOffset,
                    t.speakerPrefixEnd));
        }
        return resolved;
    }

    private static int findParagraphEnd(String text, int start) {
        int len = text.length();
        int i = start;
        while (i < len) {
            char c = text.charAt(i);
            if (c == '\n') {
                // Break paragraph on blank line OR if the next line starts with a new timestamp
                int next = i + 1;
                if (next >= len) return i;
                char nc = text.charAt(next);
                if (nc == '\n' || nc == '\r') {
                    return i;
                }
                // Check if next line itself begins with [MM:SS]
                int probe = next;
                while (probe < len && (text.charAt(probe) == ' ' || text.charAt(probe) == '\t')) {
                    probe++;
                }
                if (probe < len && text.charAt(probe) == '[') {
                    int endOfProbe = Math.min(len, probe + 12);
                    if (LEADING_TIMESTAMP.matcher(text.substring(probe, endOfProbe)).find()) {
                        return i;
                    }
                }
            }
            i++;
        }
        return len;
    }

    /**
     * Surgically replaces the speaker label of a single turn (by 0-based index) in the
     * canonical Markdown transcript, leaving all other turns and formatting untouched.
     */
    static String replaceTurnSpeaker(@Nullable String transcript, int turnIndex, @Nullable String newSpeakerName) {
        if (transcript == null || transcript.isEmpty()) return transcript == null ? "" : transcript;
        String cleanSpeaker = newSpeakerName == null ? "" : newSpeakerName.trim();
        if (cleanSpeaker.isEmpty()) return transcript;

        List<Turn> turns = parse(transcript, 0L);
        if (turnIndex < 0 || turnIndex >= turns.size()) return transcript;

        Turn target = turns.get(turnIndex);
        if (cleanSpeaker.equals(target.speakerName) && target.speakerPrefixEnd > target.afterTimestampOffset) {
            return transcript;
        }
        String replacement = "**" + cleanSpeaker + ":** ";
        return transcript.substring(0, target.afterTimestampOffset)
                + replacement
                + transcript.substring(target.speakerPrefixEnd);
    }

    /**
     * Finds the 0-based index of the active turn for {@code positionMs}, or {@code -1}
     * if there are no timestamped turns or playback is before the first timestamp.
     */
    static int findActiveTurnIndex(List<Turn> turns, long positionMs) {
        if (turns == null || turns.isEmpty()) return -1;
        int active = -1;
        for (int i = 0; i < turns.size(); i++) {
            Turn t = turns.get(i);
            if (!t.hasTimestamp()) continue;
            if (positionMs >= t.startMs) {
                active = i;
            } else {
                break;
            }
        }
        return active;
    }

    /**
     * Builds a deterministic speaker-name -> palette-slot (0..paletteSize-1) map,
     * preserving the order from {@code recordingSpeakers} first and then any extra
     * speaker names discovered in {@code turns}.
     */
    static Map<String, Integer> buildSpeakerColorSlots(
            @Nullable List<SpeakerMatcher.RecordingSpeaker> recordingSpeakers,
            @Nullable List<Turn> turns,
            int paletteSize) {
        Map<String, Integer> map = new LinkedHashMap<>();
        int size = Math.max(1, paletteSize);
        int nextSlot = 0;
        if (recordingSpeakers != null) {
            for (SpeakerMatcher.RecordingSpeaker s : recordingSpeakers) {
                if (s == null || s.name == null) continue;
                String key = normalizeSpeakerKey(s.name);
                if (!key.isEmpty() && !map.containsKey(key)) {
                    map.put(key, nextSlot % size);
                    nextSlot++;
                }
            }
        }
        if (turns != null) {
            for (Turn t : turns) {
                if (t == null || !t.hasSpeaker()) continue;
                String key = normalizeSpeakerKey(t.speakerName);
                if (!key.isEmpty() && !map.containsKey(key)) {
                    map.put(key, nextSlot % size);
                    nextSlot++;
                }
            }
        }
        return map;
    }

    static int colorSlotFor(Map<String, Integer> colorMap, @Nullable String speakerName) {
        if (colorMap == null || speakerName == null) return -1;
        Integer slot = colorMap.get(normalizeSpeakerKey(speakerName));
        return slot == null ? -1 : slot;
    }

    static String normalizeSpeakerKey(@Nullable String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    /** Counts how many parsed turns currently belong to {@code speakerName} (case-insensitive). */
    static int countTurnsBySpeaker(@Nullable List<Turn> turns, @Nullable String speakerName) {
        if (turns == null || speakerName == null) return 0;
        String key = normalizeSpeakerKey(speakerName);
        if (key.isEmpty()) return 0;
        int count = 0;
        for (Turn t : turns) {
            if (t != null && t.hasSpeaker() && normalizeSpeakerKey(t.speakerName).equals(key)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Returns true if the speaker looks unnamed / unconfirmed (e.g. "Спикер 3" / "Speaker 2"
     * or a diarization cluster that was neither auto-matched nor manually confirmed).
     */
    static boolean isUnrecognizedSpeaker(
            @Nullable SpeakerMatcher.RecordingSpeaker recordingSpeaker,
            @Nullable String speakerName) {
        if (recordingSpeaker != null) {
            if (!recordingSpeaker.confirmed && !recordingSpeaker.autoMatched) {
                return true;
            }
        }
        String key = normalizeSpeakerKey(speakerName);
        return key.matches("(спикер|speaker)\\s+\\d+");
    }

    /**
     * Collects all distinct speaker names present in this recording (from both
     * {@code recordingSpeakers} metadata and parsed {@code turns}), preserving order.
     */
    static List<String> collectDistinctSpeakers(
            @Nullable List<SpeakerMatcher.RecordingSpeaker> recordingSpeakers,
            @Nullable List<Turn> turns) {
        LinkedHashMap<String, String> seen = new LinkedHashMap<>();
        if (recordingSpeakers != null) {
            for (SpeakerMatcher.RecordingSpeaker s : recordingSpeakers) {
                if (s == null || s.name == null) continue;
                String trimmed = s.name.trim();
                String key = normalizeSpeakerKey(trimmed);
                if (!key.isEmpty() && !seen.containsKey(key)) {
                    seen.put(key, trimmed);
                }
            }
        }
        if (turns != null) {
            for (Turn t : turns) {
                if (t == null || !t.hasSpeaker()) continue;
                String trimmed = t.speakerName.trim();
                String key = normalizeSpeakerKey(trimmed);
                if (!key.isEmpty() && !seen.containsKey(key)) {
                    seen.put(key, trimmed);
                }
            }
        }
        return new ArrayList<>(seen.values());
    }

    private static long parseTimestampMs(String p1, String p2, @Nullable String p3) {
        try {
            long a = Long.parseLong(p1);
            long b = Long.parseLong(p2);
            if (p3 != null) {
                long c = Long.parseLong(p3);
                return (a * 3600L + b * 60L + c) * 1000L;
            }
            return (a * 60L + b) * 1000L;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }
}
