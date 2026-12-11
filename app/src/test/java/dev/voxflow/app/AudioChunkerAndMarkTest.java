package dev.voxflow.app;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class AudioChunkerAndMarkTest {

    @Test
    public void shortRecordingStaysSingleChunk() {
        float[] pcm = new float[12 * AudioChunker.SAMPLE_RATE];
        List<AudioChunker.Chunk> chunks = AudioChunker.split(pcm);
        assertEquals(1, chunks.size());
        assertEquals(0, chunks.get(0).startSample);
        assertEquals(pcm.length, chunks.get(0).endSample);
        assertEquals(0L, chunks.get(0).startMs());
    }

    @Test
    public void longRecordingSplitsInsideQuietPauseWindow() {
        int sr = AudioChunker.SAMPLE_RATE;
        float[] pcm = new float[65 * sr];
        // Fill with constant speech-level energy everywhere except a 1s silence at 22..23s.
        for (int i = 0; i < pcm.length; i++) {
            boolean inPause = i >= 22 * sr && i < 23 * sr;
            pcm[i] = inPause ? 0f : 0.25f;
        }
        List<AudioChunker.Chunk> chunks = AudioChunker.split(pcm);
        assertTrue("Expected at least 3 chunks for 65s", chunks.size() >= 3);
        int firstSplit = chunks.get(0).endSample;
        assertTrue("First split should land inside the 22..23s pause, got " + (firstSplit / (double) sr),
                firstSplit >= 22 * sr && firstSplit <= 23 * sr);
        // Contiguous full coverage check
        int cursor = 0;
        for (AudioChunker.Chunk c : chunks) {
            assertEquals(cursor, c.startSample);
            assertTrue(c.length() > 0);
            cursor = c.endSample;
        }
        assertEquals(pcm.length, cursor);
    }

    @Test
    public void formatSegmentsOmitsTimestampForShortSingleChunkAndAddsForMeetings() {
        String single = AudioChunker.formatSegments(
                Collections.singletonList(new AudioChunker.Segment(0L, "Короткая заметка.")), false);
        assertEquals("Короткая заметка.", single);

        String meeting = AudioChunker.formatSegments(Arrays.asList(
                new AudioChunker.Segment(0L, "Начало обсуждения."),
                new AudioChunker.Segment(24_000L, "Вторая тема встречи."),
                new AudioChunker.Segment(50_000L, "   ")), false);
        assertEquals("[00:00] Начало обсуждения.\n\n[00:24] Вторая тема встречи.", meeting);
    }

    @Test
    public void formatTimeAndBytesProduceReadableLabels() {
        assertEquals("00:00", RecorderMark.formatTime(0L));
        assertEquals("04:12", RecorderMark.formatTime(252_000L));
        assertEquals("1:05:09", RecorderMark.formatTime((3600 + 309) * 1000L));
        assertTrue(RecorderMark.formatBytes(512 * 1024L).contains("КБ"));
        assertTrue(RecorderMark.formatBytes(5 * 1024 * 1024L).contains("МБ"));
    }

    @Test
    public void resampleLinearDownsamples48kTo16kAccurately() {
        float[] input = new float[4800];
        for (int i = 0; i < input.length; i++) input[i] = 0.5f;
        float[] out = AudioChunker.resampleLinear(input, 48_000, 16_000);
        assertEquals(1600, out.length);
        assertEquals(0.5f, out[0], 1e-4f);
        assertEquals(0.5f, out[out.length - 1], 1e-4f);
    }

    @Test
    public void aiTemplatesInjectMarksAndPlaceOutputPlaceholder() {
        for (JournalAiTemplates.Template tpl : JournalAiTemplates.BUILTIN) {
            assertTrue("Template instruction must not contain U+2014",
                    !tpl.instruction.contains("\u2014"));
        }
        String prompt = JournalAiTemplates.buildPromptTemplate(
                JournalAiTemplates.byId(JournalAiTemplates.ID_MEETING).instruction,
                Arrays.asList(new RecorderMark(252_000L, "Согласовали бюджет")));
        assertTrue(prompt.contains("[04:12] Согласовали бюджет"));
        assertTrue(prompt.endsWith("${output}"));
    }
}
