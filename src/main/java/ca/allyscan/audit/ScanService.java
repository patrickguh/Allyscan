package ca.allyscan.audit;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
public class ScanService {

    private static final int MAX_ATTEMPTS = 3;
    private static final Duration VIEWED_GRACE = Duration.ofMinutes(10);

    private final ScanJobRepository scanJobRepository;
    private final PageRepository pageRepository;
    private final ViolationRepository violationRepository;
    private final SiteCrawler siteCrawler;

    public ScanService(ScanJobRepository scanJobRepository,
                       PageRepository pageRepository,
                       ViolationRepository violationRepository,
                       SiteCrawler siteCrawler) {
        this.scanJobRepository = scanJobRepository;
        this.pageRepository = pageRepository;
        this.violationRepository = violationRepository;
        this.siteCrawler = siteCrawler;
    }

    /** @throws UrlGuard.BlockedUrlException if the URL isn't a public http(s) site. */
    @Transactional
    public ScanJob enqueue(String typed) {
        String url = withScheme(typed);
        UrlGuard.requirePublicHttpUrl(url);
        return scanJobRepository.save(new ScanJob(url));
    }

    /** @throws UrlGuard.BlockedUrlException if the URL isn't a public http(s) site. */
    @Transactional
    public ScanJob enqueue(String typed, User owner) {
        String url = withScheme(typed);
        UrlGuard.requirePublicHttpUrl(url);
        return scanJobRepository.save(new ScanJob(url, owner));
    }

    /** People type "example.com"; a browser's address bar accepts that, so the scan box does too. */
    static String withScheme(String typed) {
        String url = typed == null ? "" : typed.strip();
        return url.isEmpty() || url.matches("(?i)[a-z][a-z0-9+.-]*://.*") ? url : "https://" + url;
    }

    @Transactional
    public Optional<ScanJob> claimNextJob() {
        return scanJobRepository.claimNextQueued().map(job -> {
            job.markRunning();
            return job;
        });
    }

    /** Every page of a job with its violations - two queries total, however many pages there are. */
    @Transactional(readOnly = true)
    public List<PageReport> pageReports(UUID jobId) {
        Map<UUID, List<Violation>> violationsByPage = violationRepository.findByScanJobId(jobId).stream()
                .collect(Collectors.groupingBy(Violation::pageId));
        return pageRepository.findByScanJobIdOrderByScannedAtAsc(jobId).stream()
                .map(page -> new PageReport(page, violationsByPage.getOrDefault(page.getId(), List.of())))
                .toList();
    }

    public List<String> discoverPages(PageScanner scanner, String rootUrl) {
        return siteCrawler.discover(scanner, rootUrl);
    }

    /** Caller must close it - one browser is reused for every page of the scan. */
    public PageScanner openScanner() {
        return new PageScanner();
    }

    @Transactional
    public void recordDiscoveredPageCount(UUID jobId, int total) {
        scanJobRepository.findById(jobId).orElseThrow().setPagesTotal(total);
    }

    @Transactional
    public void storeResults(UUID jobId, String url, PageScanResult scanResult) {
        // A reference is enough to set the foreign key; no need to SELECT the job for every page.
        ScanJob job = scanJobRepository.getReferenceById(jobId);
        Page page = pageRepository.save(new Page(job, url, scanResult.title()));

        List<Violation> toSave = new ArrayList<>();
        scanResult.axeResults().getViolations().forEach(rule ->
                rule.getNodes().forEach(node ->
                        toSave.add(new Violation(
                                page,
                                rule.getId(),
                                rule.getImpact(),
                                rule.getHelp(),
                                rule.getHelpUrl(),
                                node.getTarget().toString(),
                                node.getHtml(),
                                String.join(",", rule.getTags())
                        ))
                )
        );
        violationRepository.saveAll(toSave);
    }

    @Transactional
    public void markDone(UUID jobId) {
        scanJobRepository.findById(jobId).orElseThrow().markDone();
    }

    @Transactional
    public void markFailed(UUID jobId, String message) {
        scanJobRepository.findById(jobId).orElseThrow().markFailed(message);
    }

    @Transactional
    public void recordFailure(UUID jobId, String message) {
        retryOrFail(scanJobRepository.findById(jobId).orElseThrow(), message);
    }

    @Transactional
    public void recordFinalFailure(UUID jobId, String message) {
        ScanJob job = scanJobRepository.findById(jobId).orElseThrow();
        job.incrementAttempts();
        job.markFailed(message);
    }

    @Transactional
    public void reapStaleRunningJobs(Duration timeout) {
        OffsetDateTime cutoff = OffsetDateTime.now().minus(timeout);
        scanJobRepository.findByStatusAndStartedAtBefore(ScanStatus.RUNNING, cutoff)
                .forEach(job -> retryOrFail(job, "stale: exceeded processing timeout"));
    }

    @Transactional
    public void recordAnonymousView(UUID jobId) {
        ScanJob job = scanJobRepository.findById(jobId).orElseThrow();
        if (job.isAnonymous() && job.getViewedAt() == null) {
            job.markViewed();
        }
    }

    @Transactional
    public void purgeAnonymousScans() {
        // Shown a while ago (the report's "scan again" button needs the job), or never looked at.
        OffsetDateTime now = OffsetDateTime.now();
        scanJobRepository.deleteExpiredAnonymous(now.minus(VIEWED_GRACE), now.minus(ScanJob.GUEST_LIFETIME));
    }

    private void retryOrFail(ScanJob job, String message) {
        job.incrementAttempts();
        if (job.getAttempts() < MAX_ATTEMPTS) {
            // Drop whatever the failed attempt managed to store, or the retry
            // would append a second copy of those pages to the report.
            pageRepository.deleteByScanJobId(job.getId());
            job.setPagesTotal(null);
            job.markQueued();
        } else {
            job.markFailed(message);
        }
    }
}