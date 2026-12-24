package com.mimecast.robin.signing;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mimecast.robin.config.server.RspamdConfig.RobinAdminKeySourceConfig;
import com.mimecast.robin.signing.DkimSigningMetrics.Reason;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * DKIM keys of the {@code robin-admin} key source: Robin Admin's signing key API.
 * <p>For each sender domain Robin asks {@code GET {url}/api/dkim/signing-key?domain=<domain>} with
 * {@code Authorization: Bearer <API key>}, and Robin Admin answers:
 * <ul>
 *   <li>200 {@code {"domain", "selector", "pem"}}: sign with that domain, selector and key</li>
 *   <li>404: the domain has no active selector, so its mail is not signed</li>
 *   <li>400: as 404, warned of once per domain</li>
 *   <li>401 or 403: Robin's API key is refused, {@link Reason#KEY_UNAUTHORIZED}</li>
 *   <li>anything else, a timeout, no connection or a malformed answer: {@link Reason#LOOKUP_FAILED}</li>
 * </ul>
 * Each answer but a failed lookup is kept in memory per domain for {@code cacheSeconds}, so a domain
 * without a key does not ask Robin Admin for every message. While Robin Admin fails, the last answer for
 * the domain is used instead, if it is no older than {@code staleSeconds}, so an outage holds only the mail
 * of domains Robin has no answer for. The key is never written to disk or logged.
 */
public final class RobinAdminDkimKeySource implements DkimKeySource {
    private static final Logger log = LogManager.getLogger(RobinAdminDkimKeySource.class);

    static final String PATH = "api/dkim/signing-key";
    private static final int MAX_ANSWER_BYTES = 64 * 1024;
    private static final int MAX_CACHED_DOMAINS = 10_000;
    static final int MAX_WARNED_DOMAINS = 1000;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_](?:[A-Za-z0-9._-]{0,252})");

    private static final OkHttpClient BASE_CLIENT = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).build();

    private static volatile RobinAdminDkimKeySource instance;

    private final Settings settings;
    private final HttpUrl baseUrl;
    private final OkHttpClient client;
    private final LongSupplier nanoClock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Set<String> warnedBadRequest = ConcurrentHashMap.newKeySet();

    /**
     * Settings a key source is made with; a reload that changes them replaces the key source and its cache.
     */
    record Settings(String url, String apiKeyFile, long timeoutMillis, int cacheSeconds, int staleSeconds) {
        static Settings of(RobinAdminKeySourceConfig config) {
            return new Settings(config.getUrl(), config.getApiKeyFile(), config.getTimeoutMillis(),
                    config.getCacheSeconds(), config.getStaleSeconds());
        }
    }

    /**
     * Robin Admin's answer for a domain.
     */
    private sealed interface Answer permits Found, NotFound, Refused {
    }

    private record Found(String domain, String selector, String pem) implements Answer {
    }

    private record NotFound() implements Answer {
    }

    private record Refused(int status) implements Answer {
    }

    /**
     * An answer, when Robin Admin gave it, and when Robin Admin was last asked for it; {@code warned} once it was
     * used while Robin Admin fails.
     */
    private record Cached(Answer answer, long fetchedNanos, long askedNanos, boolean warned) {
    }

    /**
     * Constructs a new RobinAdminDkimKeySource.
     *
     * @param settings  Settings, validated.
     * @param nanoClock Clock the cache expires by, in nanoseconds.
     */
    RobinAdminDkimKeySource(Settings settings, LongSupplier nanoClock) {
        this.settings = settings;
        this.baseUrl = HttpUrl.get(settings.url().strip());
        this.client = BASE_CLIENT.newBuilder()
                .callTimeout(settings.timeoutMillis(), TimeUnit.MILLISECONDS)
                .connectTimeout(settings.timeoutMillis(), TimeUnit.MILLISECONDS)
                .readTimeout(settings.timeoutMillis(), TimeUnit.MILLISECONDS)
                .writeTimeout(settings.timeoutMillis(), TimeUnit.MILLISECONDS)
                .build();
        this.nanoClock = nanoClock;
    }

    /**
     * Gets the key source for the given settings, keeping its cache while they stay the same.
     *
     * @param config Robin Admin key source configuration, validated.
     * @return Key source.
     */
    public static RobinAdminDkimKeySource getInstance(RobinAdminKeySourceConfig config) {
        Settings settings = Settings.of(config);
        RobinAdminDkimKeySource current = instance;
        if (current == null || !current.settings.equals(settings)) {
            synchronized (RobinAdminDkimKeySource.class) {
                current = instance;
                if (current == null || !current.settings.equals(settings)) {
                    current = new RobinAdminDkimKeySource(settings, System::nanoTime);
                    instance = current;
                }
            }
        }
        return current;
    }

    /**
     * Drops the shared key source and its cache.
     */
    public static void reset() {
        instance = null;
    }

    @Override
    public List<SigningKey> lookup(String senderDomain) throws DkimLookupException {
        String domain = senderDomain.toLowerCase(Locale.ROOT);
        long now = nanoClock.getAsLong();
        Cached cached = cache.get(domain);
        Answer answer;
        if (cached != null && now - cached.askedNanos() < TimeUnit.SECONDS.toNanos(settings.cacheSeconds())) {
            answer = cached.answer();
        } else {
            try {
                answer = fetch(domain);
                remember(domain, answer, now);
            } catch (DkimLookupException e) {
                if (e.getReason() != Reason.LOOKUP_FAILED || cached == null
                        || now - cached.fetchedNanos() >= TimeUnit.SECONDS.toNanos(settings.staleSeconds())) {
                    throw e;
                }
                // Signed, or not, as when Robin Admin last answered: held, the mail of every domain would wait for it.
                // Robin Admin is asked again after cacheSeconds, so each message does not wait out its timeout.
                // Unless another lookup stored a newer answer meanwhile, such as a rotated key.
                if (!cache.replace(domain, cached, new Cached(cached.answer(), cached.fetchedNanos(), now, true))) {
                    Cached newer = cache.get(domain);
                    if (newer != null) {
                        cached = newer;
                    }
                } else if (!cached.warned()) {
                    log.warn("Using Robin Admin's last answer for the DKIM signing key of domain={}, {} seconds old,"
                                    + " until it answers again: {}", domain,
                            TimeUnit.NANOSECONDS.toSeconds(now - cached.fetchedNanos()), e.getMessage());
                }
                answer = cached.answer();
            }
        }

        return switch (answer) {
            case Found found -> List.of(new SigningKey(found.domain(), found.selector(), "Robin Admin",
                    found::pem));
            case NotFound ignored -> List.of();
            case Refused refused -> throw new DkimLookupException(Reason.KEY_UNAUTHORIZED,
                    "Robin Admin refused Robin's API key with HTTP " + refused.status()
                            + "; check dkimSigning robinAdmin.apiKeyFile", null);
        };
    }

    /**
     * Asks Robin Admin for a domain's key.
     *
     * @param domain Sender domain, in lower case.
     * @return Answer to keep.
     * @throws DkimLookupException If Robin Admin did not answer, or the API key cannot be read.
     */
    private Answer fetch(String domain) throws DkimLookupException {
        String apiKey;
        try {
            apiKey = RobinAdminKeySourceConfig.readApiKey(settings.apiKeyFile());
        } catch (IOException e) {
            throw new DkimLookupException(Reason.KEY_UNAUTHORIZED, "dkimSigning robinAdmin." + e.getMessage(), e);
        }
        Request request;
        try {
            request = new Request.Builder()
                    .url(baseUrl.newBuilder().addPathSegments(PATH).addQueryParameter("domain", domain).build())
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Accept", "application/json")
                    .get()
                    .build();
        } catch (IllegalArgumentException e) {
            // Thrown for a key OkHttp cannot send as a header; its message would hold the key.
            throw new DkimLookupException(Reason.KEY_UNAUTHORIZED,
                    "dkimSigning robinAdmin.apiKeyFile does not hold a key that can be sent", null);
        }

        try (Response response = client.newCall(request).execute()) {
            int status = response.code();
            switch (status) {
                case 200:
                    return found(domain, response);
                case 404:
                    log.debug("Robin Admin has no DKIM signing key for domain={}", domain);
                    return new NotFound();
                case 400:
                    if (warnedBadRequest.size() < MAX_WARNED_DOMAINS && warnedBadRequest.add(domain)) {
                        log.warn("Robin Admin refused the DKIM signing key request for domain={} as bad;"
                                + " its mail is not signed", domain);
                    }
                    return new NotFound();
                case 401, 403:
                    return new Refused(status);
                default:
                    throw new DkimLookupException(Reason.LOOKUP_FAILED,
                            "Robin Admin answered the DKIM signing key request with HTTP " + status, null);
            }
        } catch (IOException e) {
            throw new DkimLookupException(Reason.LOOKUP_FAILED,
                    "Robin Admin did not answer the DKIM signing key request: " + e.getMessage(), e);
        }
    }

    /**
     * Reads a key from Robin Admin's answer.
     */
    private static Found found(String domain, Response response) throws IOException, DkimLookupException {
        byte[] body;
        try (InputStream stream = response.body().byteStream()) {
            body = stream.readNBytes(MAX_ANSWER_BYTES + 1);
        }
        try {
            if (body.length > MAX_ANSWER_BYTES) {
                throw new JsonParseException("answer too large");
            }
            JsonElement json = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
            if (!json.isJsonObject()) {
                throw new JsonParseException("not an object");
            }
            JsonObject object = json.getAsJsonObject();
            String signingDomain = object.has("domain") ? string(object, "domain") : domain;
            String selector = string(object, "selector");
            String pem = string(object, "pem");
            if (!NAME.matcher(signingDomain).matches() || !NAME.matcher(selector).matches() || pem.isBlank()) {
                throw new JsonParseException("domain, selector or pem not valid");
            }
            return new Found(signingDomain, selector, pem);
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException e) {
            // Never the body: it holds the key.
            throw new DkimLookupException(Reason.LOOKUP_FAILED,
                    "Robin Admin answered the DKIM signing key request for " + domain + " with malformed JSON", null);
        }
    }

    private static String string(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new JsonParseException(name + " is not a string");
        }
        return value.getAsString();
    }

    /**
     * Keeps an answer for {@code cacheSeconds}, and for use while Robin Admin fails for {@code staleSeconds}.
     * <p>With {@link #MAX_CACHED_DOMAINS} kept, answers too old for either go first, then the oldest tenth.
     */
    private void remember(String domain, Answer answer, long now) {
        long keepNanos = TimeUnit.SECONDS.toNanos(Math.max(settings.cacheSeconds(), settings.staleSeconds()));
        if (keepNanos == 0) {
            return;
        }
        if (cache.size() >= MAX_CACHED_DOMAINS) {
            cache.values().removeIf(cached -> now - cached.fetchedNanos() >= keepNanos);
            if (cache.size() >= MAX_CACHED_DOMAINS) {
                cache.entrySet().stream()
                        .sorted(Comparator.comparingLong(entry -> entry.getValue().fetchedNanos() - now))
                        .limit(Math.max(0, cache.size() - MAX_CACHED_DOMAINS * 9L / 10))
                        .map(Map.Entry::getKey)
                        .toList()
                        .forEach(cache::remove);
            }
        }
        cache.put(domain, new Cached(answer, now, now, false));
    }
}
