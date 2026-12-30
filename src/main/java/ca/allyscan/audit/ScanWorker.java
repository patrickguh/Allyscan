package ca.allyscan.audit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
@Component
public class ScanWorker {

    // One worker serves everyone, so a very slow site has to make way eventually. The pages it
    // didn't get to are reported as missing.
    private static final Duration SCAN_TIME_LIMIT = Duration.ofMinutes(20);
    // Longer than a scan should run (the limit plus one last slow page), so it isn't mistaken for
    // a hung job and re-queued out from under the worker still running it.
    private static final Duration STALE_TIMEOUT = Duration.ofMinutes(25);

    private final ScanService scanService;
    private final Duration timeLimit;
    private static final Logger log = LoggerFactory.getLogger(ScanWorker.class);

    @Autowired
    public ScanWorker(ScanService scanService) {
        this(scanService, SCAN_TIME_LIMIT);
    }

    ScanWorker(ScanService scanService, Duration timeLimit) {
        this.scanService = scanService;
        this.timeLimit = timeLimit;
    }

    @Scheduled(fixedDelay = 2000)
    public void pollOnce() {
        scanService.claimNextJob().ifPresent(job -> {
            long startedAt = System.nanoTime();
            try {
                int scanned = 0;
                int found;
                try (PageScanner scanner = scanService.openScanner()) {
                    List<String> urls = scanService.discoverPages(scanner, job.getRootUrl());
                    found = urls.size();
                    scanService.recordDiscoveredPageCount(job.getId(), found);

                    for (String url : urls) {
                        if (!url.equals(urls.get(0)) && isOutOfTime(startedAt)) {
                            log.warn("Job {} ran out of time after {} of {} pages", job.getId(), scanned, found);
                            break;
                        }
                        try {
                            scanService.storeResults(job.getId(), url, scanner.scan(url));
                            scanned++;
                        } catch (Exception e) {
                            // One unloadable page shouldn't throw away the rest of the report.
                            log.warn("Skipped {} in job {}: {}", url, job.getId(), e.getMessage());
                        }
                    }
                }

                if (scanned == 0) {
                    throw new IllegalStateException("None of the " + found
                            + " page(s) found could be opened in the browser.");
                }
            } catch (Exception e) {
                log.warn("Scan job {} failed: {}", job.getId(), e.getMessage());
                if (isOutOfTime(startedAt)) {
                    // A retry would go first again and could keep everyone else waiting just as long.
                    scanService.recordFinalFailure(job.getId(), e.getMessage());
                } else {
                    scanService.recordFailure(job.getId(), e.getMessage());
                }
                return; // re-queued or FAILED - never fall through to DONE
            }

            // Last, so that DONE means the whole report is renderable - the page
            // auto-reloads on this transition, and an anonymous scan only gets
            // one view to spend.
            scanService.markDone(job.getId());
        });
    }

    private boolean isOutOfTime(long startedAt) {
        return System.nanoTime() - startedAt > timeLimit.toNanos();
    }

    @Scheduled(fixedDelay = 30000)
    public void reapStaleJobs() {
        scanService.reapStaleRunningJobs(STALE_TIMEOUT);
    }
}