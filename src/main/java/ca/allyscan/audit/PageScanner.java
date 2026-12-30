package ca.allyscan.audit;

import com.deque.html.axecore.args.AxeRunOptions;
import com.deque.html.axecore.playwright.AxeBuilder;
import com.deque.html.axecore.results.AxeResults;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One Chromium instance reused for every page in a scan. Launching a browser per
 * page cost roughly a minute each; a whole 20-page crawl now pays that once.
 *
 * Every page it opens is guarded: a public site's own scripts, images or
 * redirects could otherwise make our browser fetch an internal address and
 * paste the answer into the DOM, which then lands in the report.
 */
public class PageScanner implements AutoCloseable {

    private static final double NAVIGATION_TIMEOUT_MILLIS = 30_000;
    // Once a site has answered, a slow page is usually our own doing: when Fly holds the server to a
    // sixteenth of a CPU, an ordinary page needs most of a minute.
    private static final double PAGE_TIMEOUT_MILLIS = 90_000;
    private static final double LEFTOVER_FILES_TIMEOUT_MILLIS = 30_000;
    private static final double FRAME_TIMEOUT_MILLIS = 5_000;
    // The live server has 1 GB for everything. The full check of one 3,000-element page needed
    // more than that, and the whole site froze; pages this big always get the lighter check.
    private static final int LARGE_PAGE_ELEMENTS = 1_500;
    // One 48 MB photo took the browser to 870 MB. Ordinary web images are far below this.
    static final long MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    private static final Set<String> HEAVY_ASSET_TYPES = Set.of("image", "media", "font");

    // scheme://[user@]host - Chromium hands us normalized URLs, so this is enough to find the host.
    private static final Pattern NETWORK_URL =
            Pattern.compile("^(?i)(https?|wss?)://(?:[^@/?#]*@)?(\\[[^\\]]+]|[^:/?#]+)");

    private final Playwright playwright;
    private final Browser browser;
    private final String userAgent;
    // A page pulls dozens of resources from the same few hosts; resolve each host once per scan.
    private final Map<String, Boolean> hostIsPublic = new ConcurrentHashMap<>();

    PageScanner() {
        // Capped so that a page too big for the server fails on its own and is skipped,
        // instead of using up the memory the website itself runs in.
        this.playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("NODE_OPTIONS", "--max-old-space-size=192")));
        this.browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                .setArgs(List.of("--js-flags=--max-old-space-size=256")));
        this.userAgent = CrawlerIdentity.browserUserAgent(browser.version());
    }

    public PageScanResult scan(String url) {
        GuardedPage guarded = openGuardedPage(false);
        Page page = guarded.page();
        try {
            skipOversizedImages(page);
            load(page, url, LEFTOVER_FILES_TIMEOUT_MILLIS);
            guarded.throwIfRedirectBlocked();
            String title = page.title();
            AxeResults results = check(page);
            // Files can still be arriving during the check, so ask again before using what it read.
            guarded.throwIfRedirectBlocked();
            return new PageScanResult(title, results);
        } finally {
            page.close();
        }
    }

    /**
     * Opens a page in three steps, each with its own time limit: the site has to answer, then the
     * HTML and its scripts have to finish. Images and other leftover files get a while too, but one
     * that never arrives shouldn't cost us the page, so after that we check what is there.
     */
    static void load(Page page, String url, double leftoverFilesTimeoutMillis) {
        page.navigate(url, new Page.NavigateOptions()
                .setTimeout(NAVIGATION_TIMEOUT_MILLIS)
                .setWaitUntil(WaitUntilState.COMMIT));
        page.waitForLoadState(LoadState.DOMCONTENTLOADED, new Page.WaitForLoadStateOptions()
                .setTimeout(PAGE_TIMEOUT_MILLIS));
        try {
            page.waitForLoadState(LoadState.LOAD, new Page.WaitForLoadStateOptions()
                    .setTimeout(leftoverFilesTimeoutMillis));
        } catch (TimeoutError stillLoading) {
            // Checked as it is. But if a script moved us to another page meanwhile, that one's HTML
            // may be half read, and checking it would report a clean page that isn't.
            page.waitForLoadState(LoadState.DOMCONTENTLOADED, new Page.WaitForLoadStateOptions()
                    .setTimeout(PAGE_TIMEOUT_MILLIS));
        }
    }

    /**
     * Drops an image whose Content-Length is over the limit, before its data is downloaded.
     * The rest still load: without them a page's layout can collapse and hide real issues,
     * such as low-contrast text on top of a photo.
     *
     * page.route() acts before a request is sent, when the size isn't known yet, so this uses
     * Chromium's own debugging protocol, which can also pause a request once the response headers
     * are in. It only ever cancels requests that page.route() has already allowed.
     * Not covered: images sent without a Content-Length, or inside frames from another site.
     */
    static void skipOversizedImages(Page page) {
        CDPSession devTools = page.context().newCDPSession(page);
        devTools.on("Fetch.requestPaused", event -> {
            JsonObject decision = new JsonObject();
            decision.add("requestId", event.get("requestId"));
            boolean tooBig = contentLength(event) > MAX_IMAGE_BYTES;
            if (tooBig) {
                decision.addProperty("errorReason", "BlockedByClient");
            }
            try {
                devTools.send(tooBig ? "Fetch.failRequest" : "Fetch.continueRequest", decision);
            } catch (PlaywrightException e) {
                // The page cancelled the request or closed in the meantime; nothing left to decide.
            }
        });

        JsonObject imageResponses = new JsonObject();
        imageResponses.addProperty("resourceType", "Image");
        imageResponses.addProperty("requestStage", "Response");
        JsonArray patterns = new JsonArray();
        patterns.add(imageResponses);
        JsonObject options = new JsonObject();
        options.add("patterns", patterns);
        devTools.send("Fetch.enable", options);
    }

    /** The size the server announced, or -1 when it didn't. */
    private static long contentLength(JsonObject pausedResponse) {
        JsonArray headers = pausedResponse.getAsJsonArray("responseHeaders");
        if (headers == null) {
            return -1;
        }
        for (JsonElement element : headers) {
            JsonObject header = element.getAsJsonObject();
            if ("content-length".equalsIgnoreCase(header.get("name").getAsString())) {
                try {
                    return Long.parseLong(header.get("value").getAsString().strip());
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /**
     * The lighter check returns the details of violations only (all a report uses) and roughly
     * halves the memory a big page needs, but it can't see inside embedded frames. So it runs where
     * that costs nothing, on pages without frames, on pages too large for the full check, and on
     * pages with a frame that hasn't loaded: the full check would wait for that frame forever, and
     * with one worker that means no more scans for anyone.
     */
    static AxeResults check(Page page) {
        AxeBuilder axe = new AxeBuilder(page);
        boolean hasFrames = page.frames().size() > 1;
        if (!hasFrames || elementCount(page) > LARGE_PAGE_ELEMENTS || !allFramesLoaded(page)) {
            AxeRunOptions violationsOnly = new AxeRunOptions();
            violationsOnly.setResultTypes(List.of("violations"));
            axe.options(violationsOnly).setLegacyMode(true);
        }
        return axe.analyze();
    }

    private static boolean allFramesLoaded(Page page) {
        try {
            for (Frame frame : page.frames()) {
                frame.waitForSelector(":root", new Frame.WaitForSelectorOptions()
                        .setState(WaitForSelectorState.ATTACHED)
                        .setTimeout(FRAME_TIMEOUT_MILLIS));
            }
            return true;
        } catch (PlaywrightException notLoadedOrGone) {
            return false;
        }
    }

    private static int elementCount(Page page) {
        return ((Number) page.evaluate("document.getElementsByTagName('*').length")).intValue();
    }

    /** Where the browser ended up, and the absolute hrefs there once scripts have run. */
    @SuppressWarnings("unchecked")
    public SiteCrawler.LinkPage linksOn(String url) {
        // Only the DOM matters for finding links, so don't wait on heavy assets.
        GuardedPage guarded = openGuardedPage(true);
        Page page = guarded.page();
        try {
            Response response = page.navigate(url, new Page.NavigateOptions().setTimeout(NAVIGATION_TIMEOUT_MILLIS));
            guarded.throwIfRedirectBlocked();
            if (response != null && !response.ok()) {
                throw new HttpStatusFailure(response.status());
            }
            return new SiteCrawler.LinkPage(page.url(),
                    (List<String>) page.locator("a[href]").evaluateAll("els => els.map(e => e.href)"));
        } finally {
            page.close();
        }
    }

    private GuardedPage openGuardedPage(boolean skipHeavyAssets) {
        // Requests a service worker answers never reach page.route(), so turn them off.
        Page page = browser.newPage(new Browser.NewPageOptions()
                .setUserAgent(userAgent)
                .setServiceWorkers(ServiceWorkerPolicy.BLOCK));
        AtomicReference<String> blockedRedirect = new AtomicReference<>();

        page.route("**/*", route -> {
            String requestUrl = route.request().url();
            if (!isAllowed(requestUrl)) {
                route.abort("blockedbyclient");
            } else if (skipHeavyAssets && HEAVY_ASSET_TYPES.contains(route.request().resourceType())) {
                route.abort();
            } else {
                route.resume();
            }
        });

        page.routeWebSocket(Pattern.compile(".*"), ws -> {
            if (isAllowed(ws.url())) {
                ws.connectToServer();
            } else {
                ws.close();
            }
        });

        // page.route() only sees the first hop of a redirect chain, so a public URL
        // answering "302 -> http://169.254.169.254/" slips past it. The browser has
        // already sent that request by the time we hear about it, but we can still
        // refuse to read the page, so nothing from it reaches the report.
        page.onRequest(request -> {
            if (request.redirectedFrom() != null && !isAllowed(request.url())) {
                blockedRedirect.compareAndSet(null, request.url());
            }
        });

        return new GuardedPage(page, blockedRedirect);
    }

    /** Non-network URLs (data:, blob:, about:) are fine; network URLs must resolve to public hosts. */
    boolean isAllowed(String url) {
        if (url.startsWith("data:") || url.startsWith("blob:") || url.startsWith("about:")) {
            return true;
        }
        Matcher m = NETWORK_URL.matcher(url);
        if (!m.find()) {
            return false; // a network scheme we don't recognize - refuse rather than guess
        }
        return hostIsPublic.computeIfAbsent(m.group(2).toLowerCase(), host -> {
            try {
                UrlGuard.requirePublicHost(host);
                return true;
            } catch (UrlGuard.BlockedUrlException e) {
                return false;
            }
        });
    }

    private record GuardedPage(Page page, AtomicReference<String> blockedRedirect) {
        void throwIfRedirectBlocked() {
            String target = blockedRedirect.get();
            if (target != null) {
                throw new UrlGuard.BlockedUrlException(
                        "This page redirected to a private or internal address, so it wasn't scanned.");
            }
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
