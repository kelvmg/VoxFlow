package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.atomic.AtomicInteger;

@RunWith(AndroidJUnit4.class)
public class TouchDelegateGroupTest {

    @Test
    public void controlShownInsideFixedParentGetsExpandedTouchTarget() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        FrameLayout parent = new FrameLayout(context);
        View action = new View(context);
        action.setVisibility(View.GONE);
        AtomicInteger actionEvents = new AtomicInteger();
        action.setOnTouchListener((v, e) -> {
            actionEvents.incrementAndGet();
            return true;
        });

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(24, 24);
        params.leftMargin = 100;
        params.topMargin = 40;
        parent.addView(action, params);

        TouchDelegateGroup group = new TouchDelegateGroup(parent);
        group.add(parent, action, 44);
        group.install(parent);
        layoutFixed(parent, 300, 120);

        // While GONE, touches in its future area must not be delegated.
        long before = SystemClock.uptimeMillis();
        MotionEvent ignoredDown = MotionEvent.obtain(before, before, MotionEvent.ACTION_DOWN, 94f, 52f, 0);
        try {
            parent.onTouchEvent(ignoredDown);
        } finally {
            ignoredDown.recycle();
        }
        assertEquals(0, actionEvents.get());

        // Reveal the action button without changing the parent's bounds.
        action.setVisibility(View.VISIBLE);
        layoutFixed(parent, 300, 120);

        long down = SystemClock.uptimeMillis();
        // Tap just outside the 24x24 child bounds (x=94, y=52), inside expanded 44dp hit area.
        MotionEvent evDown = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, 94f, 52f, 0);
        MotionEvent evUp = MotionEvent.obtain(down, down + 20, MotionEvent.ACTION_UP, 94f, 52f, 0);
        try {
            assertTrue(parent.onTouchEvent(evDown));
            assertTrue(parent.onTouchEvent(evUp));
        } finally {
            evDown.recycle();
            evUp.recycle();
        }
        assertEquals(2, actionEvents.get());
    }

    @Test
    public void gestureRemainsLockedToInitialDelegateAcrossNeighborBounds() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        FrameLayout parent = new FrameLayout(context);
        View first = new View(context);
        View second = new View(context);
        AtomicInteger firstEvents = new AtomicInteger();
        AtomicInteger secondEvents = new AtomicInteger();
        first.setOnTouchListener((v, e) -> {
            firstEvents.incrementAndGet();
            return true;
        });
        second.setOnTouchListener((v, e) -> {
            secondEvents.incrementAndGet();
            return true;
        });

        FrameLayout.LayoutParams p1 = new FrameLayout.LayoutParams(20, 20);
        p1.leftMargin = 20;
        p1.topMargin = 40;
        parent.addView(first, p1);

        FrameLayout.LayoutParams p2 = new FrameLayout.LayoutParams(20, 20);
        p2.leftMargin = 140;
        p2.topMargin = 40;
        parent.addView(second, p2);

        TouchDelegateGroup group = new TouchDelegateGroup(parent);
        group.add(parent, first, 44);
        group.add(parent, second, 44);
        group.install(parent);
        layoutFixed(parent, 300, 120);

        long down = SystemClock.uptimeMillis();
        MotionEvent evDown = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, 145f, 45f, 0);
        MotionEvent evMove = MotionEvent.obtain(down, down + 10, MotionEvent.ACTION_MOVE, 25f, 45f, 0);
        MotionEvent evUp = MotionEvent.obtain(down, down + 20, MotionEvent.ACTION_UP, 25f, 45f, 0);
        try {
            assertTrue(parent.onTouchEvent(evDown));
            assertTrue(parent.onTouchEvent(evMove));
            assertTrue(parent.onTouchEvent(evUp));
        } finally {
            evDown.recycle();
            evMove.recycle();
            evUp.recycle();
        }
        assertEquals(0, firstEvents.get());
        assertEquals(3, secondEvents.get());
    }

    private static void layoutFixed(View view, int width, int height) {
        view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }
}
