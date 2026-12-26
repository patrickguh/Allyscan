package ca.allyscan.audit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * Counts how often each key did something recently. We remember the time of each
 * event, and a new one is allowed only if fewer than the limit happened inside the
 * window. Unlike a fixed "per clock hour" counter, there's no reset moment to
 * burst across.
 *
 * Kept in memory, not Postgres: Allyscan runs on exactly one machine, and a restart
 * only means everyone starts a fresh window.
 */
final class SlidingWindow {

    private final Map<String, Deque<Instant>> recent = new HashMap<>(); // oldest first
    private final Clock clock;
    private final Duration window;

    SlidingWindow(Clock clock, Duration window) {
        this.clock = clock;
        this.window = window;
    }

    /**
     * Records an event and returns zero, or records nothing and returns how long to
     * wait. One synchronized step, so two simultaneous requests can't both see
     * "one left" and both get through.
     */
    synchronized Duration tryRecord(String key, int limit) {
        Instant now = clock.instant();
        Deque<Instant> times = recent.computeIfAbsent(key, k -> new ArrayDeque<>());
        dropExpired(times, now);
        if (times.size() >= limit) {
            // The oldest event in the window is the next one to age out.
            return Duration.between(now, times.peekFirst().plus(window));
        }
        times.addLast(now);
        return Duration.ZERO;
    }

    /** Takes back the latest event, for one that turned out not to count. */
    synchronized void undoLatest(String key) {
        Deque<Instant> times = recent.get(key);
        if (times != null) {
            times.pollLast();
        }
    }

    synchronized void forget(String key) {
        recent.remove(key);
    }

    /** Drops keys with nothing left in the window, so the map doesn't grow forever. */
    synchronized void evictIdle() {
        Instant now = clock.instant();
        recent.values().forEach(times -> dropExpired(times, now));
        recent.values().removeIf(Deque::isEmpty);
    }

    synchronized int trackedKeys() {
        return recent.size();
    }

    private void dropExpired(Deque<Instant> times, Instant now) {
        Instant cutoff = now.minus(window);
        while (!times.isEmpty() && !times.peekFirst().isAfter(cutoff)) {
            times.pollFirst();
        }
    }
}
