package ca.allyscan.audit;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/** Opens pages from a small local server in a real browser. */
class OversizedImageTest {

    private static final byte[] ONE_PIXEL_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

    private final Set<String> requested = ConcurrentHashMap.newKeySet();
    private HttpServer server;
    private Playwright playwright;
    private Page page;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requested.add(path);
            if (path.equals("/moved.png")) {
                exchange.getResponseHeaders().set("Location", "/big.png");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            // Still a valid picture when padded, so only its size can stop it from showing.
            int size = switch (path) {
                case "/big.png" -> (int) PageScanner.MAX_IMAGE_BYTES + 1;
                case "/limit.png" -> (int) PageScanner.MAX_IMAGE_BYTES;
                default -> ONE_PIXEL_PNG.length;
            };
            exchange.getResponseHeaders().set("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, size);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(Arrays.copyOf(ONE_PIXEL_PNG, size));
            } catch (IOException e) {
                // The browser hung up on an image it didn't want.
            }
        });
        server.start();

        playwright = Playwright.create();
        Browser browser = playwright.chromium().launch();
        page = browser.newPage();
    }

    @AfterEach
    void stop() {
        playwright.close();
        server.stop(0);
    }

    private void show(String... images) {
        StringBuilder html = new StringBuilder();
        for (String image : images) {
            html.append("<img src='http://127.0.0.1:").append(server.getAddress().getPort()).append(image).append("'>");
        }
        page.setContent(html.toString()); // returns once every image has loaded or failed
    }

    private boolean isShown(int image) {
        return (Boolean) page.evaluate("i => document.images[i].naturalWidth > 0", image);
    }

    @Test
    void onlyImagesOverTheLimitAreSkipped() {
        PageScanner.skipOversizedImages(page);
        show("/small.png", "/limit.png", "/big.png", "/moved.png");

        assertTrue(isShown(0), "small image");
        assertTrue(isShown(1), "image exactly at the limit");
        assertFalse(isShown(2), "image over the limit");
        assertFalse(isShown(3), "redirect to an image over the limit");
    }

    @Test
    void imagesTheAddressCheckRefusesAreStillNeverRequested() {
        page.route("**/internal.png", route -> route.abort("blockedbyclient"));
        PageScanner.skipOversizedImages(page);
        show("/internal.png", "/small.png");

        assertFalse(isShown(0));
        assertTrue(isShown(1));
        assertFalse(requested.contains("/internal.png"));
    }
}
