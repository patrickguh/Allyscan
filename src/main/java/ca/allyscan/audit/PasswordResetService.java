package ca.allyscan.audit;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.authentication.rememberme.PersistentTokenRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;

/**
 * Issues and redeems emailed reset codes. A 6-digit code only has a million
 * possibilities, so what keeps it safe is how few guesses anyone gets: the newest
 * code is the only one that works, it survives {@link PasswordResetCode#MAX_ATTEMPTS}
 * wrong tries, and an account gets a few codes an hour.
 *
 * Those counts live in Postgres rather than memory, so a restart can't refill them.
 * Both methods first lock the user's row (SELECT ... FOR UPDATE), which makes requests
 * for the same account take turns: parallel guesses can't all read "0 tries so far".
 */
@Service
public class PasswordResetService {

    static final Duration CODE_LIFETIME = Duration.ofMinutes(15);
    static final int CODES_PER_HOUR = 3;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserRepository userRepository;
    private final PasswordResetCodeRepository codeRepository;
    private final PasswordEncoder passwordEncoder;
    private final PersistentTokenRepository rememberMeTokens;

    public PasswordResetService(UserRepository userRepository,
                                PasswordResetCodeRepository codeRepository,
                                PasswordEncoder passwordEncoder,
                                PersistentTokenRepository rememberMeTokens) {
        this.userRepository = userRepository;
        this.codeRepository = codeRepository;
        this.passwordEncoder = passwordEncoder;
        this.rememberMeTokens = rememberMeTokens;
    }

    /** A new code to email, or empty if there's no such account or it has had its codes for this hour. */
    @Transactional
    public Optional<String> issueCode(String email) {
        User user = userRepository.findByEmailForUpdate(email).orElse(null);
        OffsetDateTime now = OffsetDateTime.now();
        if (user == null || codeRepository.countByUserIdAndCreatedAtAfter(user.getId(), now.minusHours(1)) >= CODES_PER_HOUR) {
            return Optional.empty();
        }
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        codeRepository.save(new PasswordResetCode(user, code, now.plus(CODE_LIFETIME)));
        return Optional.of(code);
    }

    /**
     * Sets the new password if the code is right, and drops every "Keep me signed in"
     * token. Returns false for a wrong code rather than throwing: an exception would
     * roll the transaction back, and the wrong try would never be counted.
     */
    @Transactional
    public boolean resetPassword(String email, String code, String newPassword) {
        User user = userRepository.findByEmailForUpdate(email).orElse(null);
        if (user == null) {
            return false;
        }
        boolean redeemed = codeRepository.findFirstByUserIdOrderByCreatedAtDesc(user.getId())
                .map(newest -> newest.redeem(code))
                .orElse(false);
        if (redeemed) {
            user.setPasswordHash(passwordEncoder.encode(newPassword));
            rememberMeTokens.removeUserTokens(user.getEmail());
        }
        return redeemed;
    }
}
