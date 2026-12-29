package ca.allyscan.audit;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The parts of robots.txt that sites actually use: the group that names us (or the
 * "*" group when none does), with * wildcards, $ end anchors, and longest-match-wins
 * between Allow and Disallow. A file we can't read parses to no rules, which allows
 * everything - the same thing a missing robots.txt means.
 */
final class RobotsRules {

    private record Rule(int length, boolean allow, Pattern pattern) { }

    private static final RobotsRules ALLOW_ALL = new RobotsRules(List.of());

    private final List<Rule> rules;

    private RobotsRules(List<Rule> rules) {
        this.rules = rules;
    }

    static RobotsRules allowAll() {
        return ALLOW_ALL;
    }

    static RobotsRules parse(String body) {
        List<Rule> everyones = new ArrayList<>();
        List<Rule> ours = new ArrayList<>();
        boolean readingAgents = false;
        boolean forEveryone = false;
        boolean forUs = false;
        boolean namesUs = false;

        for (String rawLine : body.split("\\R")) {
            String line = rawLine.split("#", 2)[0].trim();
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String field = line.substring(0, colon).trim().toLowerCase();
            String value = line.substring(colon + 1).trim();

            if (field.equals("user-agent")) {
                if (!readingAgents) {
                    readingAgents = true;      // a directive ended the last group, so this starts a new one
                    forEveryone = false;
                    forUs = false;
                }
                forEveryone |= value.equals("*");
                forUs |= value.equalsIgnoreCase(CrawlerIdentity.NAME);
                namesUs |= forUs;
            } else if (field.equals("allow") || field.equals("disallow")) {
                readingAgents = false;
                // "Disallow:" with no value is the explicit way to say "nothing is off limits".
                if (value.isEmpty() || !(forEveryone || forUs)) {
                    continue;
                }
                Rule rule = new Rule(value.length(), field.equals("allow"), compile(value));
                if (forEveryone) {
                    everyones.add(rule);
                }
                if (forUs) {
                    ours.add(rule);
                }
            } else {
                readingAgents = false;
            }
        }
        // A group written for us replaces the general one, even when it has no rules.
        List<Rule> rules = namesUs ? ours : everyones;
        return rules.isEmpty() ? ALLOW_ALL : new RobotsRules(rules);
    }

    boolean allows(String pathAndQuery) {
        Rule best = null;
        for (Rule rule : rules) {
            if (!rule.pattern().matcher(pathAndQuery).lookingAt()) {
                continue;
            }
            boolean better = best == null
                    || rule.length() > best.length()
                    || (rule.length() == best.length() && rule.allow());
            if (better) {
                best = rule;
            }
        }
        return best == null || best.allow();
    }

    private static Pattern compile(String value) {
        boolean anchored = value.endsWith("$");
        String path = anchored ? value.substring(0, value.length() - 1) : value;

        StringBuilder regex = new StringBuilder();
        String[] literals = path.split("\\*", -1);
        for (int i = 0; i < literals.length; i++) {
            if (i > 0) {
                regex.append(".*");
            }
            regex.append(Pattern.quote(literals[i]));
        }
        return Pattern.compile(regex + (anchored ? "$" : ""));
    }
}
