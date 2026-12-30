package ca.allyscan.audit;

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

import static org.junit.jupiter.api.Assertions.*;

/** Opens a page from a small local server in a real browser. */
class PageLoadTest {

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
                if (path.equals("/stuck.png")) {
                    testOver.await();
                } else if (path.equals("/slow.js")) {
                    Thread.sleep(1_000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            String content = switch (path) {
                case "/" -> "<title>Shop</title><img src='/stuck.png'><p id='text'>loading</p><script src='/slow.js'></script>";
                case "/slow.js" -> "document.getElementById('text').textContent = 'ready'";
                default -> "";
            };
            byte[] body = content.getBytes();
            exchange.getResponseHeaders().set("Content-Type", path.equals("/") ? "text/html" : "text/javascript");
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

    @Test
    void anImageThatNeverArrivesDoesNotCostUsThePage() {
        PageScanner.load(page, "http://127.0.0.1:" + server.getAddress().getPort() + "/", 500);

        assertEquals("Shop", page.title());
        assertEquals("ready", page.textContent("#text"), "scripts are still waited for");
    }
}
