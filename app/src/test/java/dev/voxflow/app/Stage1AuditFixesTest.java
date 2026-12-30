package dev.voxflow.app;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression unit tests for Stage 1 audit fixes (including Round 2 hardening):
 * - MarkdownMirror live frontmatter ownership checks, URI registry, and fail-closed full backup reads
 * - JournalStore pending-recording recovery serialization
 * - DeleteSlideController 2D vertical cancellation (including simultaneous X/Y threshold crossing),
 *   absolute cursor math, and exact selection range + text verification
 * - DictationRangeGuard strict deferred selection matching
 * - Sensitive editor detection (password fields and IME_FLAG_NO_PERSONALIZED_LEARNING)
 * - Manifest backup / cloud extraction hardening
 */
public class Stage1AuditFixesTest {

    @Test
    public void markdownOwnershipAcceptsVoxFlowFrontmatterAndRejectsForeignFiles() {
        long ts = 1765440000000L;
        JournalEntry note = new JournalEntry(
                42L, JournalEntry.KIND_NOTE, "План", "Текст",
                "", "", null, 0L, 0L, "", "", "", 0, "", "", ts, ts);
        String generated = JournalMarkdownFormatter.formatEntry(note);

        assertTrue(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(generated, JournalEntry.KIND_NOTE, 42L));
        // CRLF + UTF-8 BOM variant
        assertTrue(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(
                "\uFEFF" + generated.replace("\n", "\r\n"), JournalEntry.KIND_NOTE, 42L));

        // Wrong ID or wrong kind must be rejected
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(generated, JournalEntry.KIND_NOTE, 43L));
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(generated, JournalEntry.KIND_RECORDING, 42L));

        // Unrelated user file sharing "_42.md" suffix without VoxFlow frontmatter
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(
                "# Проект 42\nЛичные заметки пользователя\n", JournalEntry.KIND_NOTE, 42L));

        // Frontmatter without source: VoxFlow must be rejected
        String foreignYaml = "---\nid: 42\ntype: note\ntitle: \"Other\"\n---\n\nBody\n";
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(foreignYaml, JournalEntry.KIND_NOTE, 42L));

        // Nested / indented YAML block scalar spoofing keys MUST be rejected (C1)
        String nestedSpoof = "---\nsource: Other\nexample: |\n  id: 42\n  type: note\n  source: VoxFlow\n---\n\nBody\n";
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(nestedSpoof, JournalEntry.KIND_NOTE, 42L));

        // Conflicting top-level id (id: 43 plus indented id: 42) MUST be rejected (C1)
        String conflictingId = "---\nid: 43\ntype: note\nsource: VoxFlow\nnested:\n  id: 42\n---\n\nBody\n";
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(conflictingId, JournalEntry.KIND_NOTE, 42L));

        // Duplicate conflicting top-level keys MUST be rejected
        String duplicateKey = "---\nid: 42\nid: 43\ntype: note\nsource: VoxFlow\n---\n\nBody\n";
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(duplicateKey, JournalEntry.KIND_NOTE, 42L));

        // Quoted or spaced conflicting keys MUST be rejected (Round 3 C1)
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(
                "---\nid: 42\ntype: note\nsource: VoxFlow\n\"id\": 43\n---\n", JournalEntry.KIND_NOTE, 42L));
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(
                "---\nid: 42\ntype: note\nsource: VoxFlow\nid : 43\n---\n", JournalEntry.KIND_NOTE, 42L));
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(
                "---\nid: 42\ntype: note\nsource: VoxFlow\n'source': Other\n---\n", JournalEntry.KIND_NOTE, 42L));
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown(
                "---\nid: 42\ntype: note\nsource: VoxFlow\ntype : recording\n---\n", JournalEntry.KIND_NOTE, 42L));

        // Empty frontmatter must return false without throwing StringIndexOutOfBoundsException
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown("---\n---\n", JournalEntry.KIND_NOTE, 42L));
        assertFalse(JournalMarkdownFormatter.isVoxFlowOwnedMarkdown("---\n---", JournalEntry.KIND_NOTE, 42L));
    }

    @Test
    public void markdownOwnershipClassificationDistinguishesForeignFromReadErrorAndLongHeader() {
        long ts = 1765440000000L;
        JournalEntry note = new JournalEntry(
                42L, JournalEntry.KIND_NOTE, "План", "Текст",
                "", "", null, 0L, 0L, "", "", "", 0, "", "", ts, ts);
        byte[] validBytes = JournalMarkdownFormatter.formatEntry(note).getBytes(StandardCharsets.UTF_8);

        assertEquals(MarkdownMirror.OwnershipStatus.OWNED,
                MarkdownMirror.classifyOwnershipFromStream(
                        new ByteArrayInputStream(validBytes), JournalEntry.KIND_NOTE, 42L, 32 * 1024));

        byte[] foreignBytes = "# User file\nNo frontmatter\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(MarkdownMirror.OwnershipStatus.NOT_OWNED,
                MarkdownMirror.classifyOwnershipFromStream(
                        new ByteArrayInputStream(foreignBytes), JournalEntry.KIND_NOTE, 42L, 32 * 1024));

        // Long frontmatter exceeding probe limit -> UNVERIFIED_READ_ERROR (not NOT_OWNED!)
        StringBuilder hugeFrontmatter = new StringBuilder("---\nid: 42\ntype: note\ntitle: \"");
        for (int i = 0; i < 300; i++) hugeFrontmatter.append("abcdefghij");
        hugeFrontmatter.append("\"\nsource: VoxFlow\n---\n\nBody\n");
        byte[] hugeBytes = hugeFrontmatter.toString().getBytes(StandardCharsets.UTF_8);
        assertEquals(MarkdownMirror.OwnershipStatus.UNVERIFIED_READ_ERROR,
                MarkdownMirror.classifyOwnershipFromStream(
                        new ByteArrayInputStream(hugeBytes), JournalEntry.KIND_NOTE, 42L, 512));
        // With full 32 KiB probe limit, the same long header is recognized as OWNED
        assertEquals(MarkdownMirror.OwnershipStatus.OWNED,
                MarkdownMirror.classifyOwnershipFromStream(
                        new ByteArrayInputStream(hugeBytes), JournalEntry.KIND_NOTE, 42L, 32 * 1024));

        // Truncated probe landing right on "---" of "---more: value" followed by conflicting id: 43
        // MUST return UNVERIFIED_READ_ERROR, NEVER OWNED (Round 3 C1/I9)
        String prefix = "---\nid: 42\ntype: note\nsource: VoxFlow\npad: \"";
        int probeLimit = 256;
        int padLen = probeLimit - prefix.length() - 2 - 3; // "\"\n" + "---" right at probeLimit
        StringBuilder boundaryDoc = new StringBuilder(prefix);
        for (int i = 0; i < padLen; i++) boundaryDoc.append('x');
        boundaryDoc.append("\"\n---more: value\nid: 43\n---\n\nBody\n");
        byte[] boundaryBytes = boundaryDoc.toString().getBytes(StandardCharsets.UTF_8);
        assertEquals(MarkdownMirror.OwnershipStatus.UNVERIFIED_READ_ERROR,
                MarkdownMirror.classifyOwnershipFromStream(
                        new ByteArrayInputStream(boundaryBytes), JournalEntry.KIND_NOTE, 42L, probeLimit));
        assertEquals(MarkdownMirror.OwnershipStatus.NOT_OWNED,
                MarkdownMirror.classifyOwnershipFromStream(
                        new ByteArrayInputStream(boundaryBytes), JournalEntry.KIND_NOTE, 42L, 32 * 1024));

        // Stream IOException or null -> UNVERIFIED_READ_ERROR
        assertEquals(MarkdownMirror.OwnershipStatus.UNVERIFIED_READ_ERROR,
                MarkdownMirror.classifyOwnershipFromStream(null, JournalEntry.KIND_NOTE, 42L, 32 * 1024));
        InputStream failing = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("read denied");
            }
        };
        assertEquals(MarkdownMirror.OwnershipStatus.UNVERIFIED_READ_ERROR,
                MarkdownMirror.classifyOwnershipFromStream(failing, JournalEntry.KIND_NOTE, 42L, 32 * 1024));
    }

    @Test
    public void markdownOwnedUriRegistryRoundTripsCleanly() {
        String treeA = "content://com.android.externalstorage.documents/tree/primary%3AVoxFlowA";
        String treeB = "content://com.android.externalstorage.documents/tree/primary%3AVoxFlowB";
        String docA = treeA + "/document/primary%3AVoxFlowA%2FNotes%2F2026_a_42.md";
        String docB = treeB + "/document/primary%3AVoxFlowB%2FNotes%2F2026_a_42.md";

        // Tree scoping isolates folders and prevents cross-folder deletion (Round 4 I9)
        assertTrue(MarkdownMirror.isUriInsideTree(treeA, docA));
        assertFalse(MarkdownMirror.isUriInsideTree(treeB, docA));
        assertFalse(MarkdownMirror.isUriInsideTree(treeA, docB));
        assertFalse(MarkdownMirror.isUriInsideTree(treeA, treeA));
        assertFalse(MarkdownMirror.isUriInsideTree("", docA));

        String keyA = MarkdownMirror.ownerKey(treeA, JournalEntry.KIND_NOTE, 42L);
        String keyB = MarkdownMirror.ownerKey(treeB, JournalEntry.KIND_NOTE, 42L);
        assertFalse(keyA.equals(keyB));

        Map<String, Set<String>> reg = new HashMap<>();
        reg.put(keyA, new HashSet<>(Arrays.asList(docA)));
        reg.put(keyB, new HashSet<>(Arrays.asList(docB)));

        String json = MarkdownMirror.encodeOwnedUriRegistry(reg);
        Map<String, Set<String>> decoded = MarkdownMirror.decodeOwnedUriRegistry(json);
        assertEquals(2, decoded.size());
        assertEquals(1, decoded.get(keyA).size());
        assertEquals(1, decoded.get(keyB).size());
        assertTrue(MarkdownMirror.decodeOwnedUriRegistry("").isEmpty());
        assertTrue(MarkdownMirror.decodeOwnedUriRegistry("{bad json").isEmpty());

        // Queued async task staleness check (Round 5 Critical I9)
        assertTrue(MarkdownMirror.isTreeStillActive(3L, 3L, treeA, treeA));
        assertFalse(MarkdownMirror.isTreeStillActive(3L, 4L, treeA, treeA));
        assertFalse(MarkdownMirror.isTreeStillActive(3L, 3L, treeA, treeB));
        assertFalse(MarkdownMirror.isTreeStillActive(3L, 3L, treeA, null));

        // Deletion confirmation fails closed when DocumentFile returns (false, false) on error (Round 5 Important I9)
        assertTrue(MarkdownMirror.isDeleteConfirmed(true, false));
        assertFalse(MarkdownMirror.isDeleteConfirmed(false, false));
        assertFalse(MarkdownMirror.isDeleteConfirmed(true, true));
        assertFalse(MarkdownMirror.isDeleteConfirmed(false, true));
    }

    @Test
    public void folderSwitchDuringReadBlocksSubsequentMutationAtomically() throws Exception {
        final Object lock = new Object();
        final java.util.concurrent.atomic.AtomicLong epoch = new java.util.concurrent.atomic.AtomicLong(1L);
        final java.util.concurrent.atomic.AtomicReference<String> activeTree =
                new java.util.concurrent.atomic.AtomicReference<>("content://auth/tree/A");
        final java.util.concurrent.CountDownLatch readStarted = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch folderSwitched = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean mutated = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean ranResult = new java.util.concurrent.atomic.AtomicBoolean(true);

        long capturedEpoch = epoch.get();
        String capturedTree = activeTree.get();

        Thread worker = new Thread(() -> {
            // Simulate non-blocking backup/ownership read before acquiring folder lock
            readStarted.countDown();
            try {
                folderSwitched.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            boolean ran = MarkdownMirror.executeUnderFolderLock(
                    lock,
                    () -> MarkdownMirror.isTreeStillActive(capturedEpoch, epoch.get(), capturedTree, activeTree.get()),
                    () -> mutated.set(true));
            ranResult.set(ran);
        });
        worker.start();

        assertTrue(readStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
        synchronized (lock) {
            activeTree.set("content://auth/tree/B");
            epoch.incrementAndGet();
        }
        folderSwitched.countDown();
        worker.join(5000);

        assertFalse("Mutation must be skipped when folder switched during read", ranResult.get());
        assertFalse("Old folder file must never be mutated after folder switch", mutated.get());
    }

    @Test
    public void recorderSaveErrorNotificationIdDoesNotCollideWithTranscriptionService() {
        assertFalse("Save-error notification ID must not collide with TranscriptionService (4103)",
                RecorderService.NOTIFICATION_ID_SAVE_ERROR == 4103);
        assertFalse("Save-error notification ID must not collide with RecorderService foreground (4102)",
                RecorderService.NOTIFICATION_ID_SAVE_ERROR == 4102);
    }

    @Test
    public void markdownBackupReadFailsClosedOnOverflowTruncationOrIoError() {
        byte[] data = "Hello VoxFlow backup".getBytes(StandardCharsets.UTF_8);

        // Exact read within limit succeeds
        MarkdownMirror.BackupReadResult ok = MarkdownMirror.readFullStreamChecked(
                new ByteArrayInputStream(data), data.length, 64);
        assertTrue(ok.ok);
        assertArrayEquals(data, ok.bytes);

        // Unknown or zero declared length -> fails closed (C2)
        MarkdownMirror.BackupReadResult unknownLenZero = MarkdownMirror.readFullStreamChecked(
                new ByteArrayInputStream(new byte[0]), 0L, 64);
        assertFalse(unknownLenZero.ok);
        assertEquals("unknown_length", unknownLenZero.reason);

        MarkdownMirror.BackupReadResult unknownLenNonEmpty = MarkdownMirror.readFullStreamChecked(
                new ByteArrayInputStream(data), 0L, 64);
        assertFalse(unknownLenNonEmpty.ok);
        assertEquals("unknown_length", unknownLenNonEmpty.reason);

        // Exceeds limit (by expectedLength) -> fails closed immediately
        MarkdownMirror.BackupReadResult tooLargeDeclared = MarkdownMirror.readFullStreamChecked(
                new ByteArrayInputStream(data), 100L, 64);
        assertFalse(tooLargeDeclared.ok);
        assertEquals("exceeds_backup_limit", tooLargeDeclared.reason);

        // Incomplete read vs declared positive length -> fails closed
        MarkdownMirror.BackupReadResult incomplete = MarkdownMirror.readFullStreamChecked(
                new ByteArrayInputStream(data), data.length + 5L, 64);
        assertFalse(incomplete.ok);
        assertEquals("incomplete_read", incomplete.reason);

        // Null stream or IOException -> fails closed
        assertFalse(MarkdownMirror.readFullStreamChecked(null, 10L, 64).ok);
        InputStream throwing = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("disk read error");
            }
        };
        MarkdownMirror.BackupReadResult ioErr = MarkdownMirror.readFullStreamChecked(throwing, 10L, 64);
        assertFalse(ioErr.ok);
        assertTrue(ioErr.reason.startsWith("read_error:"));
    }

    @Test
    public void pendingRecordingRecoverySerializationRoundTripsAndIgnoresCorruptJson() {
        List<JournalStore.PendingRecording> in = Arrays.asList(
                new JournalStore.PendingRecording(
                        "/ignored/path/rec_1001.m4a", "Запись 01:12", 42_000L,
                        72_000L, "GigaAM v4", "[{\"t\":1000,\"l\":\"старт\"}]", "[0.2,0.8]"),
                new JournalStore.PendingRecording(
                        "rec_1002.m4a", "Вторая", 12_345L, 15_000L, "", "", "")
        );
        String json = JournalStore.encodePendingRecordings(in);
        List<JournalStore.PendingRecording> out = JournalStore.decodePendingRecordings(json);
        assertEquals(2, out.size());
        assertEquals("rec_1001.m4a", out.get(0).audioFileName);
        assertEquals("Запись 01:12", out.get(0).title);
        assertEquals(42_000L, out.get(0).audioSizeBytes);
        assertEquals(72_000L, out.get(0).durationMs);
        assertEquals("GigaAM v4", out.get(0).modelName);
        assertEquals("[{\"t\":1000,\"l\":\"старт\"}]", out.get(0).marksJson);
        assertEquals("[0.2,0.8]", out.get(0).peaksJson);

        assertEquals("rec_1002.m4a", out.get(1).audioFileName);
        assertTrue(JournalStore.decodePendingRecordings("").isEmpty());
        assertTrue(JournalStore.decodePendingRecordings("not-json").isEmpty());
    }

    @Test
    public void deleteSlideVerticalSwipeCancelsEvenWhenBothAxesCrossStartThresholdTogether() {
        // Case 1: vertical drag with small horizontal drift
        DeleteSlideController c1 = new DeleteSlideController(20f, 28f, 14f, 10f);
        c1.onDown(500f, 300f);
        assertEquals(0, c1.onMove(496f, 260f));
        assertTrue(c1.isCancelled());
        assertFalse(c1.isStill());
        assertFalse(c1.isTap());
        assertEquals(0, c1.onMove(400f, 260f));
        assertTrue(c1.isCancelled());

        // Case 2: first MOVE jumps 24 px left AND 80 px up (vertical dominates both crossing startPx=20)
        DeleteSlideController c2 = new DeleteSlideController(20f, 28f, 14f, 10f);
        c2.onDown(500f, 300f);
        assertEquals(0, c2.onMove(476f, 220f));
        assertTrue(c2.isCancelled());
        assertFalse(c2.isTap());
        assertEquals(0, c2.currentWords());
    }

    @Test
    public void deleteSlideHorizontalLeftStillWorksWithSmallVerticalDrift() {
        DeleteSlideController c = new DeleteSlideController(24f, 36f, 20f, 10f);
        c.onDown(500f, 300f);

        assertEquals(1, c.onMove(470f, 308f));
        assertFalse(c.isCancelled());
        assertEquals(2, c.onMove(430f, 315f));
        assertFalse(c.isCancelled());
    }

    @Test
    public void deleteSlideVerifySelectionRejectsIdenticalWordAtShiftedCoordinates() {
        // Exact match for trailing "тест" in "тест один тест" (indices 10..14)
        assertTrue(DeleteSlideController.verifySelectionRangeMatch(
                10, 14, "тест", new int[]{10, 14}, "тест"));
        // Reversed selection direction with same range is accepted
        assertTrue(DeleteSlideController.verifySelectionRangeMatch(
                10, 14, "тест", new int[]{14, 10}, "тест"));

        // Identical text "тест" at earlier range 0..4 MUST be rejected!
        assertFalse(DeleteSlideController.verifySelectionRangeMatch(
                10, 14, "тест", new int[]{0, 4}, "тест"));
        // Unavailable coordinates MUST be rejected!
        assertFalse(DeleteSlideController.verifySelectionRangeMatch(
                10, 14, "тест", null, "тест"));
        // Modified text at same range MUST be rejected!
        assertFalse(DeleteSlideController.verifySelectionRangeMatch(
                10, 14, "тест", new int[]{10, 14}, "иной"));
    }

    @Test
    public void absoluteCollapsedCursorAccountsForStartOffsetAndRejectsExistingSelection() {
        // Non-zero startOffset window (e.g. long document / WebView)
        assertEquals(125, DeleteSlideController.computeAbsoluteCollapsedCursor(100, 25, 25));
        assertEquals(10, DeleteSlideController.computeAbsoluteCollapsedCursor(0, 10, 10));

        // Existing non-empty selection must be rejected (-1)
        assertEquals(-1, DeleteSlideController.computeAbsoluteCollapsedCursor(0, 5, 10));
        assertEquals(-1, DeleteSlideController.computeAbsoluteCollapsedCursor(100, 10, 15));

        // Unavailable coordinates must be rejected (-1)
        assertEquals(-1, DeleteSlideController.computeAbsoluteCollapsedCursor(-1, 5, 5));
        assertEquals(-1, DeleteSlideController.computeAbsoluteCollapsedCursor(0, -1, -1));
    }

    @Test
    public void strictDeferredSelectionRejectsNullOrMovedCoordinates() {
        assertTrue(DictationRangeGuard.liveSelectionMatchesStrict(new int[]{12, 12}, new int[]{12, 12}));
        assertFalse(DictationRangeGuard.liveSelectionMatchesStrict(new int[]{12, 12}, new int[]{5, 5}));
        assertFalse(DictationRangeGuard.liveSelectionMatchesStrict(new int[]{12, 12}, null));
        assertFalse(DictationRangeGuard.liveSelectionMatchesStrict(null, new int[]{12, 12}));
        assertFalse(DictationRangeGuard.liveSelectionMatchesStrict(null, null));
    }

    @Test
    public void sensitiveEditorDetectionBlocksPasswordsAndNoPersonalizedLearning() {
        EditorInfo normal = new EditorInfo();
        normal.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL;
        assertFalse(EditorTarget.isPasswordEditor(normal));
        assertFalse(EditorTarget.isNoPersonalizedLearning(normal));
        assertTrue(EditorTarget.isDictationLearningAllowed(normal));

        EditorInfo textPwd = new EditorInfo();
        textPwd.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        assertTrue(EditorTarget.isPasswordEditor(textPwd));
        assertFalse(EditorTarget.isDictationLearningAllowed(textPwd));

        EditorInfo webPwd = new EditorInfo();
        webPwd.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
        assertTrue(EditorTarget.isPasswordEditor(webPwd));
        assertFalse(EditorTarget.isDictationLearningAllowed(webPwd));

        EditorInfo numPwd = new EditorInfo();
        numPwd.inputType = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        assertTrue(EditorTarget.isPasswordEditor(numPwd));
        assertFalse(EditorTarget.isDictationLearningAllowed(numPwd));

        EditorInfo incognito = new EditorInfo();
        incognito.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL;
        incognito.imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        assertFalse(EditorTarget.isPasswordEditor(incognito));
        assertTrue(EditorTarget.isNoPersonalizedLearning(incognito));
        assertFalse(EditorTarget.isDictationLearningAllowed(incognito));
    }

    @Test
    public void manifestDisablesCloudBackupAndDeviceTransfer() throws Exception {
        File manifest = new File("src/main/AndroidManifest.xml");
        if (!manifest.exists()) {
            manifest = new File("app/src/main/AndroidManifest.xml");
        }
        assertTrue("AndroidManifest.xml must be readable", manifest.isFile());
        String xml = new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8);
        assertTrue(xml.contains("android:allowBackup=\"false\""));
        assertTrue(xml.contains("android:fullBackupContent=\"@xml/backup_rules\""));
        assertTrue(xml.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""));
    }
}
