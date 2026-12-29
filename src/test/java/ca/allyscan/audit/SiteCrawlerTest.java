package ca.allyscan.audit;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** Crawls made-up sites, so these run without a network. */
class SiteCrawlerTest {

    private static class FakeSite implements SiteCrawler.SiteReader {
        final Map<String, SiteCrawler.LinkPage> pages = new HashMap<>();
        final Map<String, RobotsRules> robots = new HashMap<>();
        final List<String> requested = new ArrayList<>();

        FakeSite page(String url, String... links) {
            pages.put(url, new SiteCrawler.LinkPage(url, List.of(links)));
            return this;
        }

        /** from forwards to a page that was already added. */
        FakeSite redirect(String from, String to) {
            pages.put(from, pages.getOrDefault(to, new SiteCrawler.LinkPage(to, List.of())));
            return this;
        }

        FakeSite robots(String host, String body) {
            robots.put(host, RobotsRules.parse(body));
            return this;
        }

        List<String> crawl(String url) {
            return SiteCrawler.discover(this, url);
        }

        @Override
        public RobotsRules robots(URI site) {
            return robots.getOrDefault(site.getHost(), RobotsRules.allowAll());
        }

        @Override
        public SiteCrawler.LinkPage read(String url) throws IOException {
            requested.add(url);
            SiteCrawler.LinkPage page = pages.get(url);
            if (page == null) {
                throw new IOException("HTTP 404");
            }
            return page;
        }
    }

    @Test
    void followsTheSiteWhenItForwardsToWww() {
        FakeSite site = new FakeSite()
                .page("https://www.shop.test/", "https://www.shop.test/a", "https://shop.test/b")
                .page("https://www.shop.test/a")
                .page("https://www.shop.test/b")
                .redirect("https://shop.test/", "https://www.shop.test/")
                .redirect("https://shop.test/b", "https://www.shop.test/b");

        assertEquals(List.of("https://www.shop.test/", "https://www.shop.test/a", "https://www.shop.test/b"),
                site.crawl("https://shop.test"));
    }

    @Test
    void countsEachPageOnceHoweverItsAddressIsWritten() {
        FakeSite site = new FakeSite()
                .page("https://shop.test/", "https://shop.test", "https://SHOP.test/#top", "https://shop.test/a#x",
                        "https://shop.test/a", "https://shop.test/old-a")
                .page("https://shop.test/a", "https://shop.test/")
                .redirect("https://shop.test/old-a", "https://shop.test/a");

        assertEquals(List.of("https://shop.test/", "https://shop.test/a"), site.crawl("https://shop.test"));
    }

    @Test
    void staysOnTheSite() {
        FakeSite site = new FakeSite()
                .page("https://shop.test/", "https://other.test/", "https://blog.shop.test/", "mailto:hi@shop.test",
                        "https://notshop.test/", "https://shop.test/out", "https://shop.test/a b", "https://shop.test/a")
                .page("https://shop.test/a")
                .page("https://other.test/")
                .redirect("https://shop.test/out", "https://other.test/");

        assertEquals(List.of("https://shop.test/", "https://shop.test/a"), site.crawl("https://shop.test/"));
        assertFalse(site.requested.contains("https://other.test/"), "asked another site for a page");
    }

    @Test
    void stopsAtTwentyPages() {
        String[] links = IntStream.range(0, 50).mapToObj(i -> "https://shop.test/" + i).toArray(String[]::new);
        FakeSite site = new FakeSite().page("https://shop.test/", links);
        for (String link : links) {
            site.page(link);
        }

        assertEquals(20, site.crawl("https://shop.test/").size());
    }

    @Test
    void skipsBrokenLinksButReportsAnUnreadableFirstPage() {
        FakeSite site = new FakeSite()
                .page("https://shop.test/", "https://shop.test/gone", "https://shop.test/a")
                .page("https://shop.test/a");

        assertEquals(List.of("https://shop.test/", "https://shop.test/a"), site.crawl("https://shop.test/"));

        var failure = assertThrows(IllegalStateException.class, () -> new FakeSite().crawl("https://shop.test/"));
        assertTrue(failure.getMessage().contains("Couldn't read https://shop.test/"), failure.getMessage());
    }

    @Test
    void obeysRobotsTxtOfTheSiteItLandsOn() {
        FakeSite site = new FakeSite()
                .page("https://www.shop.test/", "https://www.shop.test/private/x", "https://www.shop.test/a",
                        "https://www.shop.test/sneaky")
                .page("https://www.shop.test/a")
                .page("https://www.shop.test/private/x")
                .redirect("https://www.shop.test/sneaky", "https://www.shop.test/private/x")
                .redirect("https://shop.test/", "https://www.shop.test/")
                .robots("www.shop.test", "User-agent: *\nDisallow: /private/");

        assertEquals(List.of("https://www.shop.test/", "https://www.shop.test/a"), site.crawl("https://shop.test/"));

        site.robots("shop.test", "User-agent: *\nDisallow: /");
        site.requested.clear();
        assertThrows(IllegalStateException.class, () -> site.crawl("https://shop.test/"));
        assertEquals(List.of(), site.requested, "fetched a page robots.txt disallows");
    }
}
