package dev.voxflow.app;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TranscriptTurnsTest {

    @Test
    public void parsesTimestampedTurnsWithBoldSpeakersAndComputesEndTimes() {
        String md = "[00:08] **Алексей:** Давайте сверим статус.\n\n"
                + "[02:19] **Мария:** По серверу прогнали нагрузку.\n\n"
                + "[04:45] **Игорь:** Зафиксируем дату запуска.";

        List<TranscriptTurns.Turn> turns = TranscriptTurns.parse(md, 520_000L);
        assertEquals(3, turns.size());

        assertEquals(8_000L, turns.get(0).startMs);
        assertEquals(139_000L, turns.get(0).endMs);
        assertEquals("00:08", turns.get(0).timestampLabel);
        assertEquals("Алексей", turns.get(0).speakerName);
        assertEquals("Давайте сверим статус.", turns.get(0).text);

        assertEquals(139_000L, turns.get(1).startMs);
        assertEquals(285_000L, turns.get(1).endMs);
        assertEquals("02:19", turns.get(1).timestampLabel);
        assertEquals("Мария", turns.get(1).speakerName);
        assertEquals("По серверу прогнали нагрузку.", turns.get(1).text);

        assertEquals(285_000L, turns.get(2).startMs);
        assertEquals(520_000L, turns.get(2).endMs);
        assertEquals("Игорь", turns.get(2).speakerName);
    }

    @Test
    public void parsesHourTimestampsAndTurnsWithoutSpeakers() {
        String md = "[00:00] Первая часть встречи.\n\n[1:05:12] Вторая часть после перерыва.";
        List<TranscriptTurns.Turn> turns = TranscriptTurns.parse(md, 4_000_000L);
        assertEquals(2, turns.size());
        assertEquals(0L, turns.get(0).startMs);
        assertFalse(turns.get(0).hasSpeaker());
        assertEquals("Первая часть встречи.", turns.get(0).text);

        assertEquals(3_912_000L, turns.get(1).startMs);
        assertEquals("1:05:12", turns.get(1).timestampLabel);
        assertEquals("Вторая часть после перерыва.", turns.get(1).text);
    }

    @Test
    public void returnsEmptyForPlainTranscriptWithoutTimestamps() {
        String plain = "Обычный текст без таймкодов.\n\nВторой абзац.";
        assertTrue(TranscriptTurns.parse(plain, 60_000L).isEmpty());
    }

    @Test
    public void replaceTurnSpeakerUpdatesOnlyTargetTurnAndPreservesAllOthers() {
        String md = "[00:08] **Алексей:** Первый блок.\n\n"
                + "[02:19] **Мария:** Реплика, где диаризация ошиблась.\n\n"
                + "[04:45] **Мария:** Настоящая реплика Марии.";

        String updated = TranscriptTurns.replaceTurnSpeaker(md, 1, "Игорь");

        String expected = "[00:08] **Алексей:** Первый блок.\n\n"
                + "[02:19] **Игорь:** Реплика, где диаризация ошиблась.\n\n"
                + "[04:45] **Мария:** Настоящая реплика Марии.";
        assertEquals(expected, updated);
    }

    @Test
    public void replaceTurnSpeakerInsertsSpeakerWhenTurnHadNone() {
        String md = "[00:00] Вступление без имени.\n\n[00:30] **Алексей:** Основной блок.";
        String updated = TranscriptTurns.replaceTurnSpeaker(md, 0, "Елена");
        assertEquals("[00:00] **Елена:** Вступление без имени.\n\n[00:30] **Алексей:** Основной блок.", updated);
    }

    @Test
    public void findActiveTurnIndexTracksPlaybackPositionAccurately() {
        String md = "[00:10] **Алексей:** Раз.\n\n[01:00] **Мария:** Два.\n\n[02:30] **Игорь:** Три.";
        List<TranscriptTurns.Turn> turns = TranscriptTurns.parse(md, 200_000L);

        assertEquals(-1, TranscriptTurns.findActiveTurnIndex(turns, 5_000L));
        assertEquals(0, TranscriptTurns.findActiveTurnIndex(turns, 10_000L));
        assertEquals(0, TranscriptTurns.findActiveTurnIndex(turns, 59_999L));
        assertEquals(1, TranscriptTurns.findActiveTurnIndex(turns, 60_000L));
        assertEquals(1, TranscriptTurns.findActiveTurnIndex(turns, 149_000L));
        assertEquals(2, TranscriptTurns.findActiveTurnIndex(turns, 150_000L));
        assertEquals(2, TranscriptTurns.findActiveTurnIndex(turns, 199_000L));
    }

    @Test
    public void speakerColorSlotsAndDistinctSpeakersStayDeterministic() {
        SpeakerMatcher.RecordingSpeaker s0 = new SpeakerMatcher.RecordingSpeaker(0, "Алексей", new float[0]);
        SpeakerMatcher.RecordingSpeaker s1 = new SpeakerMatcher.RecordingSpeaker(1, "Мария", new float[0]);
        String md = "[00:00] **Алексей:** Привет.\n\n[00:15] **Мария:** Привет.\n\n[00:30] **Елена:** Я подключилась.";
        List<TranscriptTurns.Turn> turns = TranscriptTurns.parse(md, 60_000L);

        Map<String, Integer> slots = TranscriptTurns.buildSpeakerColorSlots(Arrays.asList(s0, s1), turns, 6);
        assertEquals(0, TranscriptTurns.colorSlotFor(slots, "Алексей"));
        assertEquals(1, TranscriptTurns.colorSlotFor(slots, "мария"));
        assertEquals(2, TranscriptTurns.colorSlotFor(slots, "Елена"));

        List<String> distinct = TranscriptTurns.collectDistinctSpeakers(Arrays.asList(s0, s1), turns);
        assertEquals(Arrays.asList("Алексей", "Мария", "Елена"), distinct);
    }

    @Test
    public void aiTemplatesIncludeTimestampGuidanceForStructuredSummariesOnly() {
        assertTrue(JournalAiTemplates.byId(JournalAiTemplates.ID_MEETING).instruction.contains("[MM:SS]"));
        assertTrue(JournalAiTemplates.byId(JournalAiTemplates.ID_TASKS).instruction.contains("[MM:SS]"));
        assertTrue(JournalAiTemplates.byId(JournalAiTemplates.ID_BRIEF).instruction.contains("[MM:SS]"));
        assertFalse(JournalAiTemplates.byId(JournalAiTemplates.ID_CLEAN).instruction.contains("[MM:SS]"));
    }

    @Test
    public void countTurnsAndUnrecognizedSpeakerDetectionWork() {
        String md = "[00:00] **Спикер 3:** Раз.\n\n[00:15] **Алексей:** Два.\n\n[00:30] **спикер 3:** Три.";
        List<TranscriptTurns.Turn> turns = TranscriptTurns.parse(md, 60_000L);
        assertEquals(2, TranscriptTurns.countTurnsBySpeaker(turns, "Спикер 3"));
        assertEquals(1, TranscriptTurns.countTurnsBySpeaker(turns, "Алексей"));

        SpeakerMatcher.RecordingSpeaker unconfirmed = new SpeakerMatcher.RecordingSpeaker(2, "Спикер 3", new float[0]);
        assertTrue(TranscriptTurns.isUnrecognizedSpeaker(unconfirmed, "Спикер 3"));

        SpeakerMatcher.RecordingSpeaker confirmed = new SpeakerMatcher.RecordingSpeaker(0, "Алексей", new float[0]);
        confirmed.confirmed = true;
        assertFalse(TranscriptTurns.isUnrecognizedSpeaker(confirmed, "Алексей"));

        assertTrue(TranscriptTurns.isUnrecognizedSpeaker(null, "Speaker 2"));
        assertFalse(TranscriptTurns.isUnrecognizedSpeaker(null, "Мария"));
    }
}
