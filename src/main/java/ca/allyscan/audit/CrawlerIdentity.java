package ca.allyscan.audit;

/** How the scanner introduces itself, so a site owner can tell who visited and why. */
final class CrawlerIdentity {

    /** The name a site can address in its robots.txt. */
    static final String NAME = "Allyscan";

    private static final String PRODUCT = NAME + "/1.0";
    private static final String INFO = "+https://allyscan.fly.dev/how-it-works";

    /** For plain HTTP requests, in the form most crawlers use. */
    static final String USER_AGENT = "Mozilla/5.0 (compatible; " + PRODUCT + "; " + INFO + ")";

    private CrawlerIdentity() { }

    /**
     * Headless Chromium's usual name, which pages use to pick what to send it, plus ours. Put
     * together here because asking the browser means opening a page, about 80 MB for the whole scan.
     */
    static String browserUserAgent(String browserVersion) {
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) HeadlessChrome/"
                + browserVersion + " Safari/537.36 " + PRODUCT + " (" + INFO + ")";
    }
}
