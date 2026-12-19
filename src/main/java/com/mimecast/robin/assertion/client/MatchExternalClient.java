package com.mimecast.robin.assertion.client;

import com.mimecast.robin.assertion.AssertException;
import com.mimecast.robin.assertion.AssertExternalGroup;
import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.config.assertion.external.MatchExternalClientConfig;
import com.mimecast.robin.util.Magic;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Match external client.
 * <p>This provides a means to match regular expressions against strings, and to compare numbers found in them.
 */
public abstract class MatchExternalClient extends ExternalClient {

    /**
     * Assert external config instance.
     */
    protected MatchExternalClientConfig config;

    /**
     * Verify no data found.
     */
    protected Boolean verifyNone = false;

    /**
     * Verify patterns.
     */
    protected final List<Pattern> verifyPatterns = new ArrayList<>();

    /**
     * Compiled patterns.
     */
    protected final List<AssertExternalGroup> matchGroups = new ArrayList<>();
    protected final List<AssertExternalGroup> refuseGroups = new ArrayList<>();

    /**
     * Compiled number comparisons.
     */
    protected final List<Comparison> comparisons = new ArrayList<>();

    /**
     * Comparison operators.
     */
    private static final Map<String, BiPredicate<Double, Double>> OPERATORS = Map.of(
            "==", (a, b) -> a.compareTo(b) == 0,
            "!=", (a, b) -> a.compareTo(b) != 0,
            "<", (a, b) -> a < b,
            "<=", (a, b) -> a <= b,
            ">", (a, b) -> a > b,
            ">=", (a, b) -> a >= b
    );

    /**
     * Why the data last failed {@code verify} or {@code compare}, for the failure message.
     */
    protected String verifyFailure = "";

    /**
     * Sets config instance.
     *
     * @param config MatchExternalClient instance.
     * @return Self.
     */
    @Override
    public MatchExternalClient setConfig(BasicConfig config) {
        this.config = new MatchExternalClientConfig(config.getMap());
        return this;
    }

    /**
     * Run matches.
     *
     * @param list List of String.
     * @throws AssertException Assertion exception.
     */
    public void runMatches(List<String> list) throws AssertException {
        compilePatterns(config.getMatch(connection.getSession()), matchGroups); // Precompile match patterns for performance.
        compilePatterns(magicReplace(config.getRefuse()), refuseGroups); // Precompile refuse patterns for performance.

        checkPatterns(list, true); // Match patterns to log lines.
        checkPatterns(list, false); // Refuse patterns to log lines.

        verifyMatches(); // Evaluate unmatched assertion and except.
        magicMatches(list); // Evaluate magic matches and record findings in Session magic.
    }

    /**
     * Magic replace pattern groups.
     *
     * @param groups List of List of String.
     * @return List of List of String.
     */
    protected List<List<String>> magicReplace(List<List<String>> groups) {
        List<List<String>> results = new ArrayList<>();
        for (List<String> group : groups) {
            List<String> replaced = new ArrayList<>();
            for (String pattern : group) {
                replaced.add(Magic.magicReplace(pattern, connection.getSession()));
            }
            results.add(replaced);
        }
        return results;
    }

    /**
     * Precompile verify patterns and number comparisons for performance.
     *
     * @throws AssertException When a comparison has an unknown operator or a value that is not a number.
     */
    protected void compileVerify() throws AssertException {
        for (String assertion : config.getVerify()) {
            verifyPatterns.add(Pattern.compile(Magic.magicReplace(assertion, connection.getSession()), Pattern.CASE_INSENSITIVE));
        }

        for (Map<String, Object> compare : config.getCompare()) {
            String pattern = Magic.magicReplace(String.valueOf(compare.get("pattern")), connection.getSession());
            String operator = String.valueOf(compare.get("op")).trim();
            String value = Magic.magicReplace(String.valueOf(compare.get("value")), connection.getSession());

            Double expected = number(value);
            if (!OPERATORS.containsKey(operator) || expected == null) {
                throw new AssertException("Invalid compare " + compare + ", expected an operator of " + OPERATORS.keySet() + " and a number value");
            }
            comparisons.add(new Comparison(Pattern.compile(pattern, Pattern.CASE_INSENSITIVE), operator, expected));
        }
    }

    /**
     * Precompile match and refuse patterns for performance.
     *
     * @param groups    List of List of String.
     * @param container List of AssertGroup instances.
     */
    protected void compilePatterns(List<List<String>> groups, List<AssertExternalGroup> container) {
        // Make new list of assertions with precompiled patterns for performance.
        // Additionally, we need a result field to track matches.
        for (List<String> list : groups) {
            List<Pattern> compiled = new ArrayList<>();
            for (String assertion : list) {
                compiled.add(Pattern.compile(assertion, Pattern.CASE_INSENSITIVE));
            }

            container.add(new AssertExternalGroup().setPatterns(compiled));
        }
    }

    /**
     * Check data is complete.
     *
     * <p>One line must match every {@code verify} pattern and every {@code compare} must hold.
     *
     * @param list List of String.
     * @return Boolean.
     */
    protected boolean checkVerify(List<String> list) {
        if (list != null) {

            // Loop log lines.
            for (String entry : list) {
                if (checkVerifyEntry(entry)) {
                    return checkCompare(list);
                }
            }
        }

        verifyFailure = "did not match verify patterns " + verifyPatterns;
        return false;
    }

    /**
     * Check every comparison holds.
     *
     * <p>Each comparison reads the number in group 1, or the whole match, of the first line its pattern matches.
     *
     * @param list List of String.
     * @return Boolean.
     */
    protected boolean checkCompare(List<String> list) {
        for (Comparison comparison : comparisons) {
            String found = null;
            for (String line : list) {
                Matcher m = comparison.pattern().matcher(line);
                if (m.find()) {
                    found = m.groupCount() == 0 ? m.group() : m.group(1);
                    break;
                }
            }

            if (found == null) {
                verifyFailure = "did not match compare pattern " + comparison.pattern();
                return false;
            }

            Double actual = number(found);
            if (actual == null || !OPERATORS.get(comparison.operator()).test(actual, comparison.expected())) {
                verifyFailure = "did not compare: " + found + " " + comparison.operator() + " " + comparison.expected()
                        + " is false for " + comparison.pattern();
                return false;
            }
        }

        return true;
    }

    /**
     * Parses a number, including the Prometheus infinities.
     *
     * @param value String.
     * @return Double, or null when not a number.
     */
    static Double number(String value) {
        String trimmed = value.trim();
        if (trimmed.equalsIgnoreCase("+Inf") || trimmed.equalsIgnoreCase("Inf")) {
            return Double.POSITIVE_INFINITY;
        }
        if (trimmed.equalsIgnoreCase("-Inf")) {
            return Double.NEGATIVE_INFINITY;
        }

        try {
            return Double.parseDouble(trimmed);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Compiled number comparison.
     *
     * @param pattern  Pattern whose group 1, or whole match, is the number.
     * @param operator Comparison operator.
     * @param expected Number to compare with.
     */
    protected record Comparison(Pattern pattern, String operator, Double expected) {
    }

    /**
     * Check data entry.
     *
     * @param entry String.
     * @return Boolean.
     */
    protected boolean checkVerifyEntry(String entry) {
        boolean valid = true;

        for (Pattern pattern : verifyPatterns) {
            if (!pattern.matcher(entry).find()) {
                valid = false;
            }
        }

        return valid;
    }

    /**
     * Match data entries to patterns.
     *
     * @param list     List of String.
     * @param positive Success on match.
     * @throws AssertException Assertion exception.
     */
    protected void checkPatterns(List<String> list, boolean positive) throws AssertException {
        if (list != null) {
            for (String line : list) {
                matchPatterns(line, positive);
            }

            // Evaluate if all positive patterns matched.
            if (positive) {
                for (AssertExternalGroup group : matchGroups) {
                    if (group.getMatched().size() == group.getPatterns().size()) {
                        log.info("AssertExternal matched: {}", group.getMatched());
                    }
                }
            }
        }
    }

    /**
     * Match data entry to patterns.
     *
     * @param entry    Data entry.
     * @param positive Success on match.
     * @throws AssertException Assertion exception.
     */
    protected void matchPatterns(String entry, boolean positive) throws AssertException {
        // Choose positive or negative matching groups
        List<AssertExternalGroup> groups = positive ? matchGroups : refuseGroups;

        for (AssertExternalGroup group : groups) {
            // Skip matched.
            if (!group.hasMatched()) {

                // Loop and match.
                matchEntry(group, entry, positive);
            }
        }
    }

    /**
     * Match data entry to pattern group.
     *
     * @param group    AssertGroup instance.
     * @param entry    Log entry.
     * @param positive Success on match.
     * @throws AssertException Assertion exception.
     */
    protected void matchEntry(AssertExternalGroup group, String entry, boolean positive) throws AssertException {
        for (Pattern pattern : group.getPatterns()) {
            Matcher m = pattern.matcher(entry);
            if (m.find()) {
                group.addMatched(pattern);

                if (!positive) {
                    log.debug("AssertExternal log: {}", entry);
                    log.error("AssertExternal matched refuse: {}", pattern);
                }
            }
        }

        if (!positive && group.getMatched().size() == group.getPatterns().size()) {
            throw new AssertException("Found refuse pattern " + group.getMatched() + " in logs");
        }
    }

    /**
     * Check all matches have matched.
     *
     * @throws AssertException Assertion exception.
     */
    protected void verifyMatches() throws AssertException {
        for (AssertExternalGroup group : matchGroups) {
            if (!group.hasMatched()) {
                throw new AssertException("Unable to find pattern " + group.getUnmatched() + " in data");
            }
        }
    }

    /**
     * Record matches in Session magic.
     * <p>Record group 1 is there is one else full match.
     * <p>The first match in this data wins and replaces any value from an earlier assertion or envelope.
     *
     * @param list List of String.
     */
    protected void magicMatches(List<String> list) {
        if (list != null) {
            Map<String, Pattern> patterns = new HashMap<>();
            for (Map<String, String> magic : config.getMagic()) {
                patterns.put(magic.get("name"), Pattern.compile(Magic.magicReplace(magic.get("pattern"), connection.getSession()), Pattern.CASE_INSENSITIVE));
            }

            Set<String> captured = new HashSet<>();
            for (String line : list) {
                if (line != null) {
                    for (Map.Entry<String, Pattern> pattern : patterns.entrySet()) {
                        if (!captured.contains(pattern.getKey())) {
                            Matcher m = pattern.getValue().matcher(line);
                            if (m.find()) {
                                String group = m.groupCount() == 0 ? m.group() : m.group(1);
                                if (group != null) {
                                    connection.getSession().putMagic(pattern.getKey(), group);
                                    captured.add(pattern.getKey());
                                    log.info("AssertExternal matched and saved magic: {} = {}", pattern.getKey(), group);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Log results.
     *
     * @param list List of String.
     */
    @SuppressWarnings("rawtypes")
    public void logResults(List<String> list) {
        if (list.isEmpty()) {
            log.trace("Results: {}", list);
        } else {
            log.trace("Results:");
            for (Object line : list) {
                log.trace(line);
            }
        }
    }
}
