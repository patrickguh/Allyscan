package ca.allyscan.audit;

import jakarta.persistence.*;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "password_reset_codes")
public class PasswordResetCode {

    static final int MAX_ATTEMPTS = 5;

    @Id
    @GeneratedValue
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id")
    private User user;

    @Column(nullable = false, columnDefinition = "text")
    private String code;

    @Column(name = "expires_at", nullable = false)
    private OffsetDateTime expiresAt;

    @Column(nullable = false)
    private boolean used = false;

    @Column(nullable = false)
    private int attempts = 0;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected PasswordResetCode() { }

    public PasswordResetCode(User user, String code, OffsetDateTime expiresAt) {
        this.user = user;
        this.code = code;
        this.expiresAt = expiresAt;
        this.createdAt = OffsetDateTime.now();
    }

    public UUID getId() { return id; }
    public User getUser() { return user; }
    public String getCode() { return code; }
    public OffsetDateTime getExpiresAt() { return expiresAt; }
    public boolean isUsed() { return used; }

    /** Uses the code up if the candidate matches. A wrong one counts against it, and after a few it stops working. */
    public boolean redeem(String candidate) {
        if (used || attempts >= MAX_ATTEMPTS || !expiresAt.isAfter(OffsetDateTime.now())) {
            return false;
        }
        if (!code.equals(candidate)) {
            attempts++;
            return false;
        }
        used = true;
        return true;
    }
}
