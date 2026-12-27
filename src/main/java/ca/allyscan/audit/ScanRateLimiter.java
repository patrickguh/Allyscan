package ca.allyscan.audit;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Caps how many scans one person can start per hour. Every scan launches a
 * headless Chromium on our single 1 GB machine and holds the one worker for a
 * minute or two, so without a cap one script could fill the queue and every
 * other visitor would wait behind it. The counting is in {@link SlidingWindow}.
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

    // keys are "user:<id>" or "ip:<address>"
    private final SlidingWindow recentScans;

    public ScanRateLimiter() {
        this(Clock.systemUTC());
    }

    /** Tests pass a fake clock so they can "wait an hour" instantly. */
    ScanRateLimiter(Clock clock) {
        this.recentScans = new SlidingWindow(clock, WINDOW);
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

    void checkAndRecord(String key, int limit, boolean anonymous) {
        Duration wait = recentScans.tryRecord(key, limit);
        if (wait.isZero()) {
            return;
        }
        long minutes = Math.max(1, (wait.toSeconds() + 59) / 60);
        throw new RateLimitedException("You've started " + limit + " scans in the last hour, which is the limit"
                + (anonymous ? " without an account" : "") + ". Try again in " + minutes
                + (minutes == 1 ? " minute." : " minutes.")
                + (anonymous ? " Signed-in accounts get " + ACCOUNT_SCANS_PER_WINDOW + " scans an hour." : ""),
                Math.max(1, wait.toSeconds()));
    }

    @Scheduled(fixedDelay = 10 * 60 * 1000)
    void evictIdle() {
        recentScans.evictIdle();
    }

    int trackedKeys() {
        return recentScans.trackedKeys();
    }
}
