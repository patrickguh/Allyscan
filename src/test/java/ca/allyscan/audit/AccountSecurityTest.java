package ca.allyscan.audit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Runs the real app and talks to it over HTTP the way browsers do, cookies and CSRF
 * tokens included. Needs the local Postgres from the README, like AuditApplicationTests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccountSecurityTest {

    private static final String PASSWORD = "original-password";
    private static final Pattern CSRF = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"");

    @Value("${local.server.port}") int port;
    @Autowired UserRepository users;
    @Autowired ScanJobRepository scans;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean EmailService email;

    private final String owner = "owner-" + UUID.randomUUID() + "@example.com";
    private final String stranger = "stranger-" + UUID.randomUUID() + "@example.com";

    /** One person's browser: its own cookies and its own network address. */
    private class Browser {
        final CookieManager cookies = new CookieManager();
        final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build(); // doesn't follow redirects
        final String ip = "198.18." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(256);

        int port = AccountSecurityTest.this.port;
        boolean https = false;

        HttpResponse<String> get(String path) {
            return send(request(path).GET());
        }

        HttpResponse<String> post(String path, String csrf, String... fields) {
            StringBuilder body = new StringBuilder("_csrf=" + encode(csrf));
            for (int i = 0; i < fields.length; i += 2) {
                body.append('&').append(fields[i]).append('=').append(encode(fields[i + 1]));
            }
            return send(request(path).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
        }

        String csrf() {
            Matcher m = CSRF.matcher(get("/forgot-password").body());
            assertTrue(m.find(), "no CSRF token on the page");
            return m.group(1);
        }

        /** Where the login sent us: "/" when it worked. */
        String login(String email, String password, String... more) {
            String[] fields = new String[4 + more.length];
            System.arraycopy(new String[] {"email", email, "password", password}, 0, fields, 0, 4);
            System.arraycopy(more, 0, fields, 4, more.length);
            return location(post("/login", csrf(), fields));
        }

        boolean signedIn() {
            return get("/account/scans").statusCode() == 200;
        }

        HttpResponse<String> reset(String email, String code, String newPassword) {
            return post("/reset-password", csrf(), "email", email, "code", code,
                    "password", newPassword, "confirm-password", newPassword);
        }

        HttpResponse<String> changePassword(String current, String replacement) {
            return post("/account/password", csrf(), "current-password", current,
                    "password", replacement, "confirm-password", replacement);
        }

        private HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Fly-Client-IP", ip)
                    .header("X-Forwarded-Proto", https ? "https" : "http");
        }

        private HttpResponse<String> send(HttpRequest.Builder request) {
            try {
                return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String location(HttpResponse<String> response) {
        return response.headers().firstValue("Location").map(l -> l.replaceFirst("^http://[^/]+", "")).orElse(null);
    }

    /** Asks for a reset code and returns the one that was "emailed". */
    private String requestCode(Browser browser, String address) {
        clearInvocations(email);
        browser.post("/forgot-password", browser.csrf(), "email", address);
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(email).sendPasswordResetCode(eq(address), code.capture());
        return code.getValue();
    }

    private static String wrong(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    @BeforeEach
    void signUp() {
        for (String address : List.of(owner, stranger)) {
            Browser browser = new Browser();
            assertEquals("/login", location(browser.post("/register", browser.csrf(),
                    "email", address, "password", PASSWORD, "confirm-password", PASSWORD)));
        }
    }

    @AfterEach
    void cleanUp() {
        for (String address : List.of(owner, stranger)) {
            jdbc.update("DELETE FROM persistent_logins WHERE username = ?", address);
            jdbc.update("DELETE FROM spring_session WHERE principal_name = ?", address);
            jdbc.update("DELETE FROM scan_jobs WHERE owner_id IN (SELECT id FROM users WHERE email = ?)", address);
            jdbc.update("DELETE FROM users WHERE email = ?", address);
        }
    }

    @Test
    void onlyTheOwnerCanReachAScan() {
        ScanJob job = new ScanJob("https://private-site.example/", users.findByEmail(owner).orElseThrow());
        job.markDone();
        String scan = "/scans/" + scans.save(job).getId();

        Browser mine = new Browser();
        Browser theirs = new Browser();
        Browser signedOut = new Browser();
        assertEquals("/", mine.login(owner, PASSWORD));
        assertEquals("/", theirs.login(stranger, PASSWORD));

        for (String path : List.of("", "/status", "/violations", "/report", "/report.csv")) {
            assertEquals(200, mine.get(scan + path).statusCode(), "owner " + path);
            assertEquals(404, theirs.get(scan + path).statusCode(), "stranger " + path);
            assertEquals(404, signedOut.get(scan + path).statusCode(), "signed out " + path);
        }
        for (String action : List.of("/rescan", "/delete")) {
            assertEquals(404, theirs.post(scan + action, theirs.csrf()).statusCode(), "stranger " + action);
            assertEquals(404, signedOut.post(scan + action, signedOut.csrf()).statusCode(), "signed out " + action);
        }

        for (String list : List.of("/scans", "/account/scans")) {
            assertTrue(mine.get(list).body().contains("private-site.example"), "owner " + list);
            assertFalse(theirs.get(list).body().contains("private-site.example"), "stranger " + list);
        }
        assertFalse(theirs.get("/").body().contains("private-site.example"));
        assertFalse(mine.get("/scans").body().contains("passwordHash"));

        assertEquals("/account/scans", location(mine.post(scan + "/delete", mine.csrf())));
        assertEquals(404, mine.get(scan).statusCode());
    }

    @Test
    void aResetCodeStopsWorkingAfterAFewWrongGuessesEvenInParallel() {
        Browser attacker = new Browser();
        String code = requestCode(attacker, owner);
        String csrf = attacker.csrf();

        IntStream.range(0, 40).parallel().forEach(i -> attacker.post("/reset-password", csrf, "email", owner,
                "code", wrong(code), "password", "attacker-password", "confirm-password", "attacker-password"));

        assertEquals(PasswordResetCode.MAX_ATTEMPTS, jdbc.queryForObject(
                "SELECT attempts FROM password_reset_codes c JOIN users u ON u.id = c.user_id WHERE u.email = ?",
                Integer.class, owner));
        assertEquals(200, attacker.reset(owner, code, "attacker-password").statusCode()); // the form again, not a redirect
        assertEquals("/", new Browser().login(owner, PASSWORD));
    }

    @Test
    void onlyTheNewestCodeWorksAndOnlyOnce() {
        Browser browser = new Browser();
        String first = requestCode(browser, owner);
        String second = requestCode(browser, owner);

        if (!first.equals(second)) {
            assertEquals(200, browser.reset(owner, first, "new-password-1").statusCode());
        }
        assertEquals("/login", location(browser.reset(owner, second, "new-password-2")));
        assertEquals(200, browser.reset(owner, second, "new-password-3").statusCode());
        assertEquals("/", new Browser().login(owner, "new-password-2"));
    }

    @Test
    void anAccountGetsAFewCodesAnHourAndThePageDoesNotSaySo() {
        for (int i = 0; i < PasswordResetService.CODES_PER_HOUR; i++) {
            requestCode(new Browser(), owner);
        }
        clearInvocations(email);
        Browser browser = new Browser();
        String known = location(browser.post("/forgot-password", browser.csrf(), "email", owner));
        String unknown = location(browser.post("/forgot-password", browser.csrf(), "email", "nobody@example.com"));

        verifyNoInteractions(email);
        assertTrue(known.startsWith("/reset-password"), known);
        assertTrue(unknown.startsWith("/reset-password"), unknown);
    }

    @Test
    void aResetSignsOutEveryOtherDevice() {
        Browser intruder = new Browser();
        intruder.login(owner, PASSWORD);

        // A device whose session came from its "Keep me signed in" cookie, not from the login form.
        Browser remembered = new Browser();
        remembered.login(owner, PASSWORD, "remember-me", "on");
        remembered.cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals("SESSION"))
                .toList().forEach(c -> remembered.cookies.getCookieStore().remove(null, c));
        assertTrue(remembered.signedIn());

        Browser bystander = new Browser();
        bystander.login(stranger, PASSWORD);
        assertTrue(intruder.signedIn());

        Browser fresh = new Browser();
        assertEquals("/login", location(fresh.reset(owner, requestCode(fresh, owner), "brand-new-password")));

        assertEquals("/login?expired", location(intruder.get("/account/scans")));
        assertEquals("/login?expired", location(remembered.get("/account/scans")));
        assertFalse(intruder.signedIn());
        assertFalse(remembered.signedIn());
        assertTrue(bystander.signedIn(), "someone else's session was ended too");
        assertEquals("/login?error", new Browser().login(owner, PASSWORD));
        assertEquals("/", new Browser().login(owner, "brand-new-password"));
    }

    @Test
    void passwordGuessingIsCutOffUntilTheOwnerResets() {
        Browser browser = new Browser();
        for (int i = 0; i < AccountThrottle.LOGINS_PER_ACCOUNT; i++) {
            assertEquals("/login?error", browser.login(owner, "wrong-guess-" + i));
        }
        assertEquals("/login?locked", browser.login(owner, PASSWORD), "the right password is refused too");
        assertTrue(browser.get("/login?locked").body().contains("Too many attempts"));
        assertEquals("/", new Browser().login(owner, PASSWORD), "another network isn't affected");

        browser.reset(owner, requestCode(browser, owner), "brand-new-password");
        assertEquals("/", browser.login(owner, "brand-new-password"));
    }

    @Test
    void changingThePasswordKeepsThisDeviceAndSignsOutTheOthers() {
        Browser mine = new Browser();
        Browser other = new Browser();
        mine.login(owner, PASSWORD);
        other.login(owner, PASSWORD, "remember-me", "on");

        assertTrue(settingsAfter(mine, mine.changePassword("not-my-password", "brand-new-password"))
                .contains("your current password.</p>"));
        assertTrue(other.signedIn(), "a refused change must not sign anyone out");

        assertTrue(settingsAfter(mine, mine.changePassword(PASSWORD, "brand-new-password"))
                .contains("Password changed"));
        assertTrue(mine.signedIn());
        assertEquals("/login?expired", location(other.get("/account/scans")));
        assertFalse(other.signedIn(), "the \"Keep me signed in\" cookie still worked");
        assertEquals("/login?error", new Browser().login(owner, PASSWORD));
        assertEquals("/", new Browser().login(owner, "brand-new-password"));
    }

    @Test
    void aStolenSessionCannotGuessThePasswordThroughSettings() {
        Browser thief = new Browser();
        thief.login(owner, PASSWORD);
        for (int i = 0; i < AccountThrottle.LOGINS_PER_ACCOUNT; i++) {
            assertTrue(settingsAfter(thief, thief.changePassword("wrong-guess-" + i, "attacker-password"))
                    .contains("your current password.</p>"));
        }
        assertTrue(settingsAfter(thief, thief.changePassword(PASSWORD, "attacker-password")).contains("Too many attempts"));
        assertTrue(settingsAfter(thief, thief.post("/account/delete", thief.csrf(), "password", PASSWORD))
                .contains("Too many attempts"));
        assertEquals("/", new Browser().login(owner, PASSWORD));
    }

    @Test
    void deletingAnAccountRemovesItsScansButNotAnyoneElses() {
        ScanJob mineToDelete = new ScanJob("https://private-site.example/", users.findByEmail(owner).orElseThrow());
        ScanJob example = new ScanJob("https://example-scan.example/", users.findByEmail(owner).orElseThrow());
        ScanJob theirs = new ScanJob("https://other-site.example/", users.findByEmail(stranger).orElseThrow());
        for (ScanJob job : List.of(mineToDelete, example, theirs)) {
            job.markDone();
            scans.save(job);
        }
        jdbc.update("UPDATE scan_jobs SET is_example = true WHERE id = ?", example.getId());
        try {
            Browser mine = new Browser();
            Browser other = new Browser();
            mine.login(owner, PASSWORD, "remember-me", "on");
            other.login(owner, PASSWORD);
            requestCode(new Browser(), owner); // a reset code must not get in the way

            assertTrue(settingsAfter(mine, mine.post("/account/delete", mine.csrf(), "password", "wrong-password"))
                    .contains("your current password.</p>"));
            assertTrue(users.existsByEmail(owner));

            assertEquals("/login?deleted", location(mine.post("/account/delete", mine.csrf(), "password", PASSWORD)));
            assertFalse(users.existsByEmail(owner));
            assertFalse(scans.existsById(mineToDelete.getId()));
            assertTrue(scans.existsById(theirs.getId()), "deleted someone else's scan");
            assertTrue(scans.existsById(example.getId()), "deleted the public example");
            assertFalse(mine.signedIn());
            assertFalse(other.signedIn());

            // Whoever signs up with that email next must not be reachable from the old sessions.
            Browser next = new Browser();
            next.post("/register", next.csrf(), "email", owner, "password", PASSWORD, "confirm-password", PASSWORD);
            assertFalse(mine.signedIn());
            assertFalse(other.signedIn());
        } finally {
            jdbc.update("DELETE FROM scan_jobs WHERE id = ?", example.getId());
        }
    }

    @Test
    void aLoginSurvivesARestart() {
        Browser browser = new Browser();
        browser.login(owner, PASSWORD); // without "Keep me signed in"

        // A second copy of the app that shares nothing with the first but the database.
        try (ConfigurableApplicationContext restarted = new SpringApplicationBuilder(AuditApplication.class)
                .run("--server.port=0")) {
            browser.port = Integer.parseInt(restarted.getEnvironment().getProperty("local.server.port"));
            assertTrue(browser.signedIn());
        }
    }

    @Test
    void overHttpsCookiesAreMarkedSecure() {
        // What Fly's proxy adds to a request that reached it over HTTPS.
        Browser browser = new Browser();
        String csrf = browser.csrf();
        browser.https = true;
        HttpResponse<String> login = browser.post("/login", csrf, "email", owner, "password", PASSWORD, "remember-me", "on");

        List<String> cookies = login.headers().allValues("Set-Cookie");
        assertTrue(cookies.stream().anyMatch(c -> c.startsWith("SESSION=")), cookies.toString());
        assertTrue(cookies.stream().anyMatch(c -> c.startsWith("remember-me=")), cookies.toString());
        assertTrue(cookies.stream().allMatch(c -> c.contains("Secure") && c.contains("HttpOnly")), cookies.toString());
        assertTrue(login.headers().firstValue("Strict-Transport-Security").isPresent());
    }

    @Test
    void aLongEmailCanStaySignedIn() {
        String longEmail = "x".repeat(110) + "-" + owner;
        try {
            Browser browser = new Browser();
            browser.post("/register", browser.csrf(), "email", longEmail, "password", PASSWORD, "confirm-password", PASSWORD);
            assertEquals("/", browser.login(longEmail, PASSWORD, "remember-me", "on"));
            assertTrue(browser.signedIn());
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM persistent_logins WHERE username = ?",
                    Integer.class, longEmail));
        } finally {
            jdbc.update("DELETE FROM persistent_logins WHERE username = ?", longEmail);
            jdbc.update("DELETE FROM users WHERE email = ?", longEmail);
        }
    }

    private static String settingsAfter(Browser browser, HttpResponse<String> response) {
        assertTrue(location(response).startsWith("/settings"), location(response));
        return browser.get("/settings").body();
    }

    @Test
    void capitalsInTheEmailDoNotMatter() {
        assertEquals("/", new Browser().login(owner.toUpperCase(), PASSWORD));
    }

    @Test
    void anOverlongPasswordGetsAMessageNotACrash() {
        Browser browser = new Browser();
        String longPassword = "x".repeat(73);
        HttpResponse<String> response = browser.post("/register", browser.csrf(), "email", "new-" + owner,
                "password", longPassword, "confirm-password", longPassword);
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("at most 72"));
    }
}
