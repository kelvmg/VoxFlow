package dev.voxflow.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java speaker voiceprint matching, centroid averaging, JSON serialization,
 * and transcript speaker renaming for VoxFlow's local speaker database.
 */
final class SpeakerMatcher {
    /** Cosine similarity threshold for automatic speaker naming (CAM++ 192-dim). */
    static final float AUTO_MATCH_THRESHOLD = 0.74f;
    /** Cosine similarity threshold for offering a one-tap name suggestion chip. */
    static final float SUGGEST_MATCH_THRESHOLD = 0.50f;

    static final class SpeakerProfile {
        final long id;
        final String name;
        final float[] embedding;
        final int sampleCount;
        final long updatedAt;

        SpeakerProfile(long id, String name, float[] embedding, int sampleCount, long updatedAt) {
            this.id = id;
            this.name = name == null ? "" : name.trim();
            this.embedding = embedding == null ? new float[0] : embedding;
            this.sampleCount = Math.max(1, sampleCount);
            this.updatedAt = updatedAt;
        }
    }

    static final class RecordingSpeaker {
        final int index;
        String name;
        final float[] embedding;
        long matchedProfileId;
        String suggestedName;
        float matchConfidence;
        boolean autoMatched;
        boolean confirmed;

        RecordingSpeaker(int index, String name, float[] embedding) {
            this.index = index;
            this.name = name == null ? "" : name;
            this.embedding = embedding == null ? new float[0] : embedding;
            this.matchedProfileId = -1L;
            this.suggestedName = "";
            this.matchConfidence = 0f;
            this.autoMatched = false;
            this.confirmed = false;
        }
    }

    static final class DiarSegment {
        final long startMs;
        final long endMs;
        final int speakerIndex;

        DiarSegment(long startMs, long endMs, int speakerIndex) {
            this.startMs = Math.max(0L, startMs);
            this.endMs = Math.max(this.startMs, endMs);
            this.speakerIndex = Math.max(0, speakerIndex);
        }
    }

    static final class NativeDiarization {
        final List<DiarSegment> segments;
        final List<RecordingSpeaker> speakers;

        NativeDiarization(List<DiarSegment> segments, List<RecordingSpeaker> speakers) {
            this.segments = segments;
            this.speakers = speakers;
        }
    }

    private static final class Candidate {
        final int speakerPos;
        final int profilePos;
        final float score;

        Candidate(int speakerPos, int profilePos, float score) {
            this.speakerPos = speakerPos;
            this.profilePos = profilePos;
            this.score = score;
        }
    }

    private SpeakerMatcher() {}

    static float cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) return 0f;
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            double x = a[i];
            double y = b[i];
            dot += x * y;
            normA += x * x;
            normB += y * y;
        }
        if (normA <= 1e-12 || normB <= 1e-12) return 0f;
        double sim = dot / Math.sqrt(normA * normB);
        return (float) Math.max(-1.0, Math.min(1.0, sim));
    }

    static float[] l2Normalize(float[] v) {
        if (v == null || v.length == 0) return new float[0];
        double normSq = 0.0;
        for (float x : v) normSq += (double) x * (double) x;
        float[] out = new float[v.length];
        if (normSq <= 1e-12) return out;
        float inv = (float) (1.0 / Math.sqrt(normSq));
        for (int i = 0; i < v.length; i++) out[i] = v[i] * inv;
        return out;
    }

    /**
     * Updates a stored speaker voiceprint centroid with a newly confirmed voiceprint
     * using weighted averaging and L2 re-normalization.
     */
    static float[] mergeCentroid(float[] existing, int sampleCount, float[] incoming) {
        if (incoming == null || incoming.length == 0) return existing == null ? new float[0] : existing;
        if (existing == null || existing.length != incoming.length) return l2Normalize(incoming);
        // Cap effective history weight at 4 so recent voiceprints adapt quickly.
        int w = Math.max(1, Math.min(sampleCount, 4));
        float[] merged = new float[existing.length];
        for (int i = 0; i < existing.length; i++) {
            merged[i] = (existing[i] * w + incoming[i]) / (w + 1f);
        }
        return l2Normalize(merged);
    }

    /**
     * Matches discovered recording speakers 1-to-1 against saved voice profiles by
     * highest cosine similarity. High-confidence matches auto-name the speaker;
     * medium-confidence matches attach a suggestion chip.
     */
    static void matchAndAssign(
            List<RecordingSpeaker> speakers,
            List<SpeakerProfile> profiles,
            String defaultSpeakerPrefix) {
        matchAndAssign(speakers, profiles, defaultSpeakerPrefix, true);
    }

    /**
     * Matches discovered recording speakers 1-to-1 against saved voice profiles by
     * highest cosine similarity. When {@code allowAutoAssign} is true, high-confidence
     * matches ({@code >= 0.74}) auto-name the speaker; medium-confidence matches
     * ({@code 0.50..0.73}) or all matches when auto-assign is disabled attach a
     * non-destructive suggestion chip while keeping {@code Speaker N} in the transcript.
     */
    static void matchAndAssign(
            List<RecordingSpeaker> speakers,
            List<SpeakerProfile> profiles,
            String defaultSpeakerPrefix,
            boolean allowAutoAssign) {
        if (speakers == null) return;
        String prefix = (defaultSpeakerPrefix == null || defaultSpeakerPrefix.trim().isEmpty())
                ? "Speaker" : defaultSpeakerPrefix.trim();
        for (RecordingSpeaker s : speakers) {
            if (s.name == null || s.name.trim().isEmpty()) {
                s.name = prefix + " " + (s.index + 1);
            }
        }
        if (profiles == null || profiles.isEmpty()) return;

        List<Candidate> candidates = new ArrayList<>();
        for (int si = 0; si < speakers.size(); si++) {
            RecordingSpeaker spk = speakers.get(si);
            if (spk.embedding.length == 0) continue;
            for (int pi = 0; pi < profiles.size(); pi++) {
                SpeakerProfile prof = profiles.get(pi);
                if (prof.embedding.length != spk.embedding.length) continue;
                float score = cosineSimilarity(spk.embedding, prof.embedding);
                if (score >= SUGGEST_MATCH_THRESHOLD) {
                    candidates.add(new Candidate(si, pi, score));
                }
            }
        }
        Collections.sort(candidates, (a, b) -> Float.compare(b.score, a.score));

        boolean[] usedSpeaker = new boolean[speakers.size()];
        boolean[] usedProfile = new boolean[profiles.size()];

        for (Candidate c : candidates) {
            if (usedSpeaker[c.speakerPos] || usedProfile[c.profilePos]) continue;
            usedSpeaker[c.speakerPos] = true;
            usedProfile[c.profilePos] = true;

            RecordingSpeaker spk = speakers.get(c.speakerPos);
            SpeakerProfile prof = profiles.get(c.profilePos);
            spk.matchedProfileId = prof.id;
            spk.suggestedName = prof.name;
            spk.matchConfidence = c.score;
            if (allowAutoAssign && c.score >= AUTO_MATCH_THRESHOLD) {
                spk.name = prof.name;
                spk.autoMatched = true;
            }
        }
    }

    /** True for default unnamed labels like "Спикер 2" or "Speaker 1" that must never be saved to Voice DB. */
    static boolean isGenericSpeakerName(String name) {
        if (name == null) return false;
        String norm = name.trim().toLowerCase(java.util.Locale.ROOT);
        return norm.matches("(спикер|speaker)\\s+\\d+");
    }

    /** Picks a non-colliding generic label such as "Спикер 2" when resetting a wrong auto-match. */
    static String nextAvailableGenericName(
            List<RecordingSpeaker> speakers,
            List<TranscriptTurns.Turn> turns,
            String defaultSpeakerPrefix,
            int preferredZeroBasedIndex) {
        String prefix = (defaultSpeakerPrefix == null || defaultSpeakerPrefix.trim().isEmpty())
                ? "Speaker" : defaultSpeakerPrefix.trim();
        java.util.Set<String> used = new java.util.HashSet<>();
        if (speakers != null) {
            for (RecordingSpeaker s : speakers) {
                if (s != null && s.name != null) {
                    used.add(s.name.trim().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        if (turns != null) {
            for (TranscriptTurns.Turn t : turns) {
                if (t != null && t.hasSpeaker()) {
                    used.add(t.speakerName.trim().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        String preferred = prefix + " " + (Math.max(0, preferredZeroBasedIndex) + 1);
        if (!used.contains(preferred.toLowerCase(java.util.Locale.ROOT))) {
            return preferred;
        }
        for (int n = 1; n <= 99; n++) {
            String cand = prefix + " " + n;
            if (!used.contains(cand.toLowerCase(java.util.Locale.ROOT))) {
                return cand;
            }
        }
        return preferred;
    }

    /**
     * Replaces speaker label prefixes across a formatted transcript while preserving
     * timestamps and the spoken text itself.
     */
    static String renameSpeakerInTranscript(String transcript, String oldName, String newName) {
        if (transcript == null || transcript.isEmpty()) return transcript == null ? "" : transcript;
        if (oldName == null || oldName.trim().isEmpty()
                || newName == null || newName.trim().isEmpty()
                || oldName.trim().equals(newName.trim())) {
            return transcript;
        }
        String from = oldName.trim();
        String to = newName.trim();
        String boldFrom = "**" + from + ":**";
        String boldTo = "**" + to + ":**";
        String out = transcript.replace(boldFrom, boldTo);

        // Also handle unbolded "[00:18] OldName:" or line-start "OldName:" if manually edited.
        Pattern plain = Pattern.compile("(?m)(^|\\]\\s+)" + Pattern.quote(from) + ":");
        out = plain.matcher(out).replaceAll("$1" + Matcher.quoteReplacement(to) + ":");
        return out;
    }

    static NativeDiarization parseNativeDiarization(String json) {
        List<DiarSegment> segments = new ArrayList<>();
        List<RecordingSpeaker> speakers = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) {
            return new NativeDiarization(segments, speakers);
        }
        try {
            JSONObject root = new JSONObject(json);
            JSONArray segArr = root.optJSONArray("segments");
            if (segArr != null) {
                for (int i = 0; i < segArr.length(); i++) {
                    JSONObject o = segArr.optJSONObject(i);
                    if (o == null) continue;
                    segments.add(new DiarSegment(
                            o.optLong("startMs", 0L),
                            o.optLong("endMs", 0L),
                            o.optInt("speaker", 0)));
                }
            }
            JSONArray spkArr = root.optJSONArray("speakers");
            if (spkArr != null) {
                for (int i = 0; i < spkArr.length(); i++) {
                    JSONObject o = spkArr.optJSONObject(i);
                    if (o == null) continue;
                    int idx = o.optInt("index", i);
                    float[] emb = decodeEmbeddingArray(o.optJSONArray("embedding"));
                    speakers.add(new RecordingSpeaker(idx, "", emb));
                }
            }
        } catch (JSONException ignored) {
        }
        return new NativeDiarization(segments, speakers);
    }

    static String encodeEmbedding(float[] embedding) {
        JSONArray arr = new JSONArray();
        if (embedding != null) {
            for (float v : embedding) {
                try {
                    arr.put(Float.isFinite(v) ? (double) v : 0.0);
                } catch (JSONException ignored) {
                }
            }
        }
        return arr.toString();
    }

    static float[] decodeEmbedding(String json) {
        if (json == null || json.trim().isEmpty()) return new float[0];
        try {
            return decodeEmbeddingArray(new JSONArray(json));
        } catch (JSONException e) {
            return new float[0];
        }
    }

    private static float[] decodeEmbeddingArray(JSONArray arr) {
        if (arr == null || arr.length() == 0) return new float[0];
        float[] out = new float[arr.length()];
        for (int i = 0; i < arr.length(); i++) {
            out[i] = (float) arr.optDouble(i, 0.0);
        }
        return out;
    }

    static String encodeRecordingSpeakers(List<RecordingSpeaker> speakers) {
        JSONArray arr = new JSONArray();
        if (speakers == null) return arr.toString();
        for (RecordingSpeaker s : speakers) {
            if (s == null) continue;
            JSONObject o = new JSONObject();
            try {
                o.put("index", s.index);
                o.put("name", s.name);
                o.put("matchedProfileId", s.matchedProfileId);
                o.put("suggestedName", s.suggestedName == null ? "" : s.suggestedName);
                o.put("matchConfidence", (double) s.matchConfidence);
                o.put("autoMatched", s.autoMatched);
                o.put("confirmed", s.confirmed);
                JSONArray emb = new JSONArray();
                for (float v : s.embedding) {
                    emb.put(Float.isFinite(v) ? (double) v : 0.0);
                }
                o.put("embedding", emb);
                arr.put(o);
            } catch (JSONException ignored) {
            }
        }
        return arr.toString();
    }

    static boolean recordingHasSpeaker(List<RecordingSpeaker> speakers, long profileId, String profileName) {
        if (speakers == null || speakers.isEmpty()) return false;
        String cleanName = profileName == null ? "" : profileName.trim();
        for (RecordingSpeaker s : speakers) {
            if (s == null) continue;
            if (profileId > 0) {
                if (s.matchedProfileId == profileId && (s.confirmed || s.autoMatched)) {
                    return true;
                }
                // Never merge distinct homonym profiles by display name when an explicit
                // profile ID is already bound to a different person.
                if (s.matchedProfileId > 0 && s.matchedProfileId != profileId) {
                    continue;
                }
            }
            if (!cleanName.isEmpty() && s.name != null && s.name.trim().equalsIgnoreCase(cleanName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether any displayed speaker name in {@code speakersJson} matches
     * {@code lowerNeedle}. Strictly ignores {@code suggestedName}, embeddings,
     * and JSON field names.
     */
    static boolean matchesDisplayedSpeakerName(String speakersJson, String lowerNeedle) {
        if (speakersJson == null || speakersJson.trim().isEmpty()
                || lowerNeedle == null || lowerNeedle.isEmpty()) {
            return false;
        }
        List<RecordingSpeaker> speakers = decodeRecordingSpeakers(speakersJson);
        for (RecordingSpeaker s : speakers) {
            if (s != null && s.name != null && !s.name.trim().isEmpty()
                    && s.name.trim().toLowerCase(java.util.Locale.ROOT).contains(lowerNeedle)) {
                return true;
            }
        }
        return false;
    }

    static List<RecordingSpeaker> decodeRecordingSpeakers(String json) {
        List<RecordingSpeaker> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                RecordingSpeaker s = new RecordingSpeaker(
                        o.optInt("index", i),
                        o.optString("name", ""),
                        decodeEmbeddingArray(o.optJSONArray("embedding")));
                s.matchedProfileId = o.optLong("matchedProfileId", -1L);
                s.suggestedName = o.optString("suggestedName", "");
                s.matchConfidence = (float) o.optDouble("matchConfidence", 0.0);
                s.autoMatched = o.optBoolean("autoMatched", false);
                s.confirmed = o.optBoolean("confirmed", false);
                out.add(s);
            }
        } catch (JSONException ignored) {
        }
        return out;
    }
}
