package ca.allyscan.audit;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class ScanRateLimiterTest {

    /** A clock the test moves by hand, so "an hour later" takes no time at all. */
    static class FakeClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T12:00:00Z");

        void advance(Duration d) { now = now.plus(d); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    private final FakeClock clock = new FakeClock();
    private final ScanRateLimiter limiter = new ScanRateLimiter(clock);

    private static MockHttpServletRequest fromIp(String ip) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Fly-Client-IP", ip);
        return request;
    }

    @Test
    void anonymousVisitorIsStoppedAfterTheLimit() {
        for (int i = 0; i < ScanRateLimiter.ANONYMOUS_SCANS_PER_WINDOW; i++) {
            limiter.checkAndRecord(null, fromIp("203.0.113.7"));
        }
        ScanRateLimiter.RateLimitedException e = assertThrows(ScanRateLimiter.RateLimitedException.class,
                () -> limiter.checkAndRecord(null, fromIp("203.0.113.7")));
        assertTrue(e.getMessage().contains("Try again in 60 minutes"), e.getMessage());
        assertEquals(3600, e.retryAfterSeconds());
    }

    @Test
    void differentVisitorsHaveSeparateLimits() {
        for (int i = 0; i < ScanRateLimiter.ANONYMOUS_SCANS_PER_WINDOW; i++) {
            limiter.checkAndRecord(null, fromIp("203.0.113.7"));
        }
        assertDoesNotThrow(() -> limiter.checkAndRecord(null, fromIp("198.51.100.1")));
    }

    @Test
    void windowSlidesInsteadOfResettingAllAtOnce() {
        // One scan at 12:00, then four more at 12:30 - at the limit of 5.
        limiter.checkAndRecord("ip:x", 5, true);
        clock.advance(Duration.ofMinutes(30));
        for (int i = 0; i < 4; i++) {
            limiter.checkAndRecord("ip:x", 5, true);
        }
        assertThrows(ScanRateLimiter.RateLimitedException.class, () -> limiter.checkAndRecord("ip:x", 5, true));

        // At 13:00 only the 12:00 scan has aged out, so exactly one more is allowed.
        clock.advance(Duration.ofMinutes(30));
        assertDoesNotThrow(() -> limiter.checkAndRecord("ip:x", 5, true));
        assertThrows(ScanRateLimiter.RateLimitedException.class, () -> limiter.checkAndRecord("ip:x", 5, true));
    }

    @Test
    void ipv6VisitorsAreGroupedByTheirSlash64() {
        for (int i = 0; i < ScanRateLimiter.ANONYMOUS_SCANS_PER_WINDOW; i++) {
            // A different address every time, all inside one home network's /64.
            limiter.checkAndRecord(null, fromIp("2001:db8:1:2::" + Integer.toHexString(i + 1)));
        }
        assertThrows(ScanRateLimiter.RateLimitedException.class,
                () -> limiter.checkAndRecord(null, fromIp("2001:db8:1:2:ffff::9")));
    }

    @Test
    void fallsBackToTheConnectionAddressWithoutFlysHeader() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.44");
        assertEquals("192.0.2.44", ClientIp.of(request));
    }

    @Test
    void ignoresSpoofableXForwardedFor() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.44");
        request.addHeader("X-Forwarded-For", "1.2.3.4");
        assertEquals("192.0.2.44", ClientIp.of(request));
    }

    @Test
    void idleVisitorsAreForgotten() {
        limiter.checkAndRecord("ip:x", 5, true);
        assertEquals(1, limiter.trackedKeys());
        clock.advance(Duration.ofMinutes(61));
        limiter.evictIdle();
        assertEquals(0, limiter.trackedKeys());
    }
}
