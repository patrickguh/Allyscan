package ca.allyscan.audit;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@RestController
public class ScanController {

    private final ScanService scanService;
    private final ScanJobRepository scanJobRepository;
    private final PageRepository pageRepository;
    private final ViolationRepository violationRepository;
    private final UserRepository userRepository;
    private final ScanRateLimiter scanRateLimiter;

    public ScanController(ScanService scanService,
                          ScanJobRepository scanJobRepository,
                          PageRepository pageRepository,
                          ViolationRepository violationRepository,
                          UserRepository userRepository,
                          ScanRateLimiter scanRateLimiter) {
        this.scanRateLimiter = scanRateLimiter;
        this.scanService = scanService;
        this.scanJobRepository = scanJobRepository;
        this.pageRepository = pageRepository;
        this.violationRepository = violationRepository;
        this.userRepository = userRepository;
    }

    private User currentUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        return userRepository.findByEmail(authentication.getName()).orElse(null);
    }

    private ScanJob requireViewable(UUID id, Authentication authentication) {
        ScanJob job = scanJobRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!job.isViewableBy(currentUser(authentication))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return job;
    }

    @PostMapping("/scans")
    public ScanJob create(@RequestParam String url, Authentication authentication, HttpServletRequest request) {
        User owner = currentUser(authentication);
        if (owner == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        scanRateLimiter.checkAndRecord(owner, request);
        return scanService.enqueue(url, owner);
    }

    public record ApiError(String error) { }

    /** A blocked URL is the caller's mistake (400), and the message tells them which. */
    @ExceptionHandler(UrlGuard.BlockedUrlException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiError blockedUrl(UrlGuard.BlockedUrlException e) {
        return new ApiError(e.getMessage());
    }

    /** 429 plus Retry-After (in seconds): the standard way to tell a script when to come back. */
    @ExceptionHandler(ScanRateLimiter.RateLimitedException.class)
    public ResponseEntity<ApiError> rateLimited(ScanRateLimiter.RateLimitedException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSeconds()))
                .body(new ApiError(e.getMessage()));
    }

    @GetMapping("/scans")
    public List<ScanJob> listScans(Authentication authentication) {
        User owner = currentUser(authentication);
        if (owner == null) {
            return List.of();
        }
        return scanJobRepository.findByOwnerIdOrderByCreatedAtDesc(owner.getId());
    }

    @GetMapping("/scans/{id}")
    public ScanJob getScan(@PathVariable UUID id, Authentication authentication) {
        return requireViewable(id, authentication);
    }

    public record ScanStatusView(UUID id, String status, long pagesDone, Integer pagesTotal) { }

    /** Polled by the report page while a scan runs. Deliberately does not call
     *  recordAnonymousView - polling must not spend an anonymous scan's single view. */
    @GetMapping("/scans/{id}/status")
    public ScanStatusView getScanStatus(@PathVariable UUID id, Authentication authentication) {
        ScanJob job = requireViewable(id, authentication);
        return new ScanStatusView(job.getId(), job.getStatus().name(),
                pageRepository.countByScanJobId(id), job.getPagesTotal());
    }

    @GetMapping("/scans/{id}/violations")
    public List<Violation> getViolations(@PathVariable UUID id, Authentication authentication) {
        requireViewable(id, authentication);
        return violationRepository.findByScanJobId(id);
    }
}
