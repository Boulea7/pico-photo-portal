package io.github.boulea7.photoportal;

import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Keeps hand transitions ordered while the phone connection catches up with tracking. */
final class GestureQueue {
    static final class Event {
        final RelayApi.Session session;
        final long generation, serial;
        final String photoId, action, key = UUID.randomUUID().toString();
        final float x, y, progress;

        Event(RelayApi.Session session, long generation, long serial, String photoId,
              String action, float x, float y, float progress) {
            this.session = session;
            this.generation = generation;
            this.serial = serial;
            this.photoId = photoId;
            this.action = action;
            this.x = x; this.y = y; this.progress = progress;
        }
    }

    private final ArrayDeque<Event> pending = new ArrayDeque<>();
    private final Executor executor;
    private final Consumer<Event> transmit;
    private boolean draining;

    GestureQueue(Executor executor, Consumer<Event> transmit) {
        this.executor = executor;
        this.transmit = transmit;
    }

    synchronized void offer(Event next, boolean regrab) {
        pending.removeIf(old -> old.session != next.session || old.generation != next.generation);
        if (regrab) {
            // The relay stages a placed photo again before accepting a second lift.
            pending.add(new Event(next.session, next.generation, 0, next.photoId, "replay", .5f, .5f, 0));
        }
        Event last = pending.peekLast();
        if ("move".equals(next.action) && last != null && "move".equals(last.action)) pending.removeLast();
        pending.add(next);
        if (!draining) {
            draining = true;
            executor.execute(this::flush);
        }
    }

    private void flush() {
        while (true) {
            Event next;
            synchronized (this) {
                next = pending.pollFirst();
                if (next == null) { draining = false; return; }
            }
            transmit.accept(next);
        }
    }
}
