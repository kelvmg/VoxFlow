package dev.voxflow.app;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SpeakerMatcherTest {

    @Test
    public void cosineAndCentroidMergingStayNormalized() {
        float[] a = SpeakerMatcher.l2Normalize(new float[]{1f, 0f, 0f, 0f});
        float[] b = SpeakerMatcher.l2Normalize(new float[]{0.8f, 0.6f, 0f, 0f});
        assertEquals(0.8f, SpeakerMatcher.cosineSimilarity(a, b), 1e-4f);

        float[] merged = SpeakerMatcher.mergeCentroid(a, 1, b);
        assertEquals(1.0f, SpeakerMatcher.cosineSimilarity(merged, merged), 1e-4f);
        assertTrue(SpeakerMatcher.cosineSimilarity(merged, a) > 0.9f);
        assertTrue(SpeakerMatcher.cosineSimilarity(merged, b) > 0.9f);
    }

    @Test
    public void matchesHighConfidenceAutoAndMediumSuggestionOneToOne() {
        SpeakerMatcher.SpeakerProfile evgeny = new SpeakerMatcher.SpeakerProfile(
                10L, "Евгений", SpeakerMatcher.l2Normalize(new float[]{1f, 0f, 0f, 0f}), 3, 100L);
        SpeakerMatcher.SpeakerProfile anna = new SpeakerMatcher.SpeakerProfile(
                20L, "Анна", SpeakerMatcher.l2Normalize(new float[]{0f, 1f, 0f, 0f}), 2, 100L);

        // Speaker 0: strong match to Евгений (~0.98 >= 0.74 -> auto-assigned)
        SpeakerMatcher.RecordingSpeaker s0 = new SpeakerMatcher.RecordingSpeaker(
                0, "", SpeakerMatcher.l2Normalize(new float[]{0.98f, 0.18f, 0f, 0f}));
        // Speaker 1: medium match to Анна (~0.64 -> suggestion chip, NOT auto-renamed!)
        SpeakerMatcher.RecordingSpeaker s1 = new SpeakerMatcher.RecordingSpeaker(
                1, "", SpeakerMatcher.l2Normalize(new float[]{0f, 0.64f, 0.768f, 0f}));
        // Speaker 2: unrelated voice
        SpeakerMatcher.RecordingSpeaker s2 = new SpeakerMatcher.RecordingSpeaker(
                2, "", SpeakerMatcher.l2Normalize(new float[]{0f, 0f, 0f, 1f}));

        List<SpeakerMatcher.RecordingSpeaker> discovered = Arrays.asList(s0, s1, s2);
        SpeakerMatcher.matchAndAssign(discovered, Arrays.asList(evgeny, anna), "Спикер");

        assertEquals("Евгений", s0.name);
        assertTrue(s0.autoMatched);
        assertEquals(10L, s0.matchedProfileId);
        assertTrue(s0.matchConfidence > 0.9f);

        assertEquals("Спикер 2", s1.name);
        assertFalse(s1.autoMatched);
        assertEquals("Анна", s1.suggestedName);
        assertEquals(20L, s1.matchedProfileId);
        assertTrue(s1.matchConfidence >= SpeakerMatcher.SUGGEST_MATCH_THRESHOLD
                && s1.matchConfidence < SpeakerMatcher.AUTO_MATCH_THRESHOLD);

        assertEquals("Спикер 3", s2.name);
        assertFalse(s2.autoMatched);
        assertEquals("", s2.suggestedName);
    }

    @Test
    public void renamesSpeakerLabelsAcrossTranscriptWithoutAffectingOthers() {
        String transcript = "[00:00] **Спикер 1:** Привет!\n\n"
                + "[00:05] **Спикер 2:** Добрый день.\n\n"
                + "[00:12] **Спикер 1:** Начинаем встречу.";
        String renamed = SpeakerMatcher.renameSpeakerInTranscript(transcript, "Спикер 1", "Евгений");
        assertTrue(renamed.contains("[00:00] **Евгений:** Привет!"));
        assertTrue(renamed.contains("[00:05] **Спикер 2:** Добрый день."));
        assertTrue(renamed.contains("[00:12] **Евгений:** Начинаем встречу."));
        assertFalse(renamed.contains("Спикер 1"));
    }

    @Test
    public void parsesNativeJsonAndRoundTripsRecordingSpeakersAndYamlFrontmatter() {
        String nativeJson = "{\"segments\":[{\"startMs\":0,\"endMs\":4500,\"speaker\":0},"
                + "{\"startMs\":5000,\"endMs\":9200,\"speaker\":1}],"
                + "\"speakers\":[{\"index\":0,\"embedding\":[1.0,0.0]},"
                + "{\"index\":1,\"embedding\":[0.0,1.0]}]}";

        SpeakerMatcher.NativeDiarization parsed = SpeakerMatcher.parseNativeDiarization(nativeJson);
        assertEquals(2, parsed.segments.size());
        assertEquals(2, parsed.speakers.size());
        assertEquals(5000L, parsed.segments.get(1).startMs);
        assertEquals(1, parsed.segments.get(1).speakerIndex);

        parsed.speakers.get(0).name = "Евгений";
        parsed.speakers.get(0).confirmed = true;
        parsed.speakers.get(1).name = "Анна";
        String encoded = SpeakerMatcher.encodeRecordingSpeakers(parsed.speakers);
        List<SpeakerMatcher.RecordingSpeaker> decoded = SpeakerMatcher.decodeRecordingSpeakers(encoded);
        assertEquals(2, decoded.size());
        assertEquals("Евгений", decoded.get(0).name);
        assertTrue(decoded.get(0).confirmed);
        assertEquals(1.0f, decoded.get(0).embedding[0], 1e-4f);

        // YAML frontmatter includes speakers list
        JournalEntry rec = new JournalEntry(
                3L, JournalEntry.KIND_RECORDING, "Созвон", "[00:00] **Евгений:** Тест",
                "", "", null, 0L, 10_000L, "", "", "GigaAM v4",
                0, "", "", encoded, 1765440000000L, 1765440000000L);
        String md = JournalMarkdownFormatter.formatEntry(rec);
        assertTrue(md.contains("speakers: [\"Евгений\", \"Анна\"]\n"));
    }

    @Test
    public void audioChunkerSplitsDiarizedSegmentsAndFormatsSpeakerLabels() {
        float[] pcm = new float[AudioChunker.SAMPLE_RATE * 10];
        List<SpeakerMatcher.DiarSegment> segs = Arrays.asList(
                new SpeakerMatcher.DiarSegment(0L, 4000L, 0),
                new SpeakerMatcher.DiarSegment(4500L, 9000L, 1));
        List<AudioChunker.Chunk> chunks = AudioChunker.splitByDiarization(pcm, segs);
        assertEquals(2, chunks.size());
        assertEquals(0, chunks.get(0).speakerIndex);
        assertEquals(1, chunks.get(1).speakerIndex);

        String formatted = AudioChunker.formatSegments(Arrays.asList(
                new AudioChunker.Segment(0L, "Первая фраза.", "Евгений"),
                new AudioChunker.Segment(4500L, "Ответ.", "Анна")), false);
        assertEquals("[00:00] **Евгений:** Первая фраза.\n\n[00:04] **Анна:** Ответ.", formatted);
    }

    @Test
    public void recordingHasSpeakerCountsConfirmedAndAutoMatchedButNotUnconfirmedSuggestions() {
        SpeakerMatcher.RecordingSpeaker confirmed = new SpeakerMatcher.RecordingSpeaker(0, "Евгений", new float[]{1f, 0f});
        confirmed.matchedProfileId = 10L;
        confirmed.confirmed = true;

        SpeakerMatcher.RecordingSpeaker unconfirmedSuggestion = new SpeakerMatcher.RecordingSpeaker(1, "Спикер 2", new float[]{0f, 1f});
        unconfirmedSuggestion.matchedProfileId = 20L;
        unconfirmedSuggestion.suggestedName = "Анна";
        unconfirmedSuggestion.confirmed = false;
        unconfirmedSuggestion.autoMatched = false;

        SpeakerMatcher.RecordingSpeaker legacyNamed = new SpeakerMatcher.RecordingSpeaker(2, "Мария", new float[]{0f, 0f});
        legacyNamed.matchedProfileId = -1L;

        List<SpeakerMatcher.RecordingSpeaker> list = Arrays.asList(confirmed, unconfirmedSuggestion, legacyNamed);
        assertTrue(SpeakerMatcher.recordingHasSpeaker(list, 10L, "Евгений"));
        assertTrue(SpeakerMatcher.recordingHasSpeaker(list, 10L, "Другое Имя")); // linked by confirmed profileId
        assertFalse(SpeakerMatcher.recordingHasSpeaker(list, 999L, "евгений"));  // distinct homonym profile ID must not merge
        assertTrue(SpeakerMatcher.recordingHasSpeaker(list, -1L, "евгений"));    // name-only query matches displayed name
        assertTrue(SpeakerMatcher.recordingHasSpeaker(list, 999L, "мария"));     // unlinked legacy speaker matches by name
        assertFalse(SpeakerMatcher.recordingHasSpeaker(list, 20L, "Анна"));      // unconfirmed suggestion must not count
    }

    @Test
    public void autoAssignDisabledKeepsGenericNamesAndGenericHelpersWork() {
        SpeakerMatcher.SpeakerProfile prof = new SpeakerMatcher.SpeakerProfile(
                10L, "Алексей", SpeakerMatcher.l2Normalize(new float[]{1f, 0f, 0f, 0f}), 3, 100L);
        SpeakerMatcher.RecordingSpeaker s0 = new SpeakerMatcher.RecordingSpeaker(
                0, "", SpeakerMatcher.l2Normalize(new float[]{0.99f, 0.10f, 0f, 0f}));

        SpeakerMatcher.matchAndAssign(Collections.singletonList(s0), Collections.singletonList(prof), "Спикер", false);
        assertEquals("Спикер 1", s0.name);
        assertFalse(s0.autoMatched);
        assertEquals("Алексей", s0.suggestedName);
        assertTrue(s0.matchConfidence > 0.9f);

        assertTrue(SpeakerMatcher.isGenericSpeakerName("Спикер 2"));
        assertTrue(SpeakerMatcher.isGenericSpeakerName("speaker 12"));
        assertFalse(SpeakerMatcher.isGenericSpeakerName("Алексей"));

        String next = SpeakerMatcher.nextAvailableGenericName(
                Collections.singletonList(new SpeakerMatcher.RecordingSpeaker(0, "Спикер 1", new float[0])),
                Collections.emptyList(), "Спикер", 0);
        assertEquals("Спикер 2", next);
    }
}
