package dev.voxflow.app;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests covering the P0-P2 design wave invariants:
 * dialogue offline context isolation, translation-only retry prompt,
 * query-aware search match extraction, and speaker display-name boundaries.
 */
public class DesignWaveP0P2Test {

    @Test
    public void dialogueNetworkContextExcludesLocalOnlyAndPreBoundaryTurns() {
        DialogueTurn offlineTurn1 = new DialogueTurn(1, true, "ru-RU", "zh-CN", "Секретная локальная фраза");
        offlineTurn1.localOnly = true;

        DialogueTurn oldOnlineTurn2 = new DialogueTurn(2, false, "zh-CN", "ru-RU", "旧的句子");
        oldOnlineTurn2.translatedText = "Старая фраза";

        DialogueTurn newOnlineTurn3 = new DialogueTurn(3, true, "ru-RU", "zh-CN", "Новая фраза после включения");
        newOnlineTurn3.translatedText = "开启后的新句子";

        DialogueTurn currentTurn4 = new DialogueTurn(4, true, "ru-RU", "zh-CN", "Текущий вопрос");

        List<DialogueTurn> all = Arrays.asList(offlineTurn1, oldOnlineTurn2, newOnlineTurn3, currentTurn4);

        // Even with boundary = 0, localOnly turn 1 must never enter server context
        List<DialoguePrompt.ContextLine> ctx0 = DialoguePrompt.selectNetworkContext(all, 4, 0);
        assertEquals(2, ctx0.size());
        assertEquals("旧的句子", ctx0.get(0).original);
        assertEquals("Новая фраза после включения", ctx0.get(1).original);

        // With boundary = 3 (translation explicitly re-enabled at turn 3), turns 1 & 2 are excluded
        List<DialoguePrompt.ContextLine> ctx3 = DialoguePrompt.selectNetworkContext(all, 4, 3);
        assertEquals(1, ctx3.size());
        assertEquals("Новая фраза после включения", ctx3.get(0).original);

        // Round-trip via JournalEntry JSON preserves localOnly when reopening saved dialogue
        String encoded = JournalEntry.encodeTurns(all);
        List<DialogueTurn> decoded = JournalEntry.decodeTurns(encoded);
        assertEquals(4, decoded.size());
        assertTrue(decoded.get(0).localOnly);
        assertFalse(decoded.get(2).localOnly);
        List<DialoguePrompt.ContextLine> ctxAfterReopen = DialoguePrompt.selectNetworkContext(decoded, 4, 0);
        for (DialoguePrompt.ContextLine line : ctxAfterReopen) {
            assertFalse(line.original.contains("Секретная локальная фраза"));
        }
    }

    @Test
    public void translationOnlyPromptQuotesTextWithoutStyling() {
        String prompt = PostProcessingLogic.buildTranslationPrompt(
                TranslationSettings.CHINESE, "Не покупай билеты до пятницы.");
        assertTrue(prompt.contains("Simplified Chinese"));
        assertTrue(prompt.contains("\"Не покупай билеты до пятницы.\""));
    }

    @Test
    public void searchMatchFindsRecordingTurnTimestampAndNeverFakesTimestampOnSummary() {
        JournalEntry rec = new JournalEntry(
                1L, JournalEntry.KIND_RECORDING, "План поездки",
                "[00:08] **Анна:** Давайте сверим даты.\n\n[02:19] **Марина:** Не покупай билеты до пятницы.",
                "Обсудили заселение и транспорт до отеля.", "Итоги",
                "/tmp/fake.m4a", 1024L, 180_000L,
                "ru-RU", "", "GigaAM v4",
                0, "", "", "",
                1000L, 1000L);

        // Match in transcript turn -> returns exact turn timestamp 02:19 (139_000 ms)
        JournalSearchMatch turnHit = JournalSearchMatch.findMatch(rec, "билеты");
        assertNotNull(turnHit);
        assertTrue(turnHit.hasTurnTimestamp);
        assertEquals("02:19", turnHit.matchedTimestampLabel);
        assertEquals(139_000L, turnHit.matchedStartMs);
        assertTrue(turnHit.snippet.contains("Марина:"));
        assertTrue(turnHit.snippet.contains("билеты"));

        // Match ONLY in summary -> never fabricates a timestamp
        JournalSearchMatch summaryHit = JournalSearchMatch.findMatch(rec, "транспорт");
        assertNotNull(summaryHit);
        assertFalse(summaryHit.hasTurnTimestamp);
        assertEquals(-1L, summaryHit.matchedStartMs);
        assertTrue(summaryHit.snippet.contains("транспорт"));

        // Match ONLY in title -> never fabricates a timestamp
        JournalSearchMatch titleHit = JournalSearchMatch.findMatch(rec, "поездки");
        assertNotNull(titleHit);
        assertFalse(titleHit.hasTurnTimestamp);
    }

    @Test
    public void displayedSpeakerSearchIgnoresSuggestedNameAndJsonKeys() {
        SpeakerMatcher.RecordingSpeaker s1 = new SpeakerMatcher.RecordingSpeaker(0, "Анна", new float[]{1f, 0f});
        s1.confirmed = true;
        SpeakerMatcher.RecordingSpeaker s2 = new SpeakerMatcher.RecordingSpeaker(1, "Спикер 2", new float[]{0f, 1f});
        s2.suggestedName = "Игорь";
        s2.matchedProfileId = 42L;
        String speakersJson = SpeakerMatcher.encodeRecordingSpeakers(Arrays.asList(s1, s2));

        assertTrue(SpeakerMatcher.matchesDisplayedSpeakerName(speakersJson, "анна"));
        assertFalse(SpeakerMatcher.matchesDisplayedSpeakerName(speakersJson, "игорь"));
        assertFalse(SpeakerMatcher.matchesDisplayedSpeakerName(speakersJson, "matchedprofileid"));
        assertFalse(SpeakerMatcher.matchesDisplayedSpeakerName(speakersJson, "suggestedname"));
        assertFalse(SpeakerMatcher.matchesDisplayedSpeakerName(speakersJson, "embedding"));

        JournalEntry rec = new JournalEntry(
                2L, JournalEntry.KIND_RECORDING, "Встреча", "Текст без имён",
                "", "",
                "", 0L, 60_000L,
                "ru-RU", "", "",
                0, "", "", speakersJson,
                1000L, 1000L);
        assertTrue(JournalStore.matchesSearch(rec, "анна"));
        assertFalse(JournalStore.matchesSearch(rec, "игорь"));
        assertFalse(JournalStore.matchesSearch(rec, "suggestedname"));
        assertNull(JournalSearchMatch.findMatch(rec, "игорь"));
    }
}
