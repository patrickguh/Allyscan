package ca.allyscan.audit;

import org.jsoup.Connection;
import org.jsoup.HttpStatusException;
import org.jsoup.Jsoup;
import org.jsoup.UnsupportedMimeTypeException;
import org.jsoup.nodes.Document;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Component
public class SiteCrawler {

    private static final int MAX_PAGES = 20;
    private static final int TIMEOUT_MILLIS = 10_000;
    private static final int MAX_REDIRECTS = 10;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Safari/537.36";

    /** A page the crawler read: the address it ended up at after redirects, and the links on it. */
    record LinkPage(String url, List<String> links) { }

    /** Where pages come from: the live web, or a made-up site in tests. */
    interface SiteReader {
        RobotsRules robots(URI site);

        LinkPage read(String url) throws Exception;
    }

    public List<String> discover(PageScanner scanner, String rootUrl) {
        try {
            // Checked again here, not just at enqueue: a domain's DNS can be
            // changed to a private address in the minutes the job sat in the queue.
            UrlGuard.requirePublicHttpUrl(rootUrl);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(describeFetchFailure(rootUrl, e), e);
        }
        return discover(new SiteReader() {
            @Override
            public RobotsRules robots(URI site) {
                return robotsFor(site);
            }

            @Override
            public LinkPage read(String url) throws Exception {
                return linksOn(scanner, url);
            }
        }, rootUrl);
    }

    static List<String> discover(SiteReader site, String rootUrl) {
        URI typed;
        try {
            typed = URI.create(normalize(rootUrl));
            if (typed.getHost() == null) {
                throw new IllegalArgumentException("no host in " + rootUrl);
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(describeFetchFailure(rootUrl, e), e);
        }

        // Asked before the first request, which is the whole point of robots.txt.
        RobotsRules robots = site.robots(typed);
        requireAllowed(robots, typed);

        // A link that 404s mid-crawl is skipped, but if the root itself can't be
        // read there is nothing to scan - surface it instead of returning an
        // empty list, which the worker would otherwise record as a clean success.
        LinkPage first;
        URI root;
        try {
            first = site.read(typed.toString());
            root = URI.create(normalize(first.url()));
        } catch (Exception e) {
            throw new IllegalStateException(describeFetchFailure(typed.toString(), e), e);
        }

        // "example.com" often forwards to "www.example.com". The site being scanned is the
        // one we landed on: its links carry its own host, and its own robots.txt applies.
        if (!root.getRawAuthority().equals(typed.getRawAuthority())) {
            robots = site.robots(root);
            requireAllowed(robots, root);
        }

        Set<String> pages = new LinkedHashSet<>();
        Set<String> seen = new HashSet<>(List.of(typed.toString(), root.toString()));
        Deque<String> queue = new ArrayDeque<>();
        pages.add(root.toString());
        enqueueCrawlableLinks(first.links(), root, robots, seen, queue);

        while (!queue.isEmpty() && pages.size() < MAX_PAGES) {
            LinkPage page;
            String landed;
            try {
                page = site.read(queue.poll());
                landed = normalize(page.url());
                // A link can forward off the site, or somewhere robots.txt rules out.
                if (!isCrawlable(URI.create(landed), root, robots)) {
                    continue;
                }
            } catch (Exception e) {
                continue;
            }
            seen.add(landed);
            if (pages.add(landed)) {
                enqueueCrawlableLinks(page.links(), root, robots, seen, queue);
            }
        }

        return new ArrayList<>(pages);
    }

    private static void requireAllowed(RobotsRules robots, URI page) {
        if (!robots.allows(pathAndQuery(page))) {
            throw new IllegalStateException("Couldn't scan " + page
                    + " — this site's robots.txt asks automated tools not to visit that page."
                    + " If you own the site, allow it there and run the scan again.");
        }
    }

    private static RobotsRules robotsFor(URI rootUri) {
        String robotsUrl = rootUri.getScheme() + "://" + rootUri.getRawAuthority() + "/robots.txt";
        try {
            Connection.Response response = fetchGuarded(robotsUrl);
            // Anything but a 200 is a missing file or a block page, never rules.
            return response.statusCode() == 200
                    ? RobotsRules.parse(response.body())
                    : RobotsRules.allowAll();
        } catch (Exception unreachable) {
            return RobotsRules.allowAll();
        }
    }

    private static String pathAndQuery(URI uri) {
        String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
    }

    /**
     * Plain HTTP first because it costs milliseconds, then the real browser for the
     * many sites that refuse anything that doesn't look like one. The browser's
     * verdict is the one worth reporting, so its failure is what propagates.
     */
    private static LinkPage linksOn(PageScanner scanner, String url) {
        try {
            return jsoupLinks(url);
        } catch (UrlGuard.BlockedUrlException blocked) {
            throw blocked; // the browser would refuse it too - no point asking
        } catch (Exception plainHttpRejected) {
            return scanner.linksOn(url);
        }
    }

    private static LinkPage jsoupLinks(String url) throws IOException {
        Connection.Response response = fetchGuarded(url);
        if (response.statusCode() >= 400) {
            throw new HttpStatusException("HTTP error fetching URL", response.statusCode(), url);
        }
        String contentType = response.contentType();
        if (contentType != null && !contentType.toLowerCase().contains("html")) {
            throw new UnsupportedMimeTypeException("Not an HTML page", contentType, url);
        }
        Document doc = response.parse();
        return new LinkPage(response.url().toString(),
                doc.select("a[href]").stream().map(link -> link.absUrl("href")).toList());
    }

    /**
     * GET with redirects followed by hand, checking each hop with {@link UrlGuard}.
     * jsoup's own redirect-following would go wherever a Location header says,
     * including http://localhost/, without asking us first.
     */
    private static Connection.Response fetchGuarded(String url) throws IOException {
        String current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            UrlGuard.requirePublicHttpUrl(current);
            Connection.Response response = Jsoup.connect(current)
                    .userAgent(USER_AGENT)
                    .timeout(TIMEOUT_MILLIS)
                    .followRedirects(false)
                    .ignoreHttpErrors(true)
                    .ignoreContentType(true)
                    .execute();
            int status = response.statusCode();
            String location = response.header("Location");
            if (status < 300 || status >= 400 || location == null) {
                return response;
            }
            try {
                current = URI.create(current).resolve(location.strip()).toString();
            } catch (IllegalArgumentException badLocation) {
                throw new IOException("Redirected to an unreadable address: " + location);
            }
        }
        throw new IOException("Too many redirects starting from " + url);
    }

    private static void enqueueCrawlableLinks(List<String> links, URI root, RobotsRules robots,
                                              Set<String> seen, Deque<String> queue) {
        for (String href : links) {
            try {
                String link = normalize(href);
                if (isCrawlable(URI.create(link), root, robots) && seen.add(link)) {
                    queue.add(link);
                }
            } catch (IllegalArgumentException unreadableLink) {
                // e.g. a stray space in the address - skip it, like a browser that can't open it
            }
        }
    }

    private static boolean isCrawlable(URI link, URI root, RobotsRules robots) {
        String scheme = link.getScheme();
        return ("http".equals(scheme) || "https".equals(scheme))
                && link.getHost() != null
                && withoutWww(link.getHost()).equals(withoutWww(root.getHost()))
                && robots.allows(pathAndQuery(link));
    }

    /** "www.example.com" and "example.com" are one site to the person who asked for the scan. */
    private static String withoutWww(String host) {
        return host.startsWith("www.") ? host.substring(4) : host;
    }

    private static String describeFetchFailure(String url, Exception cause) {
        if (cause instanceof UrlGuard.BlockedUrlException blocked) {
            return blocked.getMessage();
        }
        String prefix = "Couldn't read " + url + " — ";
        String blockedAdvice = " If you own this site, allow the scanner through your bot"
                + " protection or scan a staging copy instead.";

        int status = statusOf(cause);
        if (status > 0) {
            boolean blocked = status == 401 || status == 403 || status == 429 || status == 503;
            return prefix + "the site returned HTTP " + status
                    + (blocked ? ", which usually means it blocks automated scanners." + blockedAdvice : ".");
        }
        if (cause instanceof UnsupportedMimeTypeException mime) {
            return prefix + "it served " + mime.getMimeType() + " rather than an HTML page.";
        }

        String detail = cause.getMessage() == null ? "" : cause.getMessage();
        if (cause instanceof SocketTimeoutException || detail.contains("Timeout")) {
            return prefix + "it took too long to respond.";
        }
        if (cause instanceof UnknownHostException || detail.contains("ERR_NAME_NOT_RESOLVED")) {
            return prefix + "that domain couldn't be found.";
        }
        if (detail.contains("ERR_CONNECTION_REFUSED") || detail.contains("ERR_CONNECTION_")) {
            return prefix + "the connection was refused.";
        }
        if (detail.contains("ERR_CERT_") || detail.contains("ERR_SSL_")) {
            return prefix + "its HTTPS certificate couldn't be verified.";
        }
        if (cause instanceof MalformedURLException || cause instanceof IllegalArgumentException
                || detail.contains("Cannot navigate")) {
            return prefix + "that isn't a valid URL (it needs to start with http:// or https://).";
        }
        return prefix + detail;
    }

    private static int statusOf(Exception cause) {
        if (cause instanceof PageScanner.HttpStatusFailure browser) {
            return browser.status();
        }
        if (cause instanceof HttpStatusException jsoup) {
            return jsoup.getStatusCode();
        }
        return 0;
    }

    /**
     * One spelling per page, so "https://Example.com", "https://example.com/" and
     * "https://example.com/#team" aren't scanned three times.
     *
     * @throws IllegalArgumentException if it can't be read as an address
     */
    static String normalize(String url) {
        String text = url.strip();
        int hash = text.indexOf('#');
        URI uri = URI.create(hash < 0 ? text : text.substring(0, hash));
        if (uri.getScheme() == null || uri.getRawAuthority() == null) {
            return uri.toString(); // mailto:, tel: and the like; never crawled
        }
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority().toLowerCase(Locale.ROOT)
                + path + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }
}
