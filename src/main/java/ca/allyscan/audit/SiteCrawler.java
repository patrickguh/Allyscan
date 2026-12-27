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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Component
public class SiteCrawler {

    private static final int MAX_PAGES = 20;
    private static final int TIMEOUT_MILLIS = 10_000;
    private static final int MAX_REDIRECTS = 10;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Safari/537.36";

    public List<String> discover(PageScanner scanner, String rootUrl) {
        String root = stripFragment(rootUrl);

        URI rootUri;
        try {
            rootUri = URI.create(root);
            if (rootUri.getHost() == null) {
                throw new IllegalArgumentException("no host in " + root);
            }
            // Checked again here, not just at enqueue: a domain's DNS can be
            // changed to a private address in the minutes the job sat in the queue.
            UrlGuard.requirePublicHttpUrl(root);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(describeFetchFailure(root, e), e);
        }

        // Asked before the first request, which is the whole point of robots.txt.
        RobotsRules robots = robotsFor(rootUri);
        if (!robots.allows(pathAndQuery(rootUri))) {
            throw new IllegalStateException("Couldn't scan " + root
                    + " — this site's robots.txt asks automated tools not to visit that page."
                    + " If you own the site, allow it there and run the scan again.");
        }

        // A link that 404s mid-crawl is skipped, but if the root itself can't be
        // read there is nothing to scan - surface it instead of returning an
        // empty list, which the worker would otherwise record as a clean success.
        List<String> rootLinks;
        try {
            rootLinks = linksOn(scanner, root);
        } catch (Exception e) {
            throw new IllegalStateException(describeFetchFailure(root, e), e);
        }

        String host = rootUri.getHost();
        Set<String> visited = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        visited.add(root);
        enqueueCrawlableLinks(rootLinks, host, robots, visited, queue);

        while (!queue.isEmpty() && visited.size() < MAX_PAGES) {
            String url = queue.poll();
            if (visited.contains(url)) {
                continue;
            }

            List<String> links;
            try {
                links = linksOn(scanner, url);
            } catch (Exception e) {
                continue;
            }
            visited.add(url);
            enqueueCrawlableLinks(links, host, robots, visited, queue);
        }

        return new ArrayList<>(visited);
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
    private static List<String> linksOn(PageScanner scanner, String url) {
        try {
            return jsoupLinks(url);
        } catch (UrlGuard.BlockedUrlException blocked) {
            throw blocked; // the browser would refuse it too - no point asking
        } catch (Exception plainHttpRejected) {
            return scanner.linksOn(url);
        }
    }

    private static List<String> jsoupLinks(String url) throws IOException {
        Connection.Response response = fetchGuarded(url);
        if (response.statusCode() >= 400) {
            throw new HttpStatusException("HTTP error fetching URL", response.statusCode(), url);
        }
        String contentType = response.contentType();
        if (contentType != null && !contentType.toLowerCase().contains("html")) {
            throw new UnsupportedMimeTypeException("Not an HTML page", contentType, url);
        }
        Document doc = response.parse();
        return doc.select("a[href]").stream().map(link -> link.absUrl("href")).toList();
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

    private static void enqueueCrawlableLinks(List<String> links, String host, RobotsRules robots,
                                              Set<String> visited, Deque<String> queue) {
        for (String href : links) {
            String absHref = stripFragment(href);
            if (absHref.isBlank() || visited.contains(absHref)) {
                continue;
            }
            URI linkUri;
            try {
                linkUri = URI.create(absHref);
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (host.equals(linkUri.getHost()) && robots.allows(pathAndQuery(linkUri))) {
                queue.add(absHref);
            }
        }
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

    private static String stripFragment(String url) {
        int hashIndex = url.indexOf('#');
        return hashIndex < 0 ? url : url.substring(0, hashIndex);
    }
}
