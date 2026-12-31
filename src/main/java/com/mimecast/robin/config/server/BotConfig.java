package com.mimecast.robin.config.server;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.smtp.security.IpBlockList;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Bot configuration for email infrastructure analysis bots.
 * <p>This class represents the configuration for automated bots that analyze
 * email infrastructure and reply with diagnostic information.
 * <p>Each bot can be configured with:
 * <ul>
 *   <li>Address patterns using regex to match bot addresses</li>
 *   <li>IP address restrictions to prevent abuse (allowedIps)</li>
 *   <li>Token-based authentication as alternative to IP restrictions (allowedTokens)</li>
 *   <li>Bot type/name for factory lookup</li>
 * </ul>
 *
 * <p><strong>Authorization:</strong> Bots are authorized if either:
 * <ul>
 *   <li>The sender IP is in allowedIps list (or allowedIps is empty), OR</li>
 *   <li>The bot address contains a token from allowedTokens list (or allowedTokens is empty)</li>
 * </ul>
 * <p>If both lists are empty, all requests are allowed (use with caution).
 *
 * <p>Example configuration:
 * <pre>{@code
 * {
 *   "bots": [
 *     {
 *       "addressPattern": "^robot(\\+[^@]+)?@example\\.com$",
 *       "allowedIps": ["127.0.0.1", "::1", "192.168.1.0/24"],
 *       "allowedTokens": ["secret123", "token456"],
 *       "botName": "session"
 *     }
 *   ]
 * }
 * }</pre>
 */
public class BotConfig extends BasicConfig {

    /**
     * Constructs a new BotConfig instance with null map.
     */
    public BotConfig() {
        super((java.util.Map<String, Object>) null);
    }

    /**
     * Constructs a new BotConfig instance with configuration map.
     *
     * @param map Configuration map.
     */
    public BotConfig(Map<String, Object> map) {
        super(map);
    }

    /**
     * Gets the list of bot definitions.
     *
     * @return List of bot definition maps.
     */
    @SuppressWarnings("unchecked")
    public List<BotDefinition> getBots() {
        List<BotDefinition> definitions = new ArrayList<>();
        
        // Handle null map gracefully.
        if (getMap() == null) {
            return definitions;
        }
        
        List<Map<String, Object>> bots = (List<Map<String, Object>>) getListProperty("bots");
        
        if (bots != null) {
            for (Map<String, Object> botMap : bots) {
                definitions.add(new BotDefinition(botMap));
            }
        }
        
        return definitions;
    }

    /**
     * Default number of threads processing bot messages.
     */
    public static final int DEFAULT_THREADS = 8;

    /**
     * Default number of bot messages allowed to wait for a thread.
     */
    public static final int DEFAULT_QUEUE_SIZE = 1000;

    /**
     * Gets the number of threads processing bot messages.
     *
     * @return Thread count, at least one.
     */
    public int getThreads() {
        return getMap() == null ? DEFAULT_THREADS
                : Math.max(1, Math.toIntExact(getLongProperty("threads", (long) DEFAULT_THREADS)));
    }

    /**
     * Gets the number of bot messages allowed to wait for a thread.
     * <p>Messages for bot addresses arriving while the queue is full are refused with a temporary failure.
     *
     * @return Queue size, at least one.
     */
    public int getQueueSize() {
        return getMap() == null ? DEFAULT_QUEUE_SIZE
                : Math.max(1, Math.toIntExact(getLongProperty("queueSize", (long) DEFAULT_QUEUE_SIZE)));
    }

    /**
     * Default number of seconds bot messages still running or waiting at shutdown are given to finish.
     */
    public static final int DEFAULT_SHUTDOWN_GRACE_SECONDS = 30;

    /**
     * Gets the number of seconds bot messages still running or waiting at shutdown are given to finish.
     *
     * @return Seconds, at least zero.
     */
    public int getShutdownGraceSeconds() {
        return getMap() == null ? DEFAULT_SHUTDOWN_GRACE_SECONDS
                : Math.max(0, Math.toIntExact(getLongProperty("shutdownGraceSeconds",
                (long) DEFAULT_SHUTDOWN_GRACE_SECONDS)));
    }

    /**
     * Gets the retry configuration for report bot endpoint delivery.
     *
     * @return BotRetryConfig instance, with defaults when no {@code retry} object is set.
     */
    @SuppressWarnings("unchecked")
    public BotRetryConfig getRetry() {
        if (getMap() == null || !getMap().containsKey("retry")) {
            return new BotRetryConfig(null);
        }
        return new BotRetryConfig((Map<String, Object>) getMapProperty("retry"));
    }

    /**
     * Represents a single bot definition.
     */
    public static class BotDefinition extends BasicConfig {
        /**
         * Parsed allowedIps lists, kept apart from the SMTP whitelist's so that neither makes the other parse again.
         * <p>Keyed by entries, so bots listing the same entries share one, and a changed list adds one.
         */
        private static final Map<List<String>, AllowedIps> ALLOWED_IPS = new ConcurrentHashMap<>();

        /**
         * An allowedIps list and its parsed entries.
         */
        private record AllowedIps(List<String> entries, IpBlockList blocks) {
        }

        private Pattern compiledPattern;

        /**
         * Constructs a new BotDefinition.
         *
         * @param map Configuration map.
         */
        public BotDefinition(Map<String, Object> map) {
            super(map);
            compilePattern();
        }

        /**
         * Compiles the address pattern regex.
         */
        private void compilePattern() {
            String pattern = getAddressPattern();
            if (pattern != null && !pattern.isEmpty()) {
                try {
                    compiledPattern = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("Invalid regex pattern for bot address: " + pattern, e);
                }
            }
        }

        /**
         * Gets the address pattern regex.
         *
         * @return Address pattern string.
         */
        public String getAddressPattern() {
            return getStringProperty("addressPattern", "");
        }

        /**
         * Gets the compiled pattern.
         *
         * @return Compiled Pattern or null if not set.
         */
        public Pattern getCompiledPattern() {
            return compiledPattern;
        }

        /**
         * Gets the list of allowed IP addresses or CIDR blocks.
         * <p>Used for IP-based authorization. If empty, IP check is skipped.
         *
         * @return List of IP address strings.
         */
        @SuppressWarnings("unchecked")
        public List<String> getAllowedIps() {
            List<String> ips = (List<String>) getListProperty("allowedIps");
            return ips != null ? ips : new ArrayList<>();
        }

        /**
         * Gets the list of allowed tokens for authentication.
         * <p>Used for token-based authorization. Tokens are extracted from bot addresses
         * <br>like: robotSession+token@example.com
         * <p>If empty, token check is skipped.
         *
         * @return List of token strings.
         */
        @SuppressWarnings("unchecked")
        public List<String> getAllowedTokens() {
            List<String> tokens = (List<String>) getListProperty("allowedTokens");
            return tokens != null ? tokens : new ArrayList<>();
        }

        /**
         * Gets the bot name for factory lookup.
         *
         * @return Bot name string.
         */
        public String getBotName() {
            return getStringProperty("botName", "");
        }

        /**
         * Gets the endpoint URL for bot API calls.
         * <p>Used by bots that need to send data to external services.
         *
         * @return Endpoint URL string, or empty if not set.
         */
        public String getEndpoint() {
            return getStringProperty("endpoint", "");
        }

        /**
         * Checks if TLS certificate verification should be skipped.
         * <p>Useful for development with self-signed certificates.
         *
         * @return true if certificate verification should be skipped.
         */
        public boolean isInsecure() {
            return getBooleanProperty("insecure", false);
        }

        /**
         * Checks if this bot should prefer the envelope MAIL FROM over header
         * addresses (Reply-To/From) when auto-detecting a reply address.
         * <p>Can be overridden per message with the {@code +envelope}/{@code +header}
         * sieve keyword handled by {@link com.mimecast.robin.bots.BotReplyAddressResolver}.
         *
         * @return true if the envelope MAIL FROM should be preferred by default.
         */
        public boolean isReplyToEnvelope() {
            return getBooleanProperty("replyToEnvelope", false);
        }

        /**
         * Checks if this bot replies to bulk and mailing list mail.
         * <p>RFC 3834 asks personal responders not to answer it. The email analysis bot answers explicit,
         * authorized requests, and campaign mail sent to it for analysis is bulk mail, so it replies by default.
         * Other bots do not unless configured to.
         *
         * @return true if Precedence bulk, list or junk and List-Id do not stop a reply.
         */
        public boolean isReplyToBulk() {
            return getBooleanProperty("replyToBulk", "email".equalsIgnoreCase(getBotName()));
        }

        /**
         * Gets authentication type (none, basic, bearer) for endpoint calls.
         *
         * @return Auth type string.
         */
        public String getAuthType() {
            return getStringProperty("authType", "none");
        }

        /**
         * Gets authentication value (username:password for basic, token for bearer).
         *
         * @return Auth value string.
         */
        public String getAuthValue() {
            return getStringProperty("authValue", "");
        }

        /**
         * Default for the most enclosed messages one spam or ham report is learned from.
         */
        public static final int DEFAULT_MAX_MESSAGES = 20;

        /**
         * Whether this bot answers authenticated senders only.
         * <p>Defaults to true for the spam and ham reporting bots, whose reports change what
         * Rspamd learns, and to false for every other bot.
         *
         * @return true if the sender must have authenticated.
         */
        public boolean isRequireAuth() {
            String name = getBotName();
            return getBooleanProperty("requireAuth",
                    "learnspam".equalsIgnoreCase(name) || "learnham".equalsIgnoreCase(name));
        }

        /**
         * Whether a spam or ham report with no attached message is learned as it was sent.
         *
         * @return true to learn the report itself when it encloses no message.
         */
        public boolean isWholeMessage() {
            return getBooleanProperty("wholeMessage", false);
        }

        /**
         * Gets the most enclosed messages one spam or ham report is learned from.
         *
         * @return Limit, at least 1.
         */
        public int getMaxMessages() {
            return Math.max(1, Math.toIntExact(getLongProperty("maxMessages", (long) DEFAULT_MAX_MESSAGES)));
        }

        /**
         * Gets custom headers for endpoint calls.
         *
         * @return Header map.
         */
        @SuppressWarnings("unchecked")
        public Map<String, String> getHeaders() {
            return (Map<String, String>) getMapProperty("headers");
        }

        /**
         * Checks if the given address matches this bot's pattern.
         *
         * @param address Email address to check.
         * @return true if address matches pattern.
         */
        public boolean matchesAddress(String address) {
            if (compiledPattern == null || address == null || address.isEmpty()) {
                return false;
            }
            return compiledPattern.matcher(address).matches();
        }

        /**
         * Checks if the bot request is authorized based on IP or token.
         * <p>Authorization logic:
         * <ul>
         *   <li>If both allowedIps and allowedTokens are empty: allow all (NOT recommended for production)</li>
         *   <li>If only allowedIps is populated: must match IP</li>
         *   <li>If only allowedTokens is populated: must match token</li>
         *   <li>If both are populated: must match IP OR token (either is sufficient)</li>
         * </ul>
         *
         * @param address Bot address to check for token.
         * @param ipAddress IP address to check.
         * @return true if authorized by IP or token.
         */
        public boolean isAuthorized(String address, String ipAddress) {
            List<String> allowedIps = getAllowedIps();
            List<String> allowedTokens = getAllowedTokens();

            boolean hasIpRestriction = !allowedIps.isEmpty();
            boolean hasTokenRestriction = !allowedTokens.isEmpty();

            // If neither restriction is configured, allow all (use with caution).
            if (!hasIpRestriction && !hasTokenRestriction) {
                return true;
            }

            // Check IP authorization (if IP restriction is configured).
            boolean ipAuthorized = false;
            if (hasIpRestriction) {
                ipAuthorized = isIpAllowedInternal(ipAddress, allowedIps);
            }

            // Check token authorization (if token restriction is configured).
            boolean tokenAuthorized = false;
            if (hasTokenRestriction) {
                tokenAuthorized = hasValidTokenInternal(address, allowedTokens);
            }

            // If both restrictions are configured, either can authorize.
            if (hasIpRestriction && hasTokenRestriction) {
                return ipAuthorized || tokenAuthorized;
            }

            // If only IP restriction is configured, must pass IP check.
            if (hasIpRestriction) {
                return ipAuthorized;
            }

            // If only token restriction is configured, must pass token check.
            return tokenAuthorized;
        }

        /**
         * Internal method to check if IP is allowed.
         *
         * @param ipAddress IP address to check.
         * @param allowedIps List of allowed IPs.
         * @return true if IP is allowed or list is empty.
         */
        private boolean isIpAllowedInternal(String ipAddress, List<String> allowedIps) {
            if (allowedIps.isEmpty()) {
                return true; // No IP restriction.
            }
            if (ipAddress == null || ipAddress.isEmpty()) {
                return false;
            }

            AllowedIps allowed = ALLOWED_IPS.computeIfAbsent(allowedIps,
                    entries -> new AllowedIps(entries, new IpBlockList("bot allowedIps")));
            return allowed.blocks().match(ipAddress, allowed.entries()) != null;
        }

        /**
         * Internal method to check if address contains valid token.
         *
         * @param address Bot address to check.
         * @param allowedTokens List of allowed tokens.
         * @return true if token is valid or list is empty.
         */
        private boolean hasValidTokenInternal(String address, List<String> allowedTokens) {
            if (allowedTokens.isEmpty()) {
                return true; // No token restriction.
            }
            if (address == null || address.isEmpty()) {
                return false;
            }

            // Extract token from address (format: prefix+token@domain or prefix+token+reply+...@domain).
            int plusIndex = address.indexOf('+');
            int atIndex = address.indexOf('@');
            if (plusIndex != -1 && atIndex != -1 && plusIndex < atIndex) {
                String tokenPart = address.substring(plusIndex + 1, atIndex);
                // Handle formats like token+reply+...
                int nextPlusIndex = tokenPart.indexOf('+');
                if (nextPlusIndex != -1) {
                    tokenPart = tokenPart.substring(0, nextPlusIndex);
                }

                // Check if extracted token matches any configured token.
                final String extractedToken = tokenPart;
                return allowedTokens.stream().anyMatch(token -> token.equals(extractedToken));
            }

            return false;
        }
    }
}
