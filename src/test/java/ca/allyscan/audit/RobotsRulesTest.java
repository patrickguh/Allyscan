package ca.allyscan.audit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RobotsRulesTest {

    @Test
    void noRulesAllowsEverything() {
        assertTrue(RobotsRules.allowAll().allows("/anything"));
        assertTrue(RobotsRules.parse("").allows("/anything"));
    }

    @Test
    void disallowsMatchingPrefix() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: *
                Disallow: /admin/
                """);
        assertFalse(rules.allows("/admin/"));
        assertFalse(rules.allows("/admin/users"));
        assertTrue(rules.allows("/public"));
    }

    @Test
    void emptyDisallowMeansNothingIsOffLimits() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: *
                Disallow:
                """);
        assertTrue(rules.allows("/anything"));
    }

    @Test
    void longerRuleWinsRegardlessOfOrder() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: *
                Disallow: /docs/
                Allow: /docs/public/
                """);
        assertFalse(rules.allows("/docs/secret"));
        assertTrue(rules.allows("/docs/public/guide"));
    }

    @Test
    void allowWinsTiesWithDisallow() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: *
                Disallow: /x
                Allow: /x
                """);
        assertTrue(rules.allows("/x"));
    }

    @Test
    void honoursWildcardsAndEndAnchors() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: *
                Disallow: /*.pdf$
                Disallow: /a/*/tmp
                """);
        assertFalse(rules.allows("/reports/june.pdf"));
        assertTrue(rules.allows("/reports/june.pdf.html"));
        assertFalse(rules.allows("/a/one/tmp"));
        assertTrue(rules.allows("/a/one/keep"));
    }

    @Test
    void ignoresGroupsForOtherAgents() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: BadBot
                Disallow: /

                User-agent: *
                Disallow: /private
                """);
        assertTrue(rules.allows("/"));
        assertFalse(rules.allows("/private"));
    }

    @Test
    void appliesGroupSharedBySeveralAgents() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: SomeBot
                User-agent: *
                Disallow: /nope
                """);
        assertFalse(rules.allows("/nope"));
    }

    @Test
    void stripsCommentsAndMatchesQueryStrings() {
        RobotsRules rules = RobotsRules.parse("""
                # site rules
                User-agent: *      # everyone
                Disallow: /search?q=
                """);
        assertFalse(rules.allows("/search?q=shoes"));
        assertTrue(rules.allows("/search"));
    }

    @Test
    void treatsBlockPageHtmlAsNoRules() {
        assertTrue(RobotsRules.parse("<html><body>Just a moment...</body></html>").allows("/"));
    }

    @Test
    void aGroupThatNamesUsReplacesTheGeneralOne() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: *
                Disallow: /private/

                User-agent: allyscan
                Disallow: /drafts/
                """);
        assertFalse(rules.allows("/drafts/a"));
        assertTrue(rules.allows("/private/a"));
    }

    @Test
    void aSiteCanAllowOnlyUs() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: Allyscan
                Disallow:

                User-agent: *
                Disallow: /
                """);
        assertTrue(rules.allows("/anything"));
    }

    @Test
    void groupsForOtherCrawlersAreIgnored() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: OtherBot
                Disallow: /
                """);
        assertTrue(rules.allows("/anything"));
    }
}
