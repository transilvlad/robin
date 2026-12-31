package com.mimecast.robin.storage.s3;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Signs S3 requests with AWS Signature Version 4, which S3 compatible stores take as well.
 */
final class S3Signer {
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
    private static final String UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~";

    private S3Signer() {}

    /**
     * Formats the time of a request as the {@code x-amz-date} header gives it.
     */
    static String timestamp(ZonedDateTime time) {
        return TIMESTAMP.format(time.withZoneSameInstant(ZoneOffset.UTC));
    }

    /**
     * Builds the Authorization header of a request with no query string.
     *
     * @param method      HTTP method.
     * @param encodedPath Path as sent, each segment encoded by {@link #encodePath(String)}.
     * @param headers     Headers to sign with their values as sent; must hold {@code host} and {@code x-amz-date}.
     * @param payloadHash SHA-256 of the body in hexadecimal.
     * @param region      Region of the store.
     * @param accessKey   Access key.
     * @param secretKey   Secret key.
     * @return Header value.
     */
    static String authorization(String method, String encodedPath, Map<String, String> headers, String payloadHash,
                                String region, String accessKey, String secretKey) {
        TreeMap<String, String> signed = new TreeMap<>();
        headers.forEach((name, value) -> signed.put(name.toLowerCase(Locale.ROOT), value.trim().replaceAll("\\s+", " ")));
        String timestamp = signed.get("x-amz-date");
        String date = timestamp.substring(0, 8);

        StringBuilder canonicalHeaders = new StringBuilder();
        signed.forEach((name, value) -> canonicalHeaders.append(name).append(':').append(value).append('\n'));
        String signedHeaders = String.join(";", signed.keySet());
        String canonicalRequest = method + "\n" + encodedPath + "\n\n" + canonicalHeaders + "\n" + signedHeaders
                + "\n" + payloadHash;

        String scope = date + "/" + region + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n" + timestamp + "\n" + scope + "\n"
                + sha256(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] key = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), date);
        key = hmac(hmac(hmac(key, region), "s3"), "aws4_request");
        String signature = HexFormat.of().formatHex(hmac(key, stringToSign));

        return "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + scope + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;
    }

    /**
     * Encodes a path as S3 signs it: every byte but unreserved characters and the slashes between segments.
     *
     * @param path Path starting with a slash.
     * @return Encoded path.
     */
    static String encodePath(String path) {
        StringBuilder encoded = new StringBuilder(path.length() + 16);
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if (c == '/' || UNRESERVED.indexOf(c) >= 0) {
                encoded.append(c);
            } else {
                encoded.append('%').append(String.format("%02X", b & 0xFF));
            }
        }
        return encoded.toString();
    }

    static String sha256(byte[] bytes) {
        return HexFormat.of().formatHex(digest().digest(bytes));
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}
