package ca.allyscan.audit;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * Caps how many scans one person can start per hour. Every scan launches a
 * headless Chromium on our single 1 GB machine and holds the one worker for a
 * minute or two, so without a cap one script could fill the queue and every
 * other visitor would wait behind it.
 *
 * Sliding window: we remember the time of each recent scan per person, and a new
 * one is allowed only if fewer than the limit happened in the last hour. Unlike a
 * fixed "per clock hour" counter, there's no reset moment to burst across.
 *
 * Kept in memory, not Postgres: Allyscan runs on exactly one machine, and losing
 * the counts on a restart just means everyone gets a fresh hour - harmless.
 */
@Component
public class ScanRateLimiter {

    static final int ANONYMOUS_SCANS_PER_WINDOW = 5;
    static final int ACCOUNT_SCANS_PER_WINDOW = 20;
    static final Duration WINDOW = Duration.ofHours(1);

    /** Too many scans recently. The message is safe to show the person who hit it. */
    public static class RateLimitedException extends RuntimeException {
        private final long retryAfterSeconds;

        RateLimitedException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    // key ("user:<id>" or "ip:<address>") -> times of that key's scans inside the window, oldest first
    private final Map<String, Deque<Instant>> recentScans = new HashMap<>();
    private final Clock clock;

    public ScanRateLimiter() {
        this(Clock.systemUTC());
    }

    /** Tests pass a fake clock so they can "wait an hour" instantly. */
    ScanRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /**
     * Records a scan attempt, or throws {@link RateLimitedException} if this person
     * is over their limit. Signed-in users are counted by account (a higher limit,
     * and it follows them across networks); everyone else by IP address.
     */
    public void checkAndRecord(User user, HttpServletRequest request) {
        if (user != null) {
            checkAndRecord("user:" + user.getId(), ACCOUNT_SCANS_PER_WINDOW, false);
        } else {
            checkAndRecord("ip:" + ClientIp.of(request), ANONYMOUS_SCANS_PER_WINDOW, true);
        }
    }

    // synchronized: two requests from the same person at the same instant must not
    // both see "4 of 5 used" and both get through. Scans are started a few times a
    // minute at most, so one lock around the whole map costs nothing.
    synchronized void checkAndRecord(String key, int limit, boolean anonymous) {
        Instant now = clock.instant();
        Deque<Instant> times = recentScans.computeIfAbsent(key, k -> new ArrayDeque<>());
        dropExpired(times, now);

        if (times.size() >= limit) {
            // The oldest scan in the window is the next one to age out.
            Duration wait = Duration.between(now, times.peekFirst().plus(WINDOW));
            long minutes = Math.max(1, (wait.toSeconds() + 59) / 60);
            throw new RateLimitedException("You've started " + limit + " scans in the last hour, which is the limit"
                    + (anonymous ? " without an account" : "") + ". Try again in " + minutes
                    + (minutes == 1 ? " minute." : " minutes.")
                    + (anonymous ? " Signed-in accounts get " + ACCOUNT_SCANS_PER_WINDOW + " scans an hour." : ""),
                    Math.max(1, wait.toSeconds()));
        }
        times.addLast(now);
    }

    /** Forgets people who haven't scanned in the last hour, so the map doesn't grow forever. */
    @Scheduled(fixedDelay = 10 * 60 * 1000)
    synchronized void evictIdle() {
        Instant now = clock.instant();
        recentScans.values().forEach(times -> dropExpired(times, now));
        recentScans.values().removeIf(Deque::isEmpty);
    }

    synchronized int trackedKeys() {
        return recentScans.size();
    }

    private static void dropExpired(Deque<Instant> times, Instant now) {
        Instant cutoff = now.minus(WINDOW);
        while (!times.isEmpty() && !times.peekFirst().isAfter(cutoff)) {
            times.pollFirst();
        }
    }
}
