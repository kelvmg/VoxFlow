package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import androidx.appcompat.view.ContextThemeWrapper;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Instrumentation verification for UX/UI Audit Stage 2 fixes:
 * A-03 (TimelineSeekBarView 48dp + TalkBack, TouchDelegate on speaker badge),
 * A-05 (Edge-to-Edge & status bar icon sync),
 * A-06 (Home active-tab async refresh, RecordingDetail RecyclerView recycling, Dialogue in-place streaming),
 * A-07 (200% font scale zero clipping on Dialogue speaker pads),
 * A-09 / A-11 (bottom nav ripple + TalkBack tab semantics, ripples on theme & banner),
 * A-14 (single-focus TalkBack switch rows),
 * A-17 (Dialogue top bar overflow & 48dp targets),
 * B-05 (compact 176dp landscape IME while keeping 244dp portrait).
 */
@RunWith(AndroidJUnit4.class)
public class UxAuditStep2Test {

    private Context context;

    @Before
    public void setUp() {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @Test
    public void timelineSeekBarHas48dpHeightAndTalkBackRangeAndActions() throws Exception {
        JournalStore store = JournalStore.get(context);
        File dummyAudio = new File(store.recordingsDir(), "step2_timeline_" + System.nanoTime() + ".m4a");
        try (FileOutputStream out = new FileOutputStream(dummyAudio)) {
            out.write(new byte[4096]);
        }
        long id = store.insertRecording(
                "Проверка дорожки TalkBack",
                "[00:00] **Анна:** Начало записи.\n\n[00:30] **Анна:** Середина записи.",
                dummyAudio.getName(),
                dummyAudio.length(),
                60_000L,
                "GigaAM v4",
                "[]");
        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(
                new Intent(context, RecordingDetailActivity.class)
                        .putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, id))) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                TimelineSeekBarView timeline = act.findViewById(R.id.timeline_recording);
                assertNotNull(timeline);
                int minPx = Math.round(48f * act.getResources().getDisplayMetrics().density) - 1;
                assertTrue("TimelineSeekBarView height must be >= 48dp, was " + timeline.getHeight(),
                        timeline.getHeight() >= minPx);
                assertTrue("TimelineSeekBarView must be focusable for TalkBack", timeline.isFocusable());

                AccessibilityNodeInfoCompat info = AccessibilityNodeInfoCompat.obtain();
                ViewCompat.onInitializeAccessibilityNodeInfo(timeline, info);
                assertEquals(SeekBar.class.getName(), String.valueOf(info.getClassName()));
                assertNotNull("RangeInfo must be exposed", info.getRangeInfo());
                assertNotNull("ContentDescription must be populated", info.getContentDescription());
                assertTrue("ContentDescription should mention 01:00",
                        info.getContentDescription().toString().contains("01:00"));

                long before = timeline.getProgressMs();
                boolean handled = ViewCompat.performAccessibilityAction(
                        timeline, AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD, null);
                assertTrue("ACTION_SCROLL_FORWARD must be handled", handled);
                assertEquals(before + 10_000L, timeline.getProgressMs());

                // A-05: status bar icons match light/dark theme
                WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(
                        act.getWindow(), act.getWindow().getDecorView());
                assertEquals(!SystemBarsHelper.isNightMode(act),
                        controller.isAppearanceLightStatusBars());
            });
        } finally {
            if (id > 0) store.deleteEntry(id);
            if (dummyAudio.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dummyAudio.delete();
            }
        }
    }

    @Test
    public void recordingDetailRecycles200TurnsAndExpandsSpeakerTouchTarget() {
        JournalStore store = JournalStore.get(context);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            int sec = i * 5;
            String ts = String.format(java.util.Locale.US, "%02d:%02d", sec / 60, sec % 60);
            sb.append("[").append(ts).append("] **Анна:** Синтетическая реплика номер ").append(i).append(".\n\n");
        }
        SpeakerMatcher.RecordingSpeaker spk = new SpeakerMatcher.RecordingSpeaker(0, "Анна", new float[0]);
        spk.confirmed = true;
        long id = store.insertRecording(
                "Длинная встреча 200 реплик",
                sb.toString().trim(),
                null, 0L, 1_000_000L, "GigaAM v4", "[]");
        store.updateRecordingSpeakers(id, SpeakerMatcher.encodeRecordingSpeakers(Collections.singletonList(spk)));

        try (ActivityScenario<RecordingDetailActivity> sc = ActivityScenario.launch(
                new Intent(context, RecordingDetailActivity.class)
                        .putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, id))) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                View container = act.findViewById(R.id.transcript_turns_container);
                assertTrue("transcript_turns_container must be a RecyclerView", container instanceof RecyclerView);
                RecyclerView rv = (RecyclerView) container;
                assertNotNull(rv.getAdapter());
                assertEquals(200, rv.getAdapter().getItemCount());
                assertTrue("RecyclerView must recycle instead of inflating all 200 turns; children="
                        + rv.getChildCount(), rv.getChildCount() > 0 && rv.getChildCount() < 40);

                RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(0);
                assertNotNull(vh);
                assertNotNull("Turn card must have 48dp TouchDelegate for speaker badge",
                        vh.itemView.getTouchDelegate());
                View speakerBtn = vh.itemView.findViewById(R.id.btn_turn_speaker);
                assertNotNull(speakerBtn.getContentDescription());
                assertTrue(speakerBtn.getContentDescription().toString().contains("Анна"));
            });
        } finally {
            if (id > 0) store.deleteEntry(id);
        }
    }

    @Test
    public void dialogueUpdatesStreamingTurnInPlaceAndMeets48dpTopBarTargets() {
        try (ActivityScenario<DialogueActivity> sc = ActivityScenario.launch(DialogueActivity.class)) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                int minPx = Math.round(48f * act.getResources().getDisplayMetrics().density) - 1;
                int[] ids = {
                        R.id.btn_back,
                        R.id.btn_face_to_face,
                        R.id.btn_dialogue_save,
                        R.id.btn_dialogue_more,
                        R.id.btn_dialogue_models,
                        R.id.chip_dialogue_auto_speak
                };
                for (int id : ids) {
                    View v = act.findViewById(id);
                    assertNotNull("Missing view " + id, v);
                    assertTrue("View " + id + " height must be >= 48dp, was " + v.getHeight(),
                            v.getHeight() >= minPx);
                }

                // Add one completed turn and start a streaming turn so history sits in turnsContainer
                act.addSyntheticTurnForTest(true, "Первая фраза", "First phrase");
                act.updateStreamingTurnInPlace("Начало фразы");
                ViewGroup history = act.findViewById(R.id.dialogue_turns_container);
                assertEquals(1, history.getChildCount());
                View firstHistoryBubble = history.getChildAt(0);

                // Subsequent streaming delta must update hero text in-place without re-inflating history
                act.updateStreamingTurnInPlace("Начало фразы и продолжение");
                assertSame("History views must NOT be torn down on streaming deltas",
                        firstHistoryBubble, history.getChildAt(0));
                View latestStage = act.findViewById(R.id.dialogue_latest_stage);
                TextView latestTranslated = latestStage.findViewById(R.id.turn_translated);
                assertEquals("Начало фразы и продолжение", latestTranslated.getText().toString());
            });
        }
    }

    @Test
    public void dialogueSpeakerPadsDoNotClipAt200PercentFontScale() {
        Configuration cfg = new Configuration(context.getResources().getConfiguration());
        cfg.fontScale = 2.0f;
        Context scaled = new ContextThemeWrapper(context.createConfigurationContext(cfg), R.style.AppTheme);
        View root = LayoutInflater.from(scaled).inflate(R.layout.activity_dialogue, null, false);

        TextView labelA = root.findViewById(R.id.label_side_a);
        TextView subA = root.findViewById(R.id.sublabel_side_a);
        TextView labelB = root.findViewById(R.id.label_side_b);
        TextView subB = root.findViewById(R.id.sublabel_side_b);
        labelA.setText("Русский");
        subA.setText("俄语");
        labelB.setText("中文");
        subB.setText("Китайский");

        float d = scaled.getResources().getDisplayMetrics().density;
        int w360 = Math.round(360 * d);
        int h780 = Math.round(780 * d);
        root.measure(
                View.MeasureSpec.makeMeasureSpec(w360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h780, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, w360, h780);

        View padA = root.findViewById(R.id.pad_side_a);
        View padB = root.findViewById(R.id.pad_side_b);
        assertTrue("pad_side_a must grow past 90dp at 200% fontScale; height=" + padA.getHeight(),
                padA.getHeight() >= Math.round(90 * d));
        assertEquals("Both speaker pads must match height", padA.getHeight(), padB.getHeight());
        assertNotNull(subA.getLayout());
        assertNotNull(subB.getLayout());
        assertTrue("sublabel_side_a must not be clipped vertically",
                subA.getHeight() >= subA.getLayout().getHeight());
        assertTrue("sublabel_side_b must not be clipped vertically",
                subB.getHeight() >= subB.getLayout().getHeight());
    }

    @Test
    public void homeRefreshesOnlyActiveTabAndProvidesNavSemanticsAndRipples() {
        try (ActivityScenario<HomeActivity> sc = ActivityScenario.launch(
                new Intent(context, HomeActivity.class).putExtra(HomeActivity.EXTRA_TAB, HomeActivity.TAB_RECORDINGS))) {
            final HomeActivity[] holder = new HomeActivity[1];
            sc.onActivity(a -> holder[0] = a);
            holder[0].awaitPendingTabLoadForTest();
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            sc.onActivity(act -> {
                assertTrue("Active Recordings tab must load",
                        act.recordingsRefreshCountForTest.get() >= 1);
                assertEquals("Inactive Notes tab must not rebuild on launch/resume",
                        0, act.notesRefreshCountForTest.get());
                assertEquals("Inactive Dialogues tab must not rebuild on launch/resume",
                        0, act.dialoguesRefreshCountForTest.get());
                assertEquals("Inactive Settings tab must not rebuild on launch/resume",
                        0, act.settingsRefreshCountForTest.get());

                View navBar = act.findViewById(R.id.bottom_nav_bar);
                AccessibilityNodeInfoCompat navInfo = AccessibilityNodeInfoCompat.obtain();
                ViewCompat.onInitializeAccessibilityNodeInfo(navBar, navInfo);
                assertNotNull("bottom_nav_bar must expose CollectionInfo", navInfo.getCollectionInfo());
                assertEquals(4, navInfo.getCollectionInfo().getColumnCount());

                View tab0 = act.findViewById(R.id.nav_tab_recordings);
                assertNotNull("Bottom nav tab must have ripple foreground", tab0.getForeground());
                AccessibilityNodeInfoCompat tabInfo = AccessibilityNodeInfoCompat.obtain();
                ViewCompat.onInitializeAccessibilityNodeInfo(tab0, tabInfo);
                assertEquals(act.getString(R.string.a11y_role_tab), String.valueOf(tabInfo.getRoleDescription()));
                assertNotNull("Tab must expose CollectionItemInfo", tabInfo.getCollectionItemInfo());
                assertTrue("Active tab must be selected in CollectionItemInfo",
                        tabInfo.getCollectionItemInfo().isSelected());

                assertNotNull("Theme segment must have ripple foreground",
                        act.findViewById(R.id.seg_theme_system).getForeground());
                assertNotNull("Recording banner must have ripple foreground",
                        act.findViewById(R.id.banner_home_recording).getForeground());
            });
        }
    }

    @Test
    public void switchRowsExposeSingleTalkBackSwitchNode() {
        try (ActivityScenario<RecordingSettingsActivity> sc = ActivityScenario.launch(RecordingSettingsActivity.class)) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            sc.onActivity(act -> {
                View row = act.findViewById(R.id.row_pause_audio);
                CompoundButton sw = act.findViewById(R.id.switch_pause_audio);
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, sw.getImportantForAccessibility());
                assertFalse("Child switch must not steal TalkBack focus", sw.isFocusable());

                AccessibilityNodeInfoCompat info = AccessibilityNodeInfoCompat.obtain();
                ViewCompat.onInitializeAccessibilityNodeInfo(row, info);
                assertEquals(Switch.class.getName(), String.valueOf(info.getClassName()));
                assertTrue("Parent row must be checkable", info.isCheckable());
                assertEquals(sw.isChecked(), info.isChecked());
            });
        }
    }

    @Test
    public void landscapeImeIsCompactWhilePortraitStays244dp() {
        Configuration portCfg = new Configuration(context.getResources().getConfiguration());
        portCfg.orientation = Configuration.ORIENTATION_PORTRAIT;
        Context portCtx = context.createConfigurationContext(portCfg);
        float d = portCtx.getResources().getDisplayMetrics().density;
        int portPanelPx = portCtx.getResources().getDimensionPixelSize(R.dimen.ime_panel_height);
        assertEquals(Math.round(244 * d), portPanelPx);

        Configuration landCfg = new Configuration(context.getResources().getConfiguration());
        landCfg.orientation = Configuration.ORIENTATION_LANDSCAPE;
        Context landCtx = new ContextThemeWrapper(
                context.createConfigurationContext(landCfg), R.style.AppTheme);
        int landPanelPx = landCtx.getResources().getDimensionPixelSize(R.dimen.ime_panel_height);
        assertEquals(Math.round(176 * d), landPanelPx);

        View ime = LayoutInflater.from(landCtx).inflate(R.layout.ime_layout, null, false);
        int w640 = Math.round(640 * d);
        ime.measure(
                View.MeasureSpec.makeMeasureSpec(w640, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        ime.layout(0, 0, ime.getMeasuredWidth(), ime.getMeasuredHeight());

        View recordPad = ime.findViewById(R.id.ime_record_container);
        View bottomBar = ime.findViewById(R.id.ime_bottom_bar);
        assertEquals("Landscape IME height must equal 176dp", landPanelPx, ime.getHeight());
        assertTrue("RecordPad must fit inside landscape panel", recordPad.getHeight() <= Math.round(78 * d));
        assertTrue("Bottom bar must stay inside landscape panel", bottomBar.getBottom() <= ime.getHeight());
    }
}
