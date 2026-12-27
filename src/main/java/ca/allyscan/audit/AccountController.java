package ca.allyscan.audit;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;

@Controller
public class AccountController {

    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_PASSWORD_BYTES = 72; // BCrypt can't hash more

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final ScanJobRepository scanJobRepository;
    private final ScanService scanService;
    private final AccountService accountService;
    private final PasswordResetService passwordResetService;
    private final EmailService emailService;
    private final ScanRateLimiter scanRateLimiter;
    private final AccountThrottle accountThrottle;
    private final SessionRegistry sessionRegistry;

    public AccountController(UserRepository userRepository,
                             PasswordEncoder passwordEncoder,
                             ScanJobRepository scanJobRepository,
                             ScanService scanService,
                             AccountService accountService,
                             PasswordResetService passwordResetService,
                             EmailService emailService,
                             ScanRateLimiter scanRateLimiter,
                             AccountThrottle accountThrottle,
                             SessionRegistry sessionRegistry) {
        this.scanRateLimiter = scanRateLimiter;
        this.accountThrottle = accountThrottle;
        this.sessionRegistry = sessionRegistry;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.scanJobRepository = scanJobRepository;
        this.scanService = scanService;
        this.accountService = accountService;
        this.passwordResetService = passwordResetService;
        this.emailService = emailService;
    }

    @GetMapping("/login")
    public String loginPage() {
        return "login";
    }

    @GetMapping("/register")
    public String registerForm(Model model) {
        model.addAttribute("email", "");
        return "register";
    }

    @PostMapping("/register")
    public String register(@RequestParam String email,
                           @RequestParam String password,
                           @RequestParam("confirm-password") String confirmPassword,
                           RedirectAttributes redirectAttributes,
                           Model model) {
        String normalizedEmail = User.normalizeEmail(email);

        if (normalizedEmail.isBlank() || !normalizedEmail.contains("@")) {
            model.addAttribute("error", "Enter a valid email address.");
            model.addAttribute("email", email);
            return "register";
        }
        String passwordProblem = passwordProblem(password, confirmPassword);
        if (passwordProblem != null) {
            model.addAttribute("error", passwordProblem);
            model.addAttribute("email", email);
            return "register";
        }
        if (userRepository.existsByEmail(normalizedEmail)) {
            model.addAttribute("error", "An account with that email already exists.");
            model.addAttribute("email", email);
            return "register";
        }

        userRepository.save(new User(normalizedEmail, passwordEncoder.encode(password)));
        redirectAttributes.addFlashAttribute("registered", true);
        return "redirect:/login";
    }

    @GetMapping("/settings")
    public String settings(Authentication authentication, Model model) {
        boolean signedIn = authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof org.springframework.security.authentication.AnonymousAuthenticationToken);
        if (signedIn) {
            model.addAttribute("userEmail", authentication.getName());
        }
        return "settings";
    }

    @PostMapping("/account/password")
    public String changePassword(@RequestParam("current-password") String currentPassword,
                                 @RequestParam String password,
                                 @RequestParam("confirm-password") String confirmPassword,
                                 Authentication authentication, HttpServletRequest request,
                                 RedirectAttributes redirectAttributes) {
        String email = authentication.getName();
        String problem = passwordProblem(password, confirmPassword);
        if (problem == null) {
            problem = confirmWithPassword(request, email,
                    () -> accountService.changePassword(email, currentPassword, password));
        }
        if (problem != null) {
            redirectAttributes.addFlashAttribute("passwordError", problem);
            return "redirect:/settings#password-h";
        }

        signOutEverywhereExcept(request.getSession().getId(), email);
        request.changeSessionId(); // in case someone else had a copy of this session's cookie
        redirectAttributes.addFlashAttribute("passwordChanged", true);
        return "redirect:/settings#password-h";
    }

    @PostMapping("/account/delete")
    public String deleteAccount(@RequestParam String password,
                                Authentication authentication, HttpServletRequest request,
                                RedirectAttributes redirectAttributes) throws ServletException {
        String email = authentication.getName();
        String problem = confirmWithPassword(request, email, () -> accountService.deleteAccount(email, password));
        if (problem != null) {
            redirectAttributes.addFlashAttribute("deleteError", problem);
            return "redirect:/settings#delete-h";
        }

        request.logout();
        signOutEverywhere(email);
        return "redirect:/login?deleted";
    }

    /** Runs an action that checks the password, under the same limits as logging in. Returns the problem, or null. */
    private String confirmWithPassword(HttpServletRequest request, String email, BooleanSupplier action) {
        String ip = ClientIp.of(request);
        if (!accountThrottle.allowLogin(ip, email)) {
            return "Too many attempts. Wait 15 minutes and try again.";
        }
        if (!action.getAsBoolean()) {
            return "That isn't your current password.";
        }
        accountThrottle.loginSucceeded(ip, email);
        return null;
    }

    @GetMapping("/account/scans")
    public String myScans(Authentication authentication, Model model) {
        User user = userRepository.findByEmail(authentication.getName()).orElseThrow();
        model.addAttribute("jobs", scanJobRepository.findByOwnerIdOrderByCreatedAtDesc(user.getId()));
        model.addAttribute("userEmail", user.getEmail());
        return "my-scans";
    }

    @PostMapping("/account/scans")
    public String submitScan(@RequestParam String url, Authentication authentication,
                             HttpServletRequest request, RedirectAttributes redirectAttributes) {
        User user = userRepository.findByEmail(authentication.getName()).orElseThrow();
        try {
            scanRateLimiter.checkAndRecord(user, request);
            ScanJob job = scanService.enqueue(url, user);
            redirectAttributes.addFlashAttribute("submittedId", job.getId());
        } catch (UrlGuard.BlockedUrlException | ScanRateLimiter.RateLimitedException e) {
            redirectAttributes.addFlashAttribute("scanError", e.getMessage());
        }
        return "redirect:/account/scans";
    }

    @GetMapping("/forgot-password")
    public String forgotPasswordForm() {
        return "forgot-password";
    }

    @PostMapping("/forgot-password")
    public String forgotPassword(@RequestParam String email, HttpServletRequest request,
                                 RedirectAttributes redirectAttributes, Model model) {
        if (!accountThrottle.allowResetRequest(ClientIp.of(request))) {
            model.addAttribute("error", "Too many reset requests from your network. Try again in an hour.");
            return "forgot-password";
        }
        String normalizedEmail = User.normalizeEmail(email);

        // Sent here, after the service's transaction, so a slow mail server doesn't hold a database connection.
        passwordResetService.issueCode(normalizedEmail)
                .ifPresent(code -> emailService.sendPasswordResetCode(normalizedEmail, code));

        // Same message regardless of whether the account exists, so this can't be used to enumerate accounts.
        redirectAttributes.addFlashAttribute("codeSent", true);
        redirectAttributes.addAttribute("email", normalizedEmail);
        return "redirect:/reset-password";
    }

    @GetMapping("/reset-password")
    public String resetPasswordForm(@RequestParam(required = false) String email, Model model) {
        model.addAttribute("email", email == null ? "" : email);
        return "reset-password";
    }

    @PostMapping("/reset-password")
    public String resetPassword(@RequestParam String email,
                                @RequestParam String code,
                                @RequestParam String password,
                                @RequestParam("confirm-password") String confirmPassword,
                                HttpServletRequest request,
                                RedirectAttributes redirectAttributes,
                                Model model) {
        String normalizedEmail = User.normalizeEmail(email);

        String passwordProblem = passwordProblem(password, confirmPassword);
        if (passwordProblem != null) {
            model.addAttribute("error", passwordProblem);
            model.addAttribute("email", email);
            return "reset-password";
        }

        if (!passwordResetService.resetPassword(normalizedEmail, code, password)) {
            // One message for wrong, expired, used up and no such account, so it reveals none of them.
            model.addAttribute("error", "That code is wrong, expired or has been tried too many times. Request a new one below.");
            model.addAttribute("email", email);
            return "reset-password";
        }

        signOutEverywhere(normalizedEmail);
        accountThrottle.forgetFailures(ClientIp.of(request), normalizedEmail);
        redirectAttributes.addFlashAttribute("passwordReset", true);
        return "redirect:/login";
    }

    /** Ends every open session of the account: whoever knew the old password shouldn't stay signed in. */
    private void signOutEverywhere(String email) {
        signOutEverywhereExcept(null, email);
    }

    private void signOutEverywhereExcept(String sessionId, String email) {
        sessionRegistry.getAllSessions(email, false).stream()
                .filter(session -> !session.getSessionId().equals(sessionId))
                .forEach(SessionInformation::expireNow);
    }

    /** What's wrong with a new password, or null if it's fine. */
    private static String passwordProblem(String password, String confirmPassword) {
        if (password.length() < MIN_PASSWORD_LENGTH) {
            return "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.";
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            return "Password must be at most " + MAX_PASSWORD_BYTES + " characters.";
        }
        return password.equals(confirmPassword) ? null : "Passwords do not match.";
    }
}
