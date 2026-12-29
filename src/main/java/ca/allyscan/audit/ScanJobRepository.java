package ca.allyscan.audit;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.Optional;


public interface ScanJobRepository extends JpaRepository<ScanJob, UUID> {

    @Query(value = """
            SELECT * FROM scan_jobs
            WHERE status = 'QUEUED'
            ORDER BY created_at
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<ScanJob> claimNextQueued();
    List<ScanJob> findByStatusAndStartedAtBefore(ScanStatus status, OffsetDateTime cutoff);
    List<ScanJob> findByOwnerIdOrderByCreatedAtDesc(UUID ownerId);
    /** The newest one, so a better example can replace an old one without breaking links to it. */
    Optional<ScanJob> findFirstByIsExampleTrueOrderByCreatedAtDesc();

    /** One DELETE statement; the database's ON DELETE CASCADE removes pages and violations. */
    @Modifying
    @Query("""
            DELETE FROM ScanJob j
            WHERE j.owner IS NULL AND j.isExample = false
              AND (j.viewedAt < :viewedBefore OR j.createdAt < :createdBefore)
            """)
    int deleteExpiredAnonymous(@Param("viewedBefore") OffsetDateTime viewedBefore,
                               @Param("createdBefore") OffsetDateTime createdBefore);

    @Modifying
    @Query("DELETE FROM ScanJob j WHERE j.owner.id = :ownerId")
    void deleteByOwnerId(@Param("ownerId") UUID ownerId);

    @Modifying
    @Query("UPDATE ScanJob j SET j.owner = NULL WHERE j.owner.id = :ownerId AND j.isExample = true")
    void disownExamples(@Param("ownerId") UUID ownerId);
}

interface PageRepository extends JpaRepository<Page, UUID> {
    List<Page> findByScanJobIdOrderByScannedAtAsc(UUID scanJobId);
    long countByScanJobId(UUID scanJobId);

    // A derived deleteBy... loads every page and deletes them one at a time.
    @Modifying
    @Query("DELETE FROM Page p WHERE p.scanJob.id = :scanJobId")
    void deleteByScanJobId(@Param("scanJobId") UUID scanJobId);
}

interface ViolationRepository extends JpaRepository<Violation, UUID> {
    /** Every violation in a job in one query, instead of one query per page. */
    @Query("SELECT v FROM Violation v JOIN FETCH v.page p WHERE p.scanJob.id = :scanJobId")
    List<Violation> findByScanJobId(@Param("scanJobId") UUID scanJobId);
}
