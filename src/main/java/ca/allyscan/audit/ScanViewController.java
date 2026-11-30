package ca.allyscan.audit;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Controller
public class ScanViewController {

    private final ScanService scanService;
    private final ScanJobRepository scanJobRepository;
    private final UserRepository userRepository;
    private final ScanRateLimiter scanRateLimiter;

    public ScanViewController(ScanService scanService,
                              ScanJobRepository scanJobRepository,
                              UserRepository userRepository,
                              ScanRateLimiter scanRateLimiter) {
        this.scanService = scanService;
        this.scanJobRepository = scanJobRepository;
        this.userRepository = userRepository;
        this.scanRateLimiter = scanRateLimiter;
    }

    private User currentUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        return userRepository.findByEmail(authentication.getName()).orElse(null);
    }

    public record CategorySummary(String slug, String label, long count) { }

    public record CriterionSummary(WcagCriterion criterion, long count) { }

    /** Everything the report window needs for one scan job. */
    public record Report(List<PageReport> pages, int totalViolations, List<CategorySummary> categories,
                         List<CriterionSummary> criteria, long bestPracticeCount) {

        /** Violations of one impact across every page. */
        public long count(String impact) {
            return pages.stream().mapToLong(pr -> pr.count(impact)).sum();
        }

        /** The most serious violation of the whole scan (the first page's first), or null when there is none. */
        public Violation worst() {
            return pages.stream()
                    .flatMap(pr -> pr.sortedViolations().stream().limit(1))
                    .min(Comparator.comparingInt(v -> {
                        int i = List.of("critical", "serious", "moderate", "minor")
                                .indexOf(v.getImpact() == null ? "" : v.getImpact().toLowerCase());
                        return i < 0 ? 4 : i;
                    }))
                    .orElse(null);
        }
    }

    private Report buildReport(UUID jobId) {
        // Two queries for the whole job (ScanService.pageReports), not one per page.
        List<PageReport> pages = scanService.pageReports(jobId).stream()
                .sorted(Comparator.comparingInt((PageReport pr) -> pr.violations().size()).reversed())
                .toList();

        int total = pages.stream().mapToInt(pr -> pr.violations().size()).sum();

        List<CategorySummary> categories = pages.stream()
                .flatMap(pr -> pr.violations().stream())
                .collect(Collectors.groupingBy(Violation::getCategory, Collectors.counting()))
                .entrySet().stream()
                .map(e -> new CategorySummary(e.getKey().getSlug(), e.getKey().getLabel(), e.getValue()))
                .sorted(Comparator.comparingLong(CategorySummary::count).reversed())
                .toList();

        List<CriterionSummary> criteria = pages.stream()
                .flatMap(pr -> pr.violations().stream())
                .flatMap(v -> v.getSuccessCriteria().stream())
                .collect(Collectors.groupingBy(c -> c, Collectors.counting()))
                .entrySet().stream()
                .map(e -> new CriterionSummary(e.getKey(), e.getValue()))
                .sorted(Comparator.comparing(CriterionSummary::criterion, WcagCriterion.SPEC_ORDER))
                .toList();

        long bestPractice = pages.stream()
                .flatMap(pr -> pr.violations().stream())
                .filter(v -> v.getSuccessCriteria().isEmpty())
                .count();

        return new Report(pages, total, categories, criteria, bestPractice);
    }

    @GetMapping("/")
    public String home(Authentication authentication, Model model) {
        scanJobRepository.findFirstByIsExampleTrue().ifPresent(job -> {
            model.addAttribute("exampleJob", job);
            // the home page shows the curated example scan in the real report window, so the
            // picture of the product is the product
            model.addAttribute("exampleReport", buildReport(job.getId()));
        });

        User user = currentUser(authentication);
        if (user != null) {
            model.addAttribute("jobs", scanJobRepository.findByOwnerIdOrderByCreatedAtDesc(user.getId()));
        }
        return "scans";
    }

    @GetMapping("/how-it-works")
    public String howItWorks(Model model) {
        scanJobRepository.findFirstByIsExampleTrue().ifPresent(job -> model.addAttribute("exampleJob", job));
        return "how-it-works";
    }

    @PostMapping("/guest-scan")
    public String guestScan(@RequestParam String url, HttpServletRequest request,
                            RedirectAttributes redirectAttributes) {
        try {
            scanRateLimiter.checkAndRecord(null, request);
            ScanJob job = scanService.enqueue(url);
            return "redirect:/scans/" + job.getId() + "/report";
        } catch (UrlGuard.BlockedUrlException | ScanRateLimiter.RateLimitedException e) {
            redirectAttributes.addFlashAttribute("scanError", e.getMessage());
            return "redirect:/#scan";
        }
    }

    /** Re-runs the same URL as a brand new job. Someone else's saved scan is off
     *  limits, but re-queueing a URL you can already read is no different from
     *  typing it into the form yourself. */
    @PostMapping("/scans/{id}/rescan")
    public String rescan(@PathVariable UUID id, Authentication authentication,
                         HttpServletRequest request, RedirectAttributes redirectAttributes) {
        ScanJob job = scanJobRepository.findById(id).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        User viewer = currentUser(authentication);

        if (job.getOwner() != null
                && (viewer == null || !job.getOwner().getId().equals(viewer.getId()))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }

        try {
            scanRateLimiter.checkAndRecord(viewer, request);
            ScanJob fresh = viewer != null
                    ? scanService.enqueue(job.getRootUrl(), viewer)
                    : scanService.enqueue(job.getRootUrl());
            return "redirect:/scans/" + fresh.getId() + "/report";
        } catch (UrlGuard.BlockedUrlException | ScanRateLimiter.RateLimitedException e) {
            // Blocked: e.g. a scan from before the SSRF check existed, or its DNS has since changed.
            redirectAttributes.addFlashAttribute("scanError", e.getMessage());
            return "redirect:/#scan";
        }
    }

    @GetMapping(value = "/scans/{id}/report.csv", produces = "text/csv")
    @ResponseBody
    public ResponseEntity<String> reportCsv(@PathVariable UUID id, Authentication authentication) {
        ScanJob job = scanJobRepository.findById(id).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        // Anonymous reports are deliberately one-view-only, so they get no durable download link.
        if (job.isAnonymous() || !job.isViewableBy(currentUser(authentication))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }

        StringBuilder csv = new StringBuilder("Page URL,Page title,Impact,Category,Rule,Description,Element\n");
        for (PageReport pr : scanService.pageReports(id)) {
            for (Violation v : pr.violations()) {
                csv.append(csvRow(pr.page().getUrl(), pr.page().getTitle(), v.getImpact(),
                        v.getCategory().getLabel(), v.getRuleId(), v.getHelpText(), v.getTarget()));
            }
        }

        String filename = "allyscan-" + id + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.toString());
    }

    private static String csvRow(String... cells) {
        return Arrays.stream(cells).map(ScanViewController::csvCell).collect(Collectors.joining(",")) + "\n";
    }

    private static String csvCell(String value) {
        String safe = value == null ? "" : value;
        // A leading =, +, - or @ makes spreadsheet apps treat the cell as a formula.
        if (!safe.isEmpty() && "=+-@".indexOf(safe.charAt(0)) >= 0) {
            safe = "'" + safe;
        }
        return '"' + safe.replace("\"", "\"\"") + '"';
    }

    @PostMapping("/scans/{id}/delete")
    public String delete(@PathVariable UUID id, Authentication authentication) {
        User viewer = currentUser(authentication);
        ScanJob job = scanJobRepository.findById(id).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        if (viewer == null || job.getOwner() == null
                || !job.getOwner().getId().equals(viewer.getId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }

        scanJobRepository.delete(job);
        return "redirect:/account/scans";
    }

    @GetMapping("/scans/{id}/report")
    public String scanReport(@PathVariable UUID id, Authentication authentication, Model model) {
        ScanJob job = scanJobRepository.findById(id).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        User viewer = currentUser(authentication);
        if (!job.isViewableBy(viewer)) {
            if (job.isAnonymous()) {
                // already shown once - that's expected, not an access violation
                return "scan-expired";
            }
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }

        boolean isTerminal = job.getStatus() == ScanStatus.DONE || job.getStatus() == ScanStatus.FAILED;
        if (job.isAnonymous() && isTerminal) {
            scanService.recordAnonymousView(id);
        }

        model.addAttribute("job", job);
        model.addAttribute("report", buildReport(id));
        return "scan-detail";
    }
}
