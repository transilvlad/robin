package com.mimecast.robin.queue;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.MessageEnvelope;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Queue file utilities.
 * <p>
 * Ensures that any files referenced by envelopes in a RelaySession are copied to a
 * persistent "queue" subfolder under the configured storage path. This prevents
 * them from being cleaned up on restart.
 */
public final class QueueFiles {
    private static final Logger log = LogManager.getLogger(QueueFiles.class);

    // A queue item UID, safe to name its files by.
    private static final Pattern ITEM_UID = Pattern.compile("[0-9A-Za-z][0-9A-Za-z-]*");

    private QueueFiles() {}

    /**
     * Move any envelope files into the storage/queue folder and update their paths.
     * This is idempotent: if a file is already inside the queue folder, it is skipped.
     *
     * @param relaySession RelaySession containing a Session with envelopes.
     */
    public static boolean persistEnvelopeFiles(RelaySession relaySession) {
        if (relaySession == null || relaySession.getSession() == null) return true;
        List<MessageEnvelope> envelopes = relaySession.getSession().getEnvelopes();
        if (envelopes == null || envelopes.isEmpty()) return true;

        String storagePath = Config.getServer().getStorage().getStringProperty("path", "/tmp/store");
        Path queueDir = Paths.get(storagePath, "queue");
        try {
            QueueDiskSpaceGuard.requireWritableStorageAndQueueSpace();
            Files.createDirectories(queueDir);
        } catch (IOException e) {
            log.error("Unable to create queue folder at {}: {}", queueDir, e.getMessage());
            return false;
        }

        boolean success = true;
        for (int i = 0; i < envelopes.size(); i++) {
            MessageEnvelope env = envelopes.get(i);
            if (env == null) {
                continue;
            }
            String filePath = env.getFile();

            try {
                String fileName = "qeml-" + relaySession.getUID() + "-" + i + ".eml";
                Path target = queueDir.resolve(fileName);
                if (StringUtils.isNotBlank(filePath)
                        && Path.of(filePath).toAbsolutePath().normalize().equals(target.toAbsolutePath().normalize())
                        && Files.exists(target)) {
                    log.trace("Envelope file already in queue, skipping move: {}", filePath);
                    continue;
                }

                Path src = StringUtils.isNotBlank(filePath) ? Paths.get(filePath) : null;
                // Ensure unique target if file exists.
                if (Files.exists(target)) {
                    String unique = uniqueName(queueDir, fileName, relaySession.getSession().getUID(), i);
                    target = queueDir.resolve(unique);
                }

                if (src != null && Files.exists(src)) {
                    try {
                        // Hard link avoids copying the message data; the source path stays
                        // valid for any consumers still referencing it.
                        Files.createLink(target, src);
                    } catch (IOException | UnsupportedOperationException linkEx) {
                        Files.copy(src, target);
                    }
                } else {
                    env.materializeMessageFile(target);
                }

                env.setFile(target.toString());
                log.info("Copied envelope file to persistent queue: {} -> {}", src, target);
            } catch (Exception ex) {
                boolean sourceExists = StringUtils.isNotBlank(filePath) && new File(filePath).exists();
                log.error("Failed copying envelope file to queue: {} ({}): {}", filePath, sourceExists, ex.getMessage());
                success = false;
            }
        }
        return success;
    }

    /**
     * Persist a relay session's envelope files to the storage/queue folder and enqueue it.
     *
     * @param relaySession RelaySession to enqueue.
     * @throws IOException Unable to persist the files or to enqueue the item.
     * @see #enqueue(List)
     */
    public static void enqueue(RelaySession relaySession) throws IOException {
        enqueue(List.of(relaySession));
    }

    /**
     * Persist the envelope files of relay sessions to the storage/queue folder and enqueue them
     * in one write, so the queue takes all of them or none.
     * <p>If the files cannot be persisted or the queue could not be reached, the files persisted
     * for them are deleted again. A failure after the queue received them leaves the files in
     * place: the queue may still have applied the write, and their delivery needs them.
     *
     * @param relaySessions RelaySessions to enqueue.
     * @throws IOException Unable to persist the files or to enqueue the items.
     */
    public static void enqueue(List<RelaySession> relaySessions) throws IOException {
        for (RelaySession relaySession : relaySessions) {
            if (!persistEnvelopeFiles(relaySession)) {
                relaySessions.forEach(QueueFiles::deletePersistedFiles);
                throw new IOException("Unable to persist envelope files to the queue folder");
            }
        }
        try {
            PersistentQueue.getInstance().applyMutations(new QueueMutationBatch<>(List.of(), relaySessions));
        } catch (QueueUnavailableException e) {
            relaySessions.forEach(QueueFiles::deletePersistedFiles);
            throw new IOException("Unable to enqueue item: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            log.warn("Keeping queue files of items the queue may still have taken: items={}",
                    relaySessions.stream().map(RelaySession::getUID).toList());
            throw new IOException("Unable to enqueue item: " + e.getMessage(), e);
        }
    }

    /**
     * Delete the files in the storage/queue folder named for a queue item, as of one whose payload
     * cannot be read: {@code qeml-<uid>-<envelope>.eml}, with any suffix.
     *
     * @param uid Queue item UID.
     */
    public static void deleteItemFiles(String uid) {
        if (uid == null || !ITEM_UID.matcher(uid).matches()) return;
        Path queueDir = Paths.get(Config.getServer().getStorage().getStringProperty("path", "/tmp/store"), "queue");
        if (!Files.isDirectory(queueDir)) return;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(queueDir, "qeml-" + uid + "-*.eml")) {
            for (Path file : files) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    log.error("Failed deleting queue file {}: {}", file, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.error("Failed listing queue files of item {}: {}", uid, e.getMessage());
        }
    }

    /**
     * Delete the files persisted to the storage/queue folder for a relay session.
     * <p>Only the session's own queue files are deleted; envelope files elsewhere, such as the
     * received message, are left in place.
     *
     * @param relaySession RelaySession whose queue files to delete.
     */
    public static void deletePersistedFiles(RelaySession relaySession) {
        if (relaySession == null || relaySession.getSession() == null) return;
        List<MessageEnvelope> envelopes = relaySession.getSession().getEnvelopes();
        if (envelopes == null) return;

        String storagePath = Config.getServer().getStorage().getStringProperty("path", "/tmp/store");
        Path queueDir = Paths.get(storagePath, "queue").toAbsolutePath().normalize();
        String prefix = "qeml-" + relaySession.getUID() + "-";
        for (MessageEnvelope env : envelopes) {
            if (env == null || StringUtils.isBlank(env.getFile())) {
                continue;
            }
            Path file = Path.of(env.getFile()).toAbsolutePath().normalize();
            if (!queueDir.equals(file.getParent()) || !file.getFileName().toString().startsWith(prefix)) {
                continue;
            }
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                log.error("Failed deleting queue file {}: {}", file, e.getMessage());
            }
        }
    }

    /**
     * Generate a unique filename within the specified directory.
     *
     * @param dir       Target directory Path.
     * @param original  Original filename.
     * @param uid       Session UID for uniqueness.
     * @param index     Envelope index for uniqueness.
     * @return Unique filename as String.
     */
    private static String uniqueName(Path dir, String original, String uid, int index) {
        int dot = original.lastIndexOf('.');
        String base = (dot > 0) ? original.substring(0, dot) : original;
        String ext = (dot > 0) ? original.substring(dot) : "";

        // Try with session UID and envelope index to avoid collision.
        String candidate = base + "." + uid + "." + index + ext;
        if (!Files.exists(dir.resolve(candidate))) return candidate;

        int i = 1;
        while (Files.exists(dir.resolve(base + "." + uid + "." + index + "-" + i + ext))) {
            i++;
        }
        return base + "." + uid + "." + index + "-" + i + ext;
    }
}
