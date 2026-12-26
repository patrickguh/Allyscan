package ca.allyscan.audit;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

public interface PasswordResetCodeRepository extends JpaRepository<PasswordResetCode, UUID> {
    Optional<PasswordResetCode> findFirstByUserIdOrderByCreatedAtDesc(UUID userId);
    long countByUserIdAndCreatedAtAfter(UUID userId, OffsetDateTime cutoff);
}
