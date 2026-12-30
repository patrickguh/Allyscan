package ca.allyscan.audit;

import com.deque.html.axecore.results.AxeResults;
import com.deque.html.axecore.results.CheckedNode;
import com.deque.html.axecore.results.Rule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** The job queue against a real Postgres, with a stand-in for the browser. */
@SpringBootTest
class ScanQueueTest {

    @Autowired ScanJobRepository jobs;
    @Autowired PageRepository pages;
    @Autowired ViolationRepository violations;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired WebApplicationContext web;
    @MockitoSpyBean ScanService service;

    private final PageScanner scanner = mock(PageScanner.class);
    private final List<UUID> created = new ArrayList<>();
    private ScanWorker worker;

    @BeforeEach
    void setUp() {
        doReturn(scanner).when(service).openScanner();
        worker = new ScanWorker(service);
    }

    @AfterEach
    void cleanUp() {
        jobs.deleteAllById(created);
    }

    /** Dated long ago, so it's first in line whatever else is in the database. */
    private UUID queueJob() {
        UUID id = jobs.save(new ScanJob("https://shop.test/")).getId();
        created.add(id);
        jdbc.update("UPDATE scan_jobs SET created_at = '2000-01-01' WHERE id = ?", id);
        return id;
    }

    private ScanJob job(UUID id) {
        return jobs.findById(id).orElseThrow();
    }

    private static PageScanResult resultWithOneIssue() {
        CheckedNode node = mock(CheckedNode.class);
        when(node.getTarget()).thenReturn(List.of("img"));
        when(node.getHtml()).thenReturn("<img src=\"a.png\">");
        Rule rule = mock(Rule.class);
        when(rule.getId()).thenReturn("image-alt");
        when(rule.getImpact()).thenReturn("critical");
        when(rule.getTags()).thenReturn(List.of("wcag2a", "wcag111"));
        when(rule.getNodes()).thenReturn(List.of(node));
        AxeResults results = mock(AxeResults.class);
        when(results.getViolations()).thenReturn(List.of(rule));
        return new PageScanResult("Shop", results);
    }

    @Test
    void twoWorkersNeverGetTheSameJob() {
        Set<UUID> queued = Set.of(queueJob(), queueJob());

        // The first claim's transaction is still open, so its row is locked. Without
        // SKIP LOCKED the second worker would wait for it, and this would time out.
        Set<UUID> claimed = transaction.execute(open -> {
            UUID first = service.claimNextJob().orElseThrow().getId();
            UUID second = CompletableFuture.supplyAsync(() -> service.claimNextJob().orElseThrow().getId())
                    .orTimeout(10, TimeUnit.SECONDS).join();
            assertNotEquals(first, second);
            return Set.of(first, second);
        });

        assertEquals(queued, claimed);
    }

    @Test
    void aBrokenPageDoesNotLoseTheRestAndTheReportSaysItIsMissing() throws Exception {
        UUID id = queueJob();
        PageScanResult good = resultWithOneIssue();
        doReturn(List.of("https://shop.test/", "https://shop.test/broken")).when(service).discoverPages(any(), any());
        when(scanner.scan("https://shop.test/")).thenReturn(good);
        when(scanner.scan("https://shop.test/broken")).thenThrow(new IllegalStateException("page crashed"));

        worker.pollOnce();

        assertEquals(ScanStatus.DONE, job(id).getStatus());
        assertEquals(1, pages.countByScanJobId(id));
        assertEquals(List.of("image-alt"), violations.findByScanJobId(id).stream().map(Violation::getRuleId).toList());
        verify(scanner).close();

        String report = openReport(id);
        assertTrue(report.contains("This report is incomplete"));
        assertTrue(report.contains("1 of 2"));
    }

    @Test
    void aCompleteReportDoesNotMentionMissingPages() throws Exception {
        UUID id = queueJob();
        PageScanResult good = resultWithOneIssue();
        doReturn(List.of("https://shop.test/")).when(service).discoverPages(any(), any());
        when(scanner.scan("https://shop.test/")).thenReturn(good);

        worker.pollOnce();

        String report = openReport(id);
        assertTrue(report.contains("image-alt"));
        assertFalse(report.contains("This report is incomplete"));
    }

    @Test
    void aScanThatRunsOutOfTimeKeepsThePagesItHas() throws Exception {
        UUID id = queueJob();
        PageScanResult good = resultWithOneIssue();
        doReturn(List.of("https://shop.test/", "https://shop.test/late")).when(service).discoverPages(any(), any());
        when(scanner.scan(any())).thenReturn(good);

        new ScanWorker(service, Duration.ZERO).pollOnce();

        verify(scanner, never()).scan("https://shop.test/late");
        assertEquals(ScanStatus.DONE, job(id).getStatus());
        assertTrue(openReport(id).contains("1 of 2"));
    }

    @Test
    void aFailedScanThatUsedUpItsTimeIsNotRetried() {
        UUID id = queueJob();
        doReturn(List.of("https://shop.test/", "https://shop.test/late")).when(service).discoverPages(any(), any());
        when(scanner.scan(any())).thenThrow(new IllegalStateException("too slow"));

        new ScanWorker(service, Duration.ZERO).pollOnce();

        assertEquals(ScanStatus.FAILED, job(id).getStatus());
    }

    /** queueJob() dates jobs long ago, and a guest report is only shown for an hour. */
    private String openReport(UUID id) throws Exception {
        jdbc.update("UPDATE scan_jobs SET created_at = now() WHERE id = ?", id);
        return MockMvcBuilders.webAppContextSetup(web).build().perform(get("/scans/{id}/report", id))
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    void aFailingScanIsTriedThreeTimesThenGivesTheReason() {
        UUID id = queueJob();
        doThrow(new IllegalStateException("Couldn't read the site")).when(service).discoverPages(any(), any());

        worker.pollOnce();
        worker.pollOnce();
        assertEquals(ScanStatus.QUEUED, job(id).getStatus());

        worker.pollOnce();
        assertEquals(ScanStatus.FAILED, job(id).getStatus());
        assertEquals("Couldn't read the site", job(id).getErrorMessage());
    }

    @Test
    void aJobWhoseWorkerDiedStartsOverWithoutDuplicatePages() {
        UUID id = queueJob();
        service.claimNextJob();
        service.storeResults(id, "https://shop.test/", resultWithOneIssue());

        service.reapStaleRunningJobs(Duration.ofMinutes(15));
        assertEquals(ScanStatus.RUNNING, job(id).getStatus(), "took a job from a worker that is still busy");

        jdbc.update("UPDATE scan_jobs SET started_at = now() - interval '16 minutes' WHERE id = ?", id);
        service.reapStaleRunningJobs(Duration.ofMinutes(15));
        assertEquals(ScanStatus.QUEUED, job(id).getStatus());
        assertEquals(0, pages.countByScanJobId(id));
    }

    @Test
    void aGuestScanIsUnavailableAfterAnHourEvenBeforeTheCleanupRuns() {
        UUID id = guestScan("59 minutes", null);
        assertTrue(job(id).isViewableBy(null));

        UUID old = guestScan("61 minutes", null);
        assertFalse(job(old).isViewableBy(null));
    }

    @Test
    void theCleanupDeletesExpiredGuestScansAndNothingElse() {
        UUID fresh = guestScan("5 minutes", null);
        UUID justViewed = guestScan("5 minutes", "1 minute");
        UUID viewed = guestScan("30 minutes", "11 minutes");
        UUID abandoned = guestScan("61 minutes", null);
        UUID example = jobs.findFirstByIsExampleTrueOrderByCreatedAtDesc().orElseThrow().getId();

        service.purgeAnonymousScans();

        assertTrue(jobs.existsById(fresh));
        assertTrue(jobs.existsById(justViewed), "its report is still open, with a button that needs it");
        assertFalse(jobs.existsById(viewed));
        assertFalse(jobs.existsById(abandoned));
        assertTrue(jobs.existsById(example));
    }

    private UUID guestScan(String age, String viewedAgo) {
        UUID id = queueJob();
        jdbc.update("UPDATE scan_jobs SET status = 'DONE', created_at = now() - ?::interval,"
                + " viewed_at = now() - ?::interval WHERE id = ?", age, viewedAgo, id);
        return id;
    }
}
