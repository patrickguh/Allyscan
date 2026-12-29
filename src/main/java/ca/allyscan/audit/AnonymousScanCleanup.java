package ca.allyscan.audit;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Scans run without an account are meant to be genuinely temporary, not just
 * hidden after being viewed once - this sweep actually deletes them (and,
 * via cascade, their pages/violations) so nothing lingers in the database.
 *
 * The server sleeps when nobody is visiting, and this timer sleeps with it. Running
 * every minute means anything that expired meanwhile goes within a minute of waking.
 */
@Component
public class AnonymousScanCleanup {

    private final ScanService scanService;

    public AnonymousScanCleanup(ScanService scanService) {
        this.scanService = scanService;
    }

    @Scheduled(fixedDelay = 60_000)
    public void purgeExpiredAnonymousScans() {
        scanService.purgeAnonymousScans();
    }
}
