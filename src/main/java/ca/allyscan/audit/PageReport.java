package ca.allyscan.audit;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Comparator;
import java.util.List;

/** One scanned page and its violations, with the small derived values the report window shows. */
public record PageReport(Page page, List<Violation> violations) {

    private static final List<String> IMPACTS = List.of("critical", "serious", "moderate", "minor");

    /** Most serious impact first; at the same impact, WCAG failures before best-practice tips. */
    static final Comparator<Violation> MOST_SERIOUS_FIRST = Comparator
            .comparingInt((Violation v) -> {
                int i = IMPACTS.indexOf(v.getImpact() == null ? "" : v.getImpact().toLowerCase());
                return i < 0 ? IMPACTS.size() : i;
            })
            .thenComparing(v -> v.getSuccessCriteria().isEmpty());

    /** The page's path ("/book"), shorter than the full URL for the page list. */
    public String path() {
        try {
            URI uri = new URI(page.getUrl());
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
        } catch (URISyntaxException e) {
            return page.getUrl();
        }
    }

    /** The end of a long path ("…/before/home.html"), for small cards where the start says little. */
    public String shortPath() {
        String[] parts = path().split("/");
        return parts.length <= 3 ? path() : "…/" + parts[parts.length - 2] + "/" + parts[parts.length - 1];
    }

    /** The page title when the page has one, else its path. */
    public String label() {
        String title = page.getTitle();
        return title == null || title.isBlank() ? path() : title;
    }

    public long count(String impact) {
        return violations.stream().filter(v -> impact.equalsIgnoreCase(v.getImpact())).count();
    }

    /** The most serious impact on the page ("critical" first), or null when it has none. */
    public String worstImpact() {
        return IMPACTS.stream().filter(i -> count(i) > 0).findFirst().orElse(null);
    }

    /** Violations ordered most serious first, so the top of each page's list is what to fix first. */
    public List<Violation> sortedViolations() {
        return violations.stream().sorted(MOST_SERIOUS_FIRST).toList();
    }
}
