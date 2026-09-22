package ca.allyscan.audit;

import com.deque.html.axecore.playwright.AxeBuilder;
import com.deque.html.axecore.results.AxeResults;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Response;

import java.util.List;

/**
 * One Chromium instance reused for every page in a scan. Launching a browser per
 * page cost roughly a minute each; a whole 20-page crawl now pays that once.
 */
public class PageScanner implements AutoCloseable {

    private static final double NAVIGATION_TIMEOUT_MILLIS = 30_000;

    private final Playwright playwright;
    private final Browser browser;

    PageScanner() {
        this.playwright = Playwright.create();
        this.browser = playwright.chromium().launch();
    }

    public PageScanResult scan(String url) {
        Page page = browser.newPage();
        try {
            page.navigate(url, new Page.NavigateOptions().setTimeout(NAVIGATION_TIMEOUT_MILLIS));
            String title = page.title();
            AxeResults results = new AxeBuilder(page).analyze();
            return new PageScanResult(title, results);
        } finally {
            page.close();
        }
    }

    /** Absolute hrefs on the page, as a real browser sees them once scripts have run. */
    @SuppressWarnings("unchecked")
    public List<String> linksOn(String url) {
        Page page = browser.newPage();
        try {
            // Only the DOM matters for finding links, so don't wait on heavy assets.
            page.route("**/*", route -> {
                String type = route.request().resourceType();
                if (type.equals("image") || type.equals("media") || type.equals("font")) {
                    route.abort();
                } else {
                    route.resume();
                }
            });
            Response response = page.navigate(url, new Page.NavigateOptions().setTimeout(NAVIGATION_TIMEOUT_MILLIS));
            if (response != null && !response.ok()) {
                throw new HttpStatusFailure(response.status());
            }
            return (List<String>) page.locator("a[href]").evaluateAll("els => els.map(e => e.href)");
        } finally {
            page.close();
        }
    }

    /** The browser reached the site, but it answered with an error status. */
    public static class HttpStatusFailure extends RuntimeException {
        private final int status;

        HttpStatusFailure(int status) {
            super("HTTP " + status);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    @Override
    public void close() {
        browser.close();
        playwright.close();
    }
}
