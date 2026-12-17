package com.mimecast.robin.scanners;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.ToNumberPolicy;
import com.google.gson.reflect.TypeToken;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * References to the external scanner requests that checked a message stored in a local mailbox.
 *
 * <p>A scanner that keeps its results can reuse them when the mailbox owner later asks about the message, instead of
 * scanning it again. Robin vouches that the stored copy is the message the scanner received with only the header
 * changes Robin makes while accepting it: each reference carries the hash of the bytes its scanner received, and the
 * file carries the hash of the stored copy it describes, so it is served only with that exact copy.
 *
 * <p>The files live in a folder of the mailbox that the store API neither lists nor serves, and are kept for a day.
 */
public final class ScannerDeliveryMetadata {
    private static final Logger log = LogManager.getLogger(ScannerDeliveryMetadata.class);

    /**
     * Mailbox folder holding the references, named so it cannot be taken for a Maildir folder.
     */
    public static final String DIRECTORY = ".scanner-metadata";

    static final long RETENTION_SECONDS = TimeUnit.DAYS.toSeconds(1);
    private static final int MAX_SCANS = 32;
    private static final long MAX_FILE_BYTES = 16384;
    private static final int MAX_EXPIRY_CHECKS = 1024;
    private static final Pattern REQUEST_ID = Pattern.compile("[a-f0-9-]{36}");
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
    private static final Gson GSON = new GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, Object>>() { }.getType();

    private ScannerDeliveryMetadata() {
    }

    /**
     * Checks whether a file or folder name is the references folder, in any letter case.
     *
     * @param name File or folder name.
     * @return True if the store API must not serve, list or create it.
     */
    public static boolean isReserved(String name) {
        return DIRECTORY.equalsIgnoreCase(name);
    }

    /**
     * Gets a digest that hashes what is written through it.
     *
     * @return SHA-256 digest.
     */
    public static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Saves the references a recipient may reuse for its stored copy of a message.
     * <p>Only completed scans whose recipients include this one are saved. Nothing is saved when there are none.
     *
     * @param mailbox       Recipient's mailbox folder.
     * @param message       Stored copy.
     * @param messageSha256 Hash of the stored copy.
     * @param recipient     Recipient address.
     * @param scanResults   Scan results of the envelope.
     * @throws IOException If the references cannot be written.
     */
    public static void write(Path mailbox, Path message, String messageSha256, String recipient,
                             List<Map<String, Object>> scanResults) throws IOException {
        List<Map<String, Object>> scans = new ArrayList<>();
        for (Map<String, Object> result : scanResults) {
            if (scans.size() == MAX_SCANS) {
                break;
            }
            if ("completed".equals(result.get("state"))
                    && result.get("scanner") instanceof String scanner
                    && result.get("request_id") instanceof String requestId && REQUEST_ID.matcher(requestId).matches()
                    && result.get("message_sha256") instanceof String scanned && SHA256.matcher(scanned).matches()
                    && result.get("recipients") instanceof List<?> recipients
                    && recipients.stream().anyMatch(value -> recipient.equalsIgnoreCase(String.valueOf(value)))) {
                Map<String, Object> scan = new LinkedHashMap<>();
                scan.put("scanner", scanner);
                scan.put("request_id", requestId);
                scan.put("message_sha256", scanned);
                scans.add(scan);
            }
        }
        if (scans.isEmpty()) {
            return;
        }

        Path target = path(mailbox, message);
        Path shard = target.getParent();
        if (Files.isSymbolicLink(mailbox.resolve(DIRECTORY)) || Files.isSymbolicLink(shard)) {
            throw new IOException("Scanner metadata folder is a link");
        }
        Files.createDirectories(shard);
        expire(shard);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("message_sha256", messageSha256);
        metadata.put("recorded_at", Instant.now().getEpochSecond());
        metadata.put("scans", scans);
        Path temporary = Files.createTempFile(shard, "pending-", ".tmp");
        try {
            Files.writeString(temporary, GSON.toJson(metadata), StandardCharsets.UTF_8);
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Reads the references of a stored copy, as served.
     *
     * @param mailbox Owner's mailbox folder.
     * @param message Stored copy.
     * @param served  Bytes of the stored copy the store API serves.
     * @return References, or an empty map when there are none, they expired, the copy changed since delivery or the
     * file is corrupt.
     * @throws IOException If the references cannot be read.
     */
    public static Map<String, Object> read(Path mailbox, Path message, byte[] served) throws IOException {
        Path target = path(mailbox, message);
        if (Files.isSymbolicLink(mailbox.resolve(DIRECTORY)) || Files.isSymbolicLink(target.getParent())
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) > MAX_FILE_BYTES) {
            return Map.of();
        }
        Map<String, Object> metadata;
        try {
            metadata = GSON.fromJson(Files.readString(target, StandardCharsets.UTF_8), MAP_TYPE);
        } catch (RuntimeException e) {
            log.warn("Ignoring corrupt scanner references {} ({})", target, e.getClass().getSimpleName());
            return Map.of();
        }
        String servedSha256 = HexFormat.of().formatHex(sha256().digest(served));
        if (metadata == null || !(metadata.get("recorded_at") instanceof Number recorded)
                || recorded.longValue() + RETENTION_SECONDS < Instant.now().getEpochSecond()
                || !servedSha256.equals(metadata.get("message_sha256"))) {
            return Map.of();
        }
        return metadata;
    }

    /**
     * Removes expired references from a shard, a bounded number at a time.
     *
     * @param shard Shard folder.
     * @throws IOException If the folder cannot be read.
     */
    private static void expire(Path shard) throws IOException {
        long cutoff = TimeUnit.SECONDS.toMillis(Instant.now().getEpochSecond() - RETENTION_SECONDS);
        int checked = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(shard, "*.json")) {
            for (Path entry : entries) {
                if (++checked > MAX_EXPIRY_CHECKS) {
                    break;
                }
                if (Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis() < cutoff) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    /**
     * Gets the references file of a stored copy.
     * <p>It is keyed by the copy's file name, which stays the same when the copy moves between folders.
     *
     * @param mailbox Mailbox folder.
     * @param message Stored copy.
     * @return File path.
     */
    private static Path path(Path mailbox, Path message) {
        String key = HexFormat.of().formatHex(sha256().digest(
                message.getFileName().toString().getBytes(StandardCharsets.UTF_8)));
        return mailbox.resolve(DIRECTORY).resolve(key.substring(0, 2)).resolve(key + ".json");
    }
}
