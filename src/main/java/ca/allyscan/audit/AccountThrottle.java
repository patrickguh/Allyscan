package ca.allyscan.audit;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Slows down password guessing and floods of reset emails.
 *
 * Logins are counted two ways. Per network AND email: stops someone working through
 * a password list for one account. Per network alone: stops someone trying one common
 * password on many accounts.
 *
 * Deliberately not per email alone: then anyone could lock a stranger out of their
 * own account just by typing that email with wrong passwords.
 */
@Component
public class AccountThrottle {

    static final int LOGINS_PER_ACCOUNT = 10;
    static final int LOGINS_PER_NETWORK = 50;
    static final Duration LOGIN_WINDOW = Duration.ofMinutes(15);

    static final int RESET_REQUESTS_PER_NETWORK = 10;
    static final Duration RESET_WINDOW = Duration.ofHours(1);

    private static final int LONGEST_EMAIL = 254;

    private final SlidingWindow logins;
    private final SlidingWindow resetRequests;

    public AccountThrottle() {
        this(Clock.systemUTC());
    }

    /** Tests pass a fake clock so they can "wait 15 minutes" instantly. */
    AccountThrottle(Clock clock) {
        this.logins = new SlidingWindow(clock, LOGIN_WINDOW);
        this.resetRequests = new SlidingWindow(clock, RESET_WINDOW);
    }

    /**
     * Counts a login attempt before the password is checked, and says whether to check
     * it at all. Counting only after a failure would let a burst of parallel guesses
     * through before the first one was recorded.
     */
    boolean allowLogin(String ip, String email) {
        return logins.tryRecord(ip, LOGINS_PER_NETWORK).isZero()
                && logins.tryRecord(accountKey(ip, email), LOGINS_PER_ACCOUNT).isZero();
    }

    /** A correct password doesn't count, so people sharing a network don't use up each other's tries. */
    void loginSucceeded(String ip, String email) {
        logins.undoLatest(ip);
        forgetFailures(ip, email);
    }

    /** After a password reset, so the owner can log in at once even if they had run out of tries. */
    void forgetFailures(String ip, String email) {
        logins.forget(accountKey(ip, email));
    }

    boolean allowResetRequest(String ip) {
        return resetRequests.tryRecord(ip, RESET_REQUESTS_PER_NETWORK).isZero();
    }

    @Scheduled(fixedDelay = 10 * 60 * 1000)
    void evictIdle() {
        logins.evictIdle();
        resetRequests.evictIdle();
    }

    private static String accountKey(String ip, String email) {
        String normalized = User.normalizeEmail(email);
        // The email comes straight from the request, so don't let a huge one sit in memory.
        return ip + "|" + normalized.substring(0, Math.min(normalized.length(), LONGEST_EMAIL));
    }
}
