package ca.allyscan.audit;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.authentication.rememberme.PersistentTokenRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * What a signed-in person can do to their own account. Both actions ask for the
 * password again, so a borrowed or stolen session isn't enough to take the account
 * over or destroy it. Ending the open sessions is up to the caller, after the commit.
 */
@Service
public class AccountService {

    private final UserRepository userRepository;
    private final ScanJobRepository scanJobRepository;
    private final PasswordEncoder passwordEncoder;
    private final PersistentTokenRepository rememberMeTokens;

    public AccountService(UserRepository userRepository,
                          ScanJobRepository scanJobRepository,
                          PasswordEncoder passwordEncoder,
                          PersistentTokenRepository rememberMeTokens) {
        this.userRepository = userRepository;
        this.scanJobRepository = scanJobRepository;
        this.passwordEncoder = passwordEncoder;
        this.rememberMeTokens = rememberMeTokens;
    }

    /** Returns false, changing nothing, if the current password is wrong. */
    @Transactional
    public boolean changePassword(String email, String currentPassword, String newPassword) {
        User user = lockIfPasswordMatches(email, currentPassword).orElse(null);
        if (user == null) {
            return false;
        }
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        rememberMeTokens.removeUserTokens(email);
        return true;
    }

    /**
     * Deletes the account with its scans and reports. Returns false, deleting nothing,
     * if the password is wrong. The public example scan stays, without an owner.
     */
    @Transactional
    public boolean deleteAccount(String email, String password) {
        User user = lockIfPasswordMatches(email, password).orElse(null);
        if (user == null) {
            return false;
        }
        scanJobRepository.disownExamples(user.getId());
        scanJobRepository.deleteByOwnerId(user.getId());
        rememberMeTokens.removeUserTokens(email);
        userRepository.delete(user); // the database removes the reset codes along with it
        return true;
    }

    /** The lock makes a scan submitted at the same moment wait, instead of blocking the delete. */
    private Optional<User> lockIfPasswordMatches(String email, String password) {
        return userRepository.findByEmailForUpdate(email)
                .filter(user -> passwordEncoder.matches(password, user.getPasswordHash()));
    }
}
