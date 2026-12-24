package dev.voxflow.app;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * JVM unit tests for the Hex-inspired Fast Keyboard Pack:
 * DeleteSlideController, DictationFixStore, and AppStyleRules.
 */
public class HexKeyboardPackTest {

    // --- DeleteSlideController ---

    @Test
    public void deleteSlide_tapWithoutMoveIsStillAndTap() {
        DeleteSlideController c = new DeleteSlideController(24f, 36f, 20f, 10f);
        c.onDown(500f);
        assertTrue(c.isStill());
        assertTrue(c.isTap());
        assertEquals(0, c.currentWords());

        // Small jitter below slop still counts as tap & still
        assertEquals(0, c.onMove(496f));
        assertTrue(c.isStill());
        assertTrue(c.isTap());
    }

    @Test
    public void deleteSlide_dragLeftSelectsIncrementalWordsAndDragRightCancels() {
        DeleteSlideController c = new DeleteSlideController(24f, 36f, 20f, 10f);
        c.onDown(500f);

        assertEquals(1, c.onMove(476f)); // 24 px left -> 1 word
        assertFalse(c.isStill());
        assertFalse(c.isTap());

        assertEquals(2, c.onMove(440f)); // 60 px left -> 2 words
        assertEquals(3, c.onMove(404f)); // 96 px left -> 3 words

        // Slide back right -> shrinks and cancels without counting as tap
        assertEquals(1, c.onMove(470f));
        assertEquals(0, c.onMove(495f));
        assertFalse(c.isTap());
    }

    @Test
    public void deleteSlide_selectStartForWordsHandlesRussianEnglishPunctuationAndNewlines() {
        String s = "Показ готовим к пятнице на 11:00, ";
        int p1 = DeleteSlideController.selectStartForWords(s, 1);
        assertEquals("Показ готовим к пятнице на ", s.substring(0, p1));

        int p2 = DeleteSlideController.selectStartForWords(s, 2);
        assertEquals("Показ готовим к пятнице ", s.substring(0, p2));

        int p3 = DeleteSlideController.selectStartForWords(s, 3);
        assertEquals("Показ готовим к ", s.substring(0, p3));

        // Exceeding available words clamps cleanly to 0
        assertEquals(0, DeleteSlideController.selectStartForWords(s, 99));

        // Hyphenated and apostrophe words stay whole
        String eng = "Check don't-stop VoxFlow";
        int e1 = DeleteSlideController.selectStartForWords(eng, 1);
        assertEquals("Check don't-stop ", eng.substring(0, e1));
        int e2 = DeleteSlideController.selectStartForWords(eng, 2);
        assertEquals("Check ", eng.substring(0, e2));

        // Trailing newline stops cleanly at newline
        String nl = "Первая строка\n";
        assertEquals("Первая строка", nl.substring(0, DeleteSlideController.selectStartForWords(nl, 1)));

        // Empty / zero safe
        assertEquals(0, DeleteSlideController.selectStartForWords("", 2));
        assertEquals(s.length(), DeleteSlideController.selectStartForWords(s, 0));
    }

    // --- DictationFixStore ---

    @Test
    public void dictationFix_extractsConservativePhraseCorrection() {
        DictationFixStore.FixCandidate cand = DictationFixStore.extractFix(
                "Отправлю сборку вокс флоу завтра",
                "Отправлю сборку VoxFlow завтра");
        assertNotNull(cand);
        assertEquals("вокс флоу", cand.heard);
        assertEquals("VoxFlow", cand.meant);
    }

    @Test
    public void dictationFix_rejectsPureNumericAndBroadRewrites() {
        assertNull(DictationFixStore.extractFix("Встреча в 10:00 завтра", "Встреча в 11:30 завтра"));
        assertNull(DictationFixStore.extractFix("Итого 5 штук", "Итого 6 штук"));
        assertNull(DictationFixStore.extractFix(
                "Совершенно один текст из многих слов",
                "Другая полностью переписанная фраза здесь"));
        assertNull(DictationFixStore.extractFix("Одинаковый текст", "Одинаковый текст"));
    }

    @Test
    public void dictationFix_activatesAtTwoConfirmationsAndRetiresOnContradiction() {
        List<DictationFixStore.LearnedFix> fixes = new ArrayList<>();

        // 1st edit -> pending (not yet active)
        fixes = DictationFixStore.foldObservation(fixes,
                "Отправлю сборку вокс флоу завтра",
                "Отправлю сборку VoxFlow завтра", 1000L);
        assertEquals(1, fixes.size());
        assertEquals(1, fixes.get(0).count);
        assertFalse(fixes.get(0).isActive());
        assertEquals("Посмотри вокс флоу утром",
                DictationFixStore.applyActiveFixes("Посмотри вокс флоу утром", fixes));

        // 2nd identical edit -> active!
        fixes = DictationFixStore.foldObservation(fixes,
                "Проверим вокс флоу сегодня",
                "Проверим VoxFlow сегодня", 2000L);
        assertEquals(1, fixes.size());
        assertEquals(2, fixes.get(0).count);
        assertTrue(fixes.get(0).isActive());
        assertEquals("Посмотри VoxFlow утром",
                DictationFixStore.applyActiveFixes("Посмотри вокс флоу утром", fixes));

        // Reversions / keeping original increments contradictions until rule retires (count <= contradictions)
        fixes = DictationFixStore.foldObservation(fixes,
                "Здесь нужен вокс флоу",
                "Здесь нужен вокс флоу", 3000L);
        assertEquals(1, fixes.get(0).contradictions);
        assertTrue(fixes.get(0).isActive()); // 2 > 1

        fixes = DictationFixStore.foldObservation(fixes,
                "Верни VoxFlow назад",
                "Верни вокс флоу назад", 4000L);
        DictationFixStore.LearnedFix orig = null;
        for (DictationFixStore.LearnedFix f : fixes) {
            if ("вокс флоу".equals(f.heard)) orig = f;
        }
        assertNotNull(orig);
        assertEquals(2, orig.contradictions);
        assertFalse(orig.isActive()); // 2 > 2 is false -> retired!
    }

    @Test
    public void dictationFix_wholeWordBoundariesLongestFirstAndLeadingCase() {
        List<DictationFixStore.LearnedFix> fixes = Arrays.asList(
                new DictationFixStore.LearnedFix("гига", "Giga", 3, 0, true, 100L),
                new DictationFixStore.LearnedFix("гига ам", "GigaAM", 2, 0, true, 200L),
                new DictationFixStore.LearnedFix("прив", "привет", 2, 0, true, 300L),
                new DictationFixStore.LearnedFix("выкл", "вкл", 5, 0, false, 400L)
        );

        // Longest phrase "гига ам" wins over shorter "гига"
        assertEquals("Модель GigaAM готова",
                DictationFixStore.applyActiveFixes("Модель гига ам готова", fixes));

        // Sentence-leading case preserved for lowercase replacement, ignored inside larger words
        assertEquals("Привет, прививка не тронута",
                DictationFixStore.applyActiveFixes("Прив, прививка не тронута", fixes));

        // Disabled fix is never applied
        assertEquals("Статус выкл",
                DictationFixStore.applyActiveFixes("Статус выкл", fixes));
    }

    @Test
    public void dictationFix_jsonRoundTrip() {
        List<DictationFixStore.LearnedFix> in = Arrays.asList(
                new DictationFixStore.LearnedFix("вокс флоу", "VoxFlow", 3, 1, true, 123456L),
                new DictationFixStore.LearnedFix("постгрес", "Postgres", 2, 0, false, 789012L)
        );
        String json = DictationFixStore.encodeJson(in);
        List<DictationFixStore.LearnedFix> out = DictationFixStore.decodeJson(json);
        assertEquals(2, out.size());
        assertEquals("вокс флоу", out.get(0).heard);
        assertEquals("VoxFlow", out.get(0).meant);
        assertEquals(3, out.get(0).count);
        assertEquals(1, out.get(0).contradictions);
        assertTrue(out.get(0).enabled);
        assertEquals(123456L, out.get(0).updatedAt);

        assertEquals("постгрес", out.get(1).heard);
        assertEquals("Postgres", out.get(1).meant);
        assertFalse(out.get(1).enabled);
    }

    // --- AppStyleRules ---

    @Test
    public void appStyleRules_resolveAndJsonRoundTripAndBounds() {
        List<AppStyleRules.Rule> rules = Arrays.asList(
                new AppStyleRules.Rule("org.telegram.messenger", "Telegram", AppStyleRules.MODE_LOCAL, 0),
                new AppStyleRules.Rule("com.google.android.gm", "Gmail", AppStyleRules.MODE_STYLE, 2),
                new AppStyleRules.Rule("com.example.oob", "OOB", AppStyleRules.MODE_STYLE, 99)
        );

        AppStyleRules.Rule tg = AppStyleRules.resolveForPackage("org.telegram.messenger", rules);
        assertNotNull(tg);
        assertTrue(tg.isLocal());
        assertEquals("Telegram", tg.appLabel);

        AppStyleRules.Rule gm = AppStyleRules.resolveForPackage("com.google.android.gm", rules);
        assertNotNull(gm);
        assertFalse(gm.isLocal());
        assertEquals(2, gm.variantIndex);

        AppStyleRules.Rule oob = AppStyleRules.resolveForPackage("com.example.oob", rules);
        assertNotNull(oob);
        assertEquals(VariantStore.COUNT - 1, oob.variantIndex);

        assertNull(AppStyleRules.resolveForPackage("com.unknown.app", rules));
        assertNull(AppStyleRules.resolveForPackage("", rules));
        assertNull(AppStyleRules.resolveForPackage("org.telegram.messenger", Collections.emptyList()));

        String json = AppStyleRules.encodeJson(rules);
        List<AppStyleRules.Rule> decoded = AppStyleRules.decodeJson(json);
        assertEquals(3, decoded.size());
        assertEquals("org.telegram.messenger", decoded.get(0).packageName);
        assertTrue(decoded.get(0).isLocal());
        assertEquals("com.google.android.gm", decoded.get(1).packageName);
        assertFalse(decoded.get(1).isLocal());
        assertEquals(2, decoded.get(1).variantIndex);
    }
}
