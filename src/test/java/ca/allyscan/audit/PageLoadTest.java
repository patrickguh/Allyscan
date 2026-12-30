package ca.allyscan.audit;

import com.deque.html.axecore.results.AxeResults;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Opens pages from a small local server in a real browser. */
class PageLoadTest {

    private static final String NO_ALT = "<img src='data:image/gif;base64,R0lGODlhAQABAAAAACw='>";

    private final CountDownLatch testOver = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer server;
    private Playwright playwright;
    private Page page;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads); // so one stuck request doesn't hold up the others
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            try {
                if (path.equals("/stuck")) {
                    testOver.await(20, TimeUnit.SECONDS); // so a test can fail instead of hanging
                } else if (path.equals("/slow.js")) {
                    Thread.sleep(1_500);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            String content = switch (path) {
                case "/stuck-image" -> "<title>Shop</title><img src='/stuck'><p id='text'>loading</p><script src='/slow.js'></script>";
                case "/stuck-frame" -> NO_ALT + "<iframe src='/stuck'></iframe>";
                case "/good-frame" -> NO_ALT + "<iframe src='/framed'></iframe>";
                case "/framed" -> NO_ALT;
                case "/moves" -> "<img src='/stuck'><script>setTimeout(() => location = '/moved', 50)</script>";
                case "/moved" -> "<title>Moved</title><script src='/slow.js'></script>" + NO_ALT;
                case "/slow.js" -> "const text = document.getElementById('text'); if (text) text.textContent = 'ready'";
                default -> "";
            };
            byte[] body = content.getBytes();
            exchange.getResponseHeaders().set("Content-Type", path.endsWith(".js") ? "text/javascript" : "text/html");
            exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        playwright = Playwright.create();
        page = playwright.chromium().launch().newPage();
    }

    @AfterEach
    void stop() {
        testOver.countDown();
        playwright.close();
        server.stop(0);
        threads.shutdownNow();
    }

    private void load(String path) {
        PageScanner.load(page, "http://127.0.0.1:" + server.getAddress().getPort() + path, 500);
    }

    private static long missingAltTexts(AxeResults results) {
        return results.getViolations().stream().filter(rule -> rule.getId().equals("image-alt"))
                .mapToLong(rule -> rule.getNodes().size()).sum();
    }

    @Test
    void anImageThatNeverArrivesDoesNotCostUsThePage() {
        load("/stuck-image");

        assertEquals("Shop", page.title());
        assertEquals("ready", page.textContent("#text"), "scripts are still waited for");
    }

    @Test
    void aFrameThatNeverArrivesDoesNotHoldUpTheCheck() {
        load("/stuck-frame");
        long start = System.nanoTime();

        assertEquals(1, missingAltTexts(PageScanner.check(page)));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(15), "waited for the frame");
    }

    @Test
    void framesThatLoadedAreStillChecked() {
        load("/good-frame");

        assertEquals(2, missingAltTexts(PageScanner.check(page)));
    }

    @Test
    void aPageThatMovesElsewhereIsNotCheckedHalfRead() {
        load("/moves");

        assertEquals("Moved", page.title());
        assertEquals(1, missingAltTexts(PageScanner.check(page)));
    }
}
