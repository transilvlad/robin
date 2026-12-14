package com.mimecast.robin.queue;

import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class QueueFilesTest {

    @TempDir
    Path tempDir;

    @BeforeAll
    static void before() throws Exception {
        Foundation.init("src/test/resources/cfg/");
    }

    @Test
    void persistEnvelopeFilesDoesNotRetargetEnvelopeWhenDiskSafetyFails() throws Exception {
        Object originalPath = Config.getServer().getStorage().getMap().get("path");
        Object originalDiskSafety = Config.getServer().getQueue().getMap().get("diskSafety");
        Path storagePath = Files.createDirectory(tempDir.resolve("storage"));
        Path source = Files.writeString(tempDir.resolve("source.eml"), "Subject: test\r\n\r\nbody\r\n");
        Config.getServer().getStorage().getMap().put("path", storagePath.toString());
        Config.getServer().getQueue().getMap().put("diskSafety", Map.of(
                "enabled", true,
                "minUsableBytes", Long.MAX_VALUE
        ));

        try {
            MessageEnvelope envelope = new MessageEnvelope().setFile(source.toString());
            RelaySession relaySession = new RelaySession(new Session().addEnvelope(envelope));

            assertFalse(QueueFiles.persistEnvelopeFiles(relaySession));
            assertEquals(source.toString(), envelope.getFile());
            assertFalse(Files.exists(storagePath.resolve("queue")));
        } finally {
            restoreConfigValue(Config.getServer().getStorage().getMap(), "path", originalPath);
            restoreConfigValue(Config.getServer().getQueue().getMap(), "diskSafety", originalDiskSafety);
        }
    }

    @Test
    void eachQueueJobOwnsItsFileEvenWhenSourceAlreadyQueued() throws Exception {
        Object originalPath = Config.getServer().getStorage().getMap().get("path");
        Config.getServer().getStorage().getMap().put("path", tempDir.toString());
        try {
            Path original = Files.writeString(tempDir.resolve("source.eml"), "Subject: fanout\r\n\r\nbody\r\n");
            RelaySession first = new RelaySession(new Session().addEnvelope(
                    new MessageEnvelope().setFile(original.toString())));
            assertTrue(QueueFiles.persistEnvelopeFiles(first));
            RelaySession second = new RelaySession(new Session().addEnvelope(first.getSession().getEnvelopes().getFirst().clone()));
            assertTrue(QueueFiles.persistEnvelopeFiles(second));
            Path firstFile = Path.of(first.getSession().getEnvelopes().getFirst().getFile());
            Path secondFile = Path.of(second.getSession().getEnvelopes().getFirst().getFile());
            assertNotEquals(firstFile, secondFile);
            assertTrue(QueueFiles.persistEnvelopeFiles(first));
            assertEquals(firstFile.toString(), first.getSession().getEnvelopes().getFirst().getFile());
            Files.delete(firstFile);
            assertEquals(Files.readString(original), Files.readString(secondFile));
        } finally {
            restoreConfigValue(Config.getServer().getStorage().getMap(), "path", originalPath);
        }
    }

    @Test
    void enqueueDeletesTheFilesItPersistedWhenTheQueueCannotBeReached() throws Exception {
        long files = enqueueFailing(new QueueUnavailableException("Failed to enqueue item", null));
        assertEquals(0, files, "the file persisted for the item must be deleted");
    }

    @Test
    void enqueueKeepsTheFilesOfAnItemTheQueueMayStillHaveTaken() throws Exception {
        long files = enqueueFailing(new RuntimeException("Failed to enqueue item"));
        assertEquals(1, files, "the queue may deliver the item, which needs its file");
    }

    /**
     * Enqueues an item to a queue failing with the given exception.
     *
     * @return The number of files left in the queue folder.
     */
    private long enqueueFailing(RuntimeException failure) throws Exception {
        Object originalPath = Config.getServer().getStorage().getMap().get("path");
        Config.getServer().getStorage().getMap().put("path", tempDir.toString());
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<>() {
            @Override
            public synchronized QueueItem<RelaySession> enqueue(QueueItem<RelaySession> item) {
                throw failure;
            }
        });
        try {
            Path source = Files.writeString(tempDir.resolve("source.eml"), "Subject: down\r\n\r\nbody\r\n");
            RelaySession relaySession = new RelaySession(new Session().addEnvelope(
                    new MessageEnvelope().setFile(source.toString())));

            assertThrows(IOException.class, () -> QueueFiles.enqueue(relaySession));
            assertTrue(Files.exists(source), "the source file must be left in place");
            try (Stream<Path> files = Files.list(tempDir.resolve("queue"))) {
                return files.count();
            }
        } finally {
            PersistentQueue.getInstance().close();
            Factories.setQueueDatabase(null);
            restoreConfigValue(Config.getServer().getStorage().getMap(), "path", originalPath);
        }
    }

    @Test
    void deletePersistedFilesDeletesOnlyTheSessionsOwnQueueFiles() throws Exception {
        Object originalPath = Config.getServer().getStorage().getMap().get("path");
        Config.getServer().getStorage().getMap().put("path", tempDir.toString());
        try {
            Path source = Files.writeString(tempDir.resolve("source.eml"), "Subject: own\r\n\r\nbody\r\n");
            RelaySession first = new RelaySession(new Session().addEnvelope(
                    new MessageEnvelope().setFile(source.toString())));
            RelaySession second = new RelaySession(new Session().addEnvelope(
                    new MessageEnvelope().setFile(source.toString())));
            assertTrue(QueueFiles.persistEnvelopeFiles(first));
            assertTrue(QueueFiles.persistEnvelopeFiles(second));
            Path firstFile = Path.of(first.getSession().getEnvelopes().getFirst().getFile());
            Path secondFile = Path.of(second.getSession().getEnvelopes().getFirst().getFile());

            QueueFiles.deletePersistedFiles(first);
            // A session whose files were never persisted may still point at another item's queue file.
            QueueFiles.deletePersistedFiles(new RelaySession(new Session()
                    .addEnvelope(new MessageEnvelope().setFile(secondFile.toString()))
                    .addEnvelope(new MessageEnvelope().setFile(source.toString()))));

            assertFalse(Files.exists(firstFile));
            assertTrue(Files.exists(secondFile), "another session's queue file must be left in place");
            assertTrue(Files.exists(source), "a file outside the queue folder must be left in place");
        } finally {
            restoreConfigValue(Config.getServer().getStorage().getMap(), "path", originalPath);
        }
    }

    private static void restoreConfigValue(Map<String, Object> map, String key, Object value) {
        if (value == null) {
            map.remove(key);
        } else {
            map.put(key, value);
        }
    }
}
