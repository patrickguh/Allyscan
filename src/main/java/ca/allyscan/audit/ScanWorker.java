package ca.allyscan.audit;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
@Component
public class ScanWorker {

    // Generous enough that a full 20-page crawl is never mistaken for a hung job
    // and re-queued out from under the worker still running it.
    private static final Duration STALE_TIMEOUT = Duration.ofMinutes(15);

    private final ScanService scanService;
    private static final Logger log = LoggerFactory.getLogger(ScanWorker.class);

    public ScanWorker(ScanService scanService) {
        this.scanService = scanService;
    }

    @Scheduled(fixedDelay = 2000)
    public void pollOnce() {
        scanService.claimNextJob().ifPresent(job -> {
            try {
                int scanned = 0;
                int found;
                try (PageScanner scanner = scanService.openScanner()) {
                    List<String> urls = scanService.discoverPages(scanner, job.getRootUrl());
                    found = urls.size();
                    scanService.recordDiscoveredPageCount(job.getId(), found);

                    for (String url : urls) {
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
                scanService.recordFailure(job.getId(), e.getMessage());
                return; // re-queued or FAILED - never fall through to DONE
            }

            // Last, so that DONE means the whole report is renderable - the page
            // auto-reloads on this transition, and an anonymous scan only gets
            // one view to spend.
            scanService.markDone(job.getId());
        });
    }

    @Scheduled(fixedDelay = 30000)
    public void reapStaleJobs() {
        scanService.reapStaleRunningJobs(STALE_TIMEOUT);
    }
}