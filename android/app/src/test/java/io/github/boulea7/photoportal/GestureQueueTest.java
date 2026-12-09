package io.github.boulea7.photoportal;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class GestureQueueTest {
    private static GestureQueue.Event step(long generation, long serial, String type, float p) {
        return new GestureQueue.Event(null, generation, serial, "test_photo", type, .5f, .5f, p);
    }

    @Test public void regrabsPlacedPhotoAndKeepsOnlyLatestUnsentMove() {
        AtomicReference<Runnable> worker = new AtomicReference<>();
        List<GestureQueue.Event> sent = new ArrayList<>();
        GestureQueue queue = new GestureQueue(worker::set, sent::add);
        queue.offer(step(2, 1, "lift", 0), true);
        queue.offer(step(2, 2, "move", .1f), false);
        queue.offer(step(2, 3, "move", .9f), false);
        queue.offer(step(2, 4, "drop", 1), false);
        worker.get().run();
        assertEquals(4, sent.size());
        assertEquals("replay", sent.get(0).action);
        assertEquals("lift", sent.get(1).action);
        assertEquals(.9f, sent.get(2).progress, 0);
        assertEquals("drop", sent.get(3).action);
    }

    @Test public void dropsQueuedInputWhenANewPhotoArrives() {
        AtomicReference<Runnable> worker = new AtomicReference<>();
        List<GestureQueue.Event> sent = new ArrayList<>();
        GestureQueue queue = new GestureQueue(worker::set, sent::add);
        queue.offer(step(3, 1, "move", .5f), false);
        queue.offer(step(4, 2, "lift", 0), false);
        worker.get().run();
        assertEquals(1, sent.size());
        assertEquals(4, sent.get(0).generation);
    }
}
