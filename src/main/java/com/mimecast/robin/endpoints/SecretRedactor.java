package com.mimecast.robin.endpoints;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Hides secrets from configuration, environment variables and system properties shown by the service endpoint.
 *
 * <p>Configuration is shown with secret references already resolved, so a value is hidden by the name of its key:
 * one whose last word names a password, secret, token, key, credential or similar, or several of them, such as
 * {@code pass}, {@code apiKey}, {@code keyStorePassword}, {@code DB_PWD} or {@code allowedTokens}. A name whose last
 * word says what else it holds, such as {@code keyPath}, {@code keyTtlSeconds} or {@code passwordQuery}, is shown,
 * as is a key naming where something is kept, such as {@code queueKey}.
 * <p>Within any value, a password in a URL, such as a database address, and a password, secret or token set in a
 * query string or a {@code -Dname=value} option are hidden.
 */
final class SecretRedactor {

    /**
     * Shown in place of a hidden value.
     */
    static final String REDACTED = "[redacted]";

    /**
     * Last words of names whose values are hidden.
     */
    private static final Set<String> SECRET_WORDS = Set.of("pass", "auth", "key", "authorization", "credential",
            "dsn", "cookie", "apikey");

    /**
     * Endings of last words of names whose values are hidden, as in PGPASSWORD.
     */
    private static final List<String> SECRET_ENDINGS = List.of("password", "passwd", "pwd", "secret", "token",
            "passphrase");

    /**
     * Words before a last word {@code key} that make it the name of where something is kept, not a secret.
     */
    private static final Set<String> STORAGE_WORDS = Set.of("queue", "cache", "lock", "prefix", "redis", "partition");

    /**
     * Splits a name into words at case changes and at characters that are not letters or digits.
     */
    private static final Pattern WORD_BOUNDARY = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|[^A-Za-z0-9]+");

    /**
     * Password in the user information of a URL, as in scheme://user:password@host.
     */
    private static final Pattern URL_PASSWORD = Pattern.compile("(://[^/:@\\s]*:)[^@/\\s]+@");

    /**
     * Password, secret or token set in a query string, connection string or option, as in {@code ?password=},
     * {@code ;pwd=} or {@code -Dmail.smtp.password=}.
     */
    private static final Pattern SETTING_SECRET = Pattern.compile(
            "((?:^|[\\s?&;])(?:-D)?[\\w.-]*(?:password|passwd|pwd|passphrase|secret|token|apikey|api_key)[\\w.-]*=)"
                    + "[^\\s&;]+",
            Pattern.CASE_INSENSITIVE);

    private SecretRedactor() {
        // Utility class.
    }

    /**
     * Copies a configuration value with its secrets hidden.
     *
     * @param value Map, list or scalar.
     * @return Copy with secret values replaced.
     */
    static Object redact(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object item = entry.getValue();
                copy.put(key, isSecret(key) && !(item instanceof Map) ? hide(item) : redact(item));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(redact(item));
            }
            return copy;
        }
        if (value instanceof String text) {
            String hidden = URL_PASSWORD.matcher(text).replaceAll("$1" + REDACTED + "@");
            return SETTING_SECRET.matcher(hidden).replaceAll("$1" + REDACTED);
        }
        return value;
    }

    /**
     * Gets the value of an environment variable or system property as shown, hidden when its name is secret.
     *
     * @param name  Variable name.
     * @param value Variable value.
     * @return Value as shown.
     */
    static String redactVariable(String name, String value) {
        if (isSecret(name)) {
            return String.valueOf(hide(value));
        }
        return String.valueOf(redact(value));
    }

    /**
     * Tells whether a name holds a secret, by its last word.
     *
     * @param name Key or variable name.
     * @return True if its value is to be hidden.
     */
    static boolean isSecret(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String[] words = WORD_BOUNDARY.split(name.trim());
        if (words.length == 0) {
            return false;
        }
        String last = singular(words[words.length - 1].toLowerCase(Locale.ROOT));
        String before = words.length > 1 ? words[words.length - 2].toLowerCase(Locale.ROOT) : "";
        if ("value".equals(last)) {
            return "auth".equals(before);
        }
        if ("key".equals(last) && STORAGE_WORDS.contains(before)) {
            return false;
        }
        return SECRET_WORDS.contains(last) || SECRET_ENDINGS.stream().anyMatch(last::endsWith);
    }

    /**
     * Takes the plural ending off a word, so that {@code allowedTokens} is judged as a token is.
     *
     * @param word Word in lower case.
     * @return The word without a last s; one ending in ss, such as {@code pass}, is no plural.
     */
    private static String singular(String word) {
        return word.length() > 2 && word.endsWith("s") && !word.endsWith("ss")
                ? word.substring(0, word.length() - 1) : word;
    }

    /**
     * Hides a value, leaving an unset or empty one as it is so it still shows as not configured, and a
     * switch, which is no secret: {@code auth} is a key in one file and whether to authenticate in others.
     *
     * @param value Value.
     * @return Replacement.
     */
    private static Object hide(Object value) {
        if (value == null || value instanceof Boolean || (value instanceof String text && text.isEmpty())) {
            return value;
        }
        return REDACTED;
    }
}
