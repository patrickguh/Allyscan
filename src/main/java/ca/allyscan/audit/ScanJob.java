package ca.allyscan.audit;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.time.Instant;
@Entity
@Table(name = "scan_jobs")
public class ScanJob {

    /** How long a scan run without an account exists. */
    static final Duration GUEST_LIFETIME = Duration.ofHours(1);

    @Id
    @GeneratedValue
    private UUID id;

    @Column(name = "root_url", nullable = false, columnDefinition = "text")
    private String rootUrl;

    @Enumerated(EnumType.STRING)
    private ScanStatus status;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt = OffsetDateTime.now();

    @Column(name = "started_at")
    private OffsetDateTime startedAt;

    @Column(name = "finished_at")
    private OffsetDateTime finishedAt;

    @Column(name = "error_message", columnDefinition = "text")
    private String errorMessage;

    @Column(nullable = false)
    private int attempts = 0;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "owner_id")
    private User owner;

    @Column(name = "is_example", nullable = false)
    private boolean isExample = false;

    @Column(name = "viewed_at")
    private OffsetDateTime viewedAt;

    /** How many pages the crawler found, so a running scan can show real progress. */
    @Column(name = "pages_total")
    private Integer pagesTotal;

    protected ScanJob() { }          // required by JPA

    public ScanJob(String rootUrl) {
        this.rootUrl = rootUrl;
        this.status = ScanStatus.QUEUED;
    }

    public ScanJob(String rootUrl, User owner) {
        this.rootUrl = rootUrl;
        this.status = ScanStatus.QUEUED;
        this.owner = owner;
    }

    public UUID getId() { return id; }
    public String getRootUrl() { return rootUrl; }
    // Kept out of the JSON API: it's a lazy proxy there (a 500), and would expose the owner's account if loaded.
    @JsonIgnore
    public User getOwner() { return owner; }
    public boolean isExample() { return isExample; }
    public OffsetDateTime getViewedAt() { return viewedAt; }
    public Integer getPagesTotal() { return pagesTotal; }

    public void setPagesTotal(Integer pagesTotal) { this.pagesTotal = pagesTotal; }

    /** How many of the pages found aren't in a finished report, because they couldn't be opened or were too slow. */
    public int pagesMissing(int pagesScanned) {
        // Scans from before the total was recorded don't have one.
        return status == ScanStatus.DONE && pagesTotal != null ? Math.max(0, pagesTotal - pagesScanned) : 0;
    }

    public boolean isAnonymous() {
        return owner == null && !isExample;
    }

    public void markViewed() {
        this.viewedAt = OffsetDateTime.now();
    }

    /** Owner sees their own scans forever; anyone sees the curated example; an
     *  anonymous scan is viewable exactly once and only for an hour, then it's gone -
     *  by design, it was never saved to an account. The hour is checked here as well as
     *  in the cleanup, which can't run while the server is asleep. */
    public boolean isViewableBy(User viewer) {
        if (isExample) {
            return true;
        }
        if (owner != null) {
            return viewer != null && owner.getId().equals(viewer.getId());
        }
        return viewedAt == null && createdAt.isAfter(OffsetDateTime.now().minus(GUEST_LIFETIME));
    }
    public ScanStatus getStatus() { return status; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public OffsetDateTime getStartedAt() { return startedAt; }
    public OffsetDateTime getFinishedAt() { return finishedAt; }
    public String getErrorMessage() { return errorMessage; }
    public int getAttempts() { return attempts; }
    public void setRootUrl(String rootUrl) {
        this.rootUrl = rootUrl;
    }

    public void setStatus(ScanStatus status) {
        this.status = status;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public void markRunning() {
        this.status = ScanStatus.RUNNING;
        this.startedAt = OffsetDateTime.now();
    }

    public void markQueued() {
        this.status = ScanStatus.QUEUED;
        this.startedAt = null;
    }

    public void incrementAttempts() {
        this.attempts++;
    }

    public void markDone() {
        this.status = ScanStatus.DONE;
        this.finishedAt = OffsetDateTime.now();
    }

    public void markFailed(String message) {
        this.status = ScanStatus.FAILED;
        this.errorMessage = message;
        this.finishedAt = OffsetDateTime.now();
    }

    public void setStartedAt(OffsetDateTime startedAt) {
        this.startedAt = startedAt;
    }
}