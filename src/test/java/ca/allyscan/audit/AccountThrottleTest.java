package ca.allyscan.audit;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class AccountThrottleTest {

    private final ScanRateLimiterTest.FakeClock clock = new ScanRateLimiterTest.FakeClock();
    private final AccountThrottle throttle = new AccountThrottle(clock);

    private void fail(int times, String ip, String email) {
        for (int i = 0; i < times; i++) {
            assertTrue(throttle.allowLogin(ip, email), "attempt " + (i + 1));
        }
    }

    @Test
    void oneAccountIsBlockedAfterTooManyTriesThenOpensAgain() {
        fail(AccountThrottle.LOGINS_PER_ACCOUNT, "ip", "pat@example.com");
        assertFalse(throttle.allowLogin("ip", "pat@example.com"));
        assertFalse(throttle.allowLogin("ip", " PAT@example.com "), "same account, typed differently");

        clock.advance(AccountThrottle.LOGIN_WINDOW);
        assertTrue(throttle.allowLogin("ip", "pat@example.com"));
    }

    @Test
    void aStrangerCannotLockTheOwnerOut() {
        fail(AccountThrottle.LOGINS_PER_ACCOUNT, "stranger", "pat@example.com");
        assertFalse(throttle.allowLogin("stranger", "pat@example.com"));
        assertTrue(throttle.allowLogin("owner", "pat@example.com"));
    }

    @Test
    void tryingManyAccountsFromOneNetworkIsBlocked() {
        for (int i = 0; i < AccountThrottle.LOGINS_PER_NETWORK; i++) {
            assertTrue(throttle.allowLogin("ip", "user" + i + "@example.com"));
        }
        assertFalse(throttle.allowLogin("ip", "someone-new@example.com"));
    }

    @Test
    void successfulLoginsDoNotUseUpTheNetworksTries() {
        for (int i = 0; i < AccountThrottle.LOGINS_PER_NETWORK * 2; i++) {
            assertTrue(throttle.allowLogin("campus-wifi", "user" + i + "@example.com"));
            throttle.loginSucceeded("campus-wifi", "user" + i + "@example.com");
        }
    }

    @Test
    void resetRequestsAreLimitedPerNetwork() {
        for (int i = 0; i < AccountThrottle.RESET_REQUESTS_PER_NETWORK; i++) {
            assertTrue(throttle.allowResetRequest("ip"));
        }
        assertFalse(throttle.allowResetRequest("ip"));
        clock.advance(Duration.ofHours(1));
        assertTrue(throttle.allowResetRequest("ip"));
    }
}
