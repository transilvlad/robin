package com.mimecast.robin.endpoints;

import com.google.gson.Gson;
import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.queue.InMemoryQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.QueueFiles;
import com.mimecast.robin.queue.QueueItem;
import com.mimecast.robin.queue.QueueItemState;
import com.mimecast.robin.queue.QueueListFilter;
import com.mimecast.robin.queue.QueuePage;
import com.mimecast.robin.queue.QueuePayloadException;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.naming.ConfigurationException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for queue control API endpoints.
 * <p>These tests use the singleton queue instance, so they must run serially.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
@Isolated
class ApiEndpointQueueControlsTest {

    private static final int TEST_PORT = 8095;
    private static final String BASE_URL = "http://localhost:" + TEST_PORT;
    private HttpClient httpClient;
    private Gson gson;

    @BeforeAll
    void setUp() throws IOException, ConfigurationException {
        Foundation.init("src/test/resources/cfg/");

        ApiEndpoint apiEndpoint = new ApiEndpoint();

        Map<String, Object> configMap = new HashMap<>();
        configMap.put("port", TEST_PORT);
        configMap.put("authType", "none");

        apiEndpoint.start(new EndpointConfig(configMap));

        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        httpClient = HttpClient.newHttpClient();
        gson = new Gson();
    }

    @BeforeEach
    void clearQueue() {
        try {
            PersistentQueue.getInstance().clear();
        } catch (Exception ignored) {
        }
    }

    @Test
    void testQueueDeleteSingleItem() throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        RelaySession rs1 = new RelaySession(new Session().setUID("test-1"));
        RelaySession rs2 = new RelaySession(new Session().setUID("test-2"));
        RelaySession rs3 = new RelaySession(new Session().setUID("test-3"));
        queue.enqueue(rs1);
        queue.enqueue(rs2);
        queue.enqueue(rs3);

        assertEquals(3, queue.size());

        Map<String, Object> payload = new HashMap<>();
        payload.put("uid", rs2.getUID());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> result = gson.fromJson(response.body(), Map.class);
        assertEquals("OK", result.get("status"));
        assertEquals(1.0, result.get("deletedCount"));
        assertEquals(2.0, result.get("queueSize"));

        assertEquals(2, queue.size());
        assertEquals(Set.of("test-1", "test-3"), activeSessionUids(queue));
    }

    @Test
    void testQueueDeleteMultipleItems() throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        RelaySession rs1 = new RelaySession(new Session().setUID("test-1"));
        RelaySession rs2 = new RelaySession(new Session().setUID("test-2"));
        RelaySession rs3 = new RelaySession(new Session().setUID("test-3"));
        RelaySession rs4 = new RelaySession(new Session().setUID("test-4"));
        RelaySession rs5 = new RelaySession(new Session().setUID("test-5"));
        queue.enqueue(rs1);
        queue.enqueue(rs2);
        queue.enqueue(rs3);
        queue.enqueue(rs4);
        queue.enqueue(rs5);

        assertEquals(5, queue.size());

        Map<String, Object> payload = new HashMap<>();
        payload.put("uids", java.util.Arrays.asList(rs2.getUID(), rs4.getUID()));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> result = gson.fromJson(response.body(), Map.class);
        assertEquals("OK", result.get("status"));
        assertEquals(2.0, result.get("deletedCount"));
        assertEquals(3.0, result.get("queueSize"));

        assertEquals(3, queue.size());
        assertEquals(Set.of("test-1", "test-3", "test-5"), activeSessionUids(queue));
    }

    @Test
    void testQueueDeleteRemovesTheQueueFilesOfDeletedItems(@TempDir Path dir) throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Object originalPath = storage.get("path");
        storage.put("path", dir.toString());
        try {
            Path received = Files.writeString(dir.resolve("received.eml"), "Subject: Queued\r\n\r\nBody.\r\n");
            RelaySession single = queueWithFile(queue, received);
            RelaySession first = queueWithFile(queue, received);
            RelaySession second = queueWithFile(queue, received);
            RelaySession kept = queueWithFile(queue, received);

            assertEquals(200, postDelete(Map.of("uid", single.getUID())).statusCode());
            assertEquals(200, postDelete(Map.of("uids", List.of(first.getUID(), second.getUID()))).statusCode());

            assertFalse(Files.exists(queueFile(single)), "Deleted by UID");
            assertFalse(Files.exists(queueFile(first)), "Deleted by UIDs");
            assertFalse(Files.exists(queueFile(second)), "Deleted by UIDs");
            assertTrue(Files.exists(queueFile(kept)), "Still queued");
            assertTrue(Files.exists(received), "Not a queue file");
            assertEquals(1, queue.size());
        } finally {
            storage.put("path", originalPath);
        }
    }

    @Test
    void testQueueDeleteLeavesItemsBeingDelivered(@TempDir Path dir) throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        Map<String, Object> storage = Config.getServer().getStorage().getMap();
        Object originalPath = storage.get("path");
        storage.put("path", dir.toString());
        try {
            Path received = Files.writeString(dir.resolve("received.eml"), "Subject: Queued\r\n\r\nBody.\r\n");
            long now = Instant.now().getEpochSecond();
            RelaySession delivering = queueWithFile(queue, received);
            assertEquals(1, queue.claimReady(1, now + 1, "worker", now + 300).size());
            RelaySession expired = queueWithFile(queue, received);
            assertEquals(1, queue.claimReady(1, now + 1, "worker", now - 1).size());
            RelaySession ready = queueWithFile(queue, received);

            HttpResponse<String> response = postDelete(Map.of("uids",
                    List.of(delivering.getUID(), expired.getUID(), ready.getUID(), "missing")));

            assertEquals(200, response.statusCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> result = gson.fromJson(response.body(), Map.class);
            assertEquals(2.0, result.get("deletedCount"));
            assertEquals(List.of(delivering.getUID()), result.get("notReady"));
            assertNotNull(queue.getByUID(delivering.getUID()), "A worker is delivering it");
            assertTrue(Files.exists(queueFile(delivering)), "Its delivery still needs its file");
            assertNull(queue.getByUID(expired.getUID()), "Its claim expired");
            assertFalse(Files.exists(queueFile(expired)));
            assertNull(queue.getByUID(ready.getUID()));
            assertFalse(Files.exists(queueFile(ready)));
        } finally {
            storage.put("path", originalPath);
        }
    }

    @Test
    void testQueueDeleteRemovesItemsWhosePayloadCannotBeRead() throws Exception {
        Set<String> unreadable = new HashSet<>();
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<RelaySession>() {
            @Override
            public synchronized QueueItem<RelaySession> getByUID(String uid) {
                if (unreadable.contains(uid)) {
                    throw new QueuePayloadException("Unsupported queue payload format: 9");
                }
                return super.getByUID(uid);
            }

            @Override
            public synchronized boolean deleteUnlessClaimed(String uid, long nowEpochSeconds) {
                // Checks the claim without reading the payload, as the shared tables do.
                QueueItem<RelaySession> item = super.getByUID(uid);
                if (item == null || item.getState() == QueueItemState.CLAIMED
                        && item.getClaimedUntilEpochSeconds() > nowEpochSeconds) {
                    return false;
                }
                return deleteByUID(uid);
            }
        });
        try {
            PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
            RelaySession corrupt = new RelaySession(new Session().setUID("corrupt"));
            RelaySession readable = new RelaySession(new Session().setUID("readable"));
            queue.enqueue(corrupt);
            queue.enqueue(readable);
            unreadable.add(corrupt.getUID());

            HttpResponse<String> response = postDelete(Map.of("uids", List.of(corrupt.getUID(), readable.getUID())));

            assertEquals(200, response.statusCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> result = gson.fromJson(response.body(), Map.class);
            assertEquals(2.0, result.get("deletedCount"), "Deleted without knowing its files");
            assertEquals(List.of(), result.get("notReady"));
            assertEquals(0, queue.size());
        } finally {
            PersistentQueue.getInstance().close();
            Factories.setQueueDatabase(null);
        }
    }

    @ParameterizedTest
    @CsvSource({"delete, deletedCount", "retry, retriedCount", "bounce, bouncedCount"})
    void testQueueActionsListItemsWhosePayloadCannotBeReadAndGoOn(String action, String count) throws Exception {
        Set<String> unreadable = new HashSet<>();
        PersistentQueue.getInstance().close();
        // Reads the payload to check or take a claim, as a queue file does.
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<RelaySession>() {
            @Override
            public synchronized QueueItem<RelaySession> getByUID(String uid) {
                if (unreadable.contains(uid)) {
                    throw new QueuePayloadException("Unsupported queue payload format: 9");
                }
                return super.getByUID(uid);
            }

            @Override
            public synchronized QueueItem<RelaySession> claimByUID(String uid, String consumerId, long claimUntil) {
                return getByUID(uid) == null ? null : super.claimByUID(uid, consumerId, claimUntil);
            }
        });
        try {
            PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
            RelaySession corrupt = new RelaySession(new Session().setUID("corrupt"));
            RelaySession readable = new RelaySession(new Session().setUID("readable"));
            queue.enqueue(corrupt);
            queue.enqueue(readable);
            unreadable.add(corrupt.getUID());

            HttpResponse<String> response = post(action, Map.of("uids", List.of(corrupt.getUID(), readable.getUID())));

            assertEquals(200, response.statusCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> result = gson.fromJson(response.body(), Map.class);
            assertEquals(List.of(corrupt.getUID()), result.get("unreadable"));
            assertEquals(1.0, result.get(count), "The items after it are not left out");
            assertEquals(List.of(), result.get("notReady"));
        } finally {
            PersistentQueue.getInstance().close();
            Factories.setQueueDatabase(null);
        }
    }

    @Test
    void testQueueListShowsItemsWhosePayloadCannotBeRead() throws Exception {
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(() -> new InMemoryQueueDatabase<RelaySession>() {
            @Override
            public synchronized QueuePage<RelaySession> list(int offset, int limit, QueueListFilter filter) {
                QueuePage<RelaySession> page = super.list(offset, limit, filter);
                return new QueuePage<>(page.total(), page.items().stream()
                        .map(item -> !item.getPayload().getSession().getUID().equals("corrupt") ? item
                                : QueueItem.<RelaySession>unreadable(item.getUid(), item.getCreatedAtEpochSeconds())
                                .setProtocol("ESMTP").setSessionUid("corrupt"))
                        .toList());
            }
        });
        try {
            PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
            RelaySession corrupt = new RelaySession(new Session().setUID("corrupt"));
            queue.enqueue(corrupt);
            queue.enqueue(new RelaySession(new Session().setUID("readable")));

            HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + "/client/queue/list"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            String html = response.body();
            assertTrue(html.contains("Total items: <strong>2</strong>"));
            assertTrue(html.contains("data-uid='" + corrupt.getUID() + "'"), "It can still be deleted");
            assertTrue(html.contains("Payload cannot be read"));
            assertTrue(html.contains(">readable<"), "The other rows are listed");
            assertTrue(html.contains(">corrupt<"), "Its row still shows its session");

            HttpResponse<String> json = httpClient.send(HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + "/client/queue/list"))
                    .header("Accept", "application/json")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());

            assertEquals(200, json.statusCode());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) gson.fromJson(json.body(), Map.class).get("items");
            assertEquals(Map.of("corrupt", true, "readable", false), rows.stream()
                    .collect(Collectors.toMap(row -> (String) row.get("sessionUid"), row -> row.get("unreadable"))));
        } finally {
            PersistentQueue.getInstance().close();
            Factories.setQueueDatabase(null);
        }
    }

    @Test
    void testQueueRetrySingleItem() throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        RelaySession relay = new RelaySession(new Session().setUID("retry-test"));
        queue.enqueue(relay);

        assertEquals(1, queue.size());
        assertEquals(0, relay.getRetryCount());

        Map<String, Object> payload = new HashMap<>();
        payload.put("uid", relay.getUID());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/retry"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> result = gson.fromJson(response.body(), Map.class);
        assertEquals("OK", result.get("status"));
        assertEquals(1.0, result.get("retriedCount"));
        assertEquals(1.0, result.get("queueSize"));

        assertEquals(1, queue.size());
        assertEquals(1, queue.getByUID(relay.getUID()).getRetryCount());
    }

    @Test
    void testQueueRetryTriesEachItemOnceAndSkipsBlankUids() throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        RelaySession relay = new RelaySession(new Session().setUID("retry-once"));
        queue.enqueue(relay);

        Map<String, Object> payload = new HashMap<>();
        payload.put("uids", Arrays.asList(relay.getUID(), "", relay.getUID(), null, "missing"));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/retry"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> result = gson.fromJson(response.body(), Map.class);
        assertEquals(1.0, result.get("retriedCount"), "As delete and bounce do, a UID named twice is tried once");
        assertEquals(List.of("missing"), result.get("notReady"), "Blank UIDs name no item");
        assertEquals(1, queue.getByUID(relay.getUID()).getRetryCount());
    }

    @Test
    void testQueueBounceSingleItem() throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        RelaySession bounce = new RelaySession(new Session().setUID("bounce-test"));
        RelaySession keep = new RelaySession(new Session().setUID("keep-test"));
        queue.enqueue(bounce);
        queue.enqueue(keep);

        assertEquals(2, queue.size());

        Map<String, Object> payload = new HashMap<>();
        payload.put("uid", bounce.getUID());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/bounce"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> result = gson.fromJson(response.body(), Map.class);
        assertEquals("OK", result.get("status"));
        assertEquals(1.0, result.get("bouncedCount"));
        assertEquals(1.0, result.get("queueSize"));

        assertEquals(1, queue.size());
        assertEquals(Set.of(keep.getSession().getUID()), activeSessionUids(queue));
        assertEquals(1, queue.stats().deadCount());
    }

    @Test
    void testQueueListWithPagination() throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        for (int i = 1; i <= 25; i++) {
            queue.enqueue(new RelaySession(new Session().setUID("item-" + i)));
        }

        assertEquals(25, queue.size());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/list?page=2&limit=10"))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("text/html"));

        String html = response.body();

        assertTrue(html.contains("Total items: <strong>25</strong>"));
        assertTrue(html.contains("Page <strong>2</strong>"));
        assertTrue(html.contains("Showing <strong>11</strong> to <strong>20</strong>"));
    }

    @Test
    void testQueueListPageLinksKeepTheListingsFilters() throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        for (int i = 1; i <= 5; i++) {
            queue.enqueue(new RelaySession(new Session().setUID("o'neil&co-" + i)));
        }

        String html = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/list?limit=2&state=ready,dead&search=o%27neil%26co&other=%27%3E"))
                .GET().build(), HttpResponse.BodyHandlers.ofString()).body();

        assertTrue(html.contains("Total items: <strong>5</strong>"), "The filters match the items");
        assertTrue(html.contains("<a href='?page=2&limit=2&state=ready%2Cdead&search=o%27neil%26co'>2</a>"), html);
        assertTrue(html.contains("<a href='?page=3&limit=2&state=ready%2Cdead&search=o%27neil%26co'>3</a>"), html);
        assertFalse(html.contains("other="), "Only the filters of a listing are kept");
    }

    @Test
    void testQueueDeleteWithInvalidPayload() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("Missing 'uid' or 'uids' parameter"));
    }

    @Test
    void testQueueDeleteNamingNoItemIsRefused() throws Exception {
        for (String body : List.of("{\"uid\":\"\"}", "{\"uids\":[]}", "{\"uid\":null}")) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + "/client/queue/delete"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(400, response.statusCode(), body);
            assertTrue(response.body().contains("Missing 'uid' or 'uids' parameter"), body);
        }
    }

    @Test
    void testQueueDeleteWithEmptyBody() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/delete"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(""))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("Empty request body"));
    }

    @Test
    void testQueueInfoDescribesTheNodesQueue() throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        queue.enqueue(new RelaySession(new Session().setUID("info-1")));
        queue.enqueue(new RelaySession(new Session().setUID("info-2")));

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/info")).GET().build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> info = gson.fromJson(response.body(), Map.class);
        assertTrue(info.containsKey("nodeId"), "A node without an ID reports null");
        assertNull(info.get("nodeId"));
        assertEquals("InMemory", info.get("backend"));
        assertEquals(300.0, info.get("claimTimeoutSeconds"));
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) info.get("counts");
        assertEquals(2.0, counts.get("ready"));
        assertEquals(2.0, counts.get("active"));
    }

    @Test
    void testQueueListReturnsJsonWhenAsked() throws Exception {
        PersistentQueue<RelaySession> queue = PersistentQueue.getInstance();
        queue.enqueue(new RelaySession(new Session().setUID("json-1")).setProtocol("esmtp"));
        queue.enqueue(new RelaySession(new Session().setUID("json-2")).setProtocol("lmtp"));

        @SuppressWarnings("unchecked")
        Map<String, Object> listing = gson.fromJson(listJson("?protocol=lmtp"), Map.class);
        assertEquals(1.0, listing.get("total"));
        assertEquals(1.0, listing.get("page"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) listing.get("items");
        assertEquals(1, items.size());
        Map<String, Object> item = items.getFirst();
        assertEquals("json-2", item.get("sessionUid"));
        assertEquals("READY", item.get("state"));
        assertEquals("lmtp", item.get("protocol"));
        assertTrue(item.containsKey("ownerNode"));
        assertNull(item.get("ownerNode"));
        assertNotNull(item.get("uid"));

        @SuppressWarnings("unchecked")
        Map<String, Object> owned = gson.fromJson(listJson("?node=node-a"), Map.class);
        assertEquals(0.0, owned.get("total"), "This queue has no rows owned by a node");
        @SuppressWarnings("unchecked")
        Map<String, Object> unowned = gson.fromJson(listJson("?unowned=true"), Map.class);
        assertEquals(2.0, unowned.get("total"));

        Set<String> paged = new HashSet<>();
        for (int page = 1; page <= 2; page++) {
            @SuppressWarnings("unchecked")
            Map<String, Object> onePage = gson.fromJson(listJson("?limit=1&page=" + page), Map.class);
            assertEquals(2.0, onePage.get("total"));
            assertEquals((double) page, onePage.get("page"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> pageItems = (List<Map<String, Object>>) onePage.get("items");
            assertEquals(1, pageItems.size());
            paged.add((String) pageItems.getFirst().get("sessionUid"));
        }
        assertEquals(Set.of("json-1", "json-2"), paged, "Each page holds a different item");

        @SuppressWarnings("unchecked")
        Map<String, Object> bySession = gson.fromJson(listJson("?search=SON-2"), Map.class);
        assertEquals(1.0, bySession.get("total"), "Part of a session UID, in any case");
        String uid = (String) items.getFirst().get("uid");
        @SuppressWarnings("unchecked")
        Map<String, Object> byUid = gson.fromJson(listJson("?search=" + uid.substring(4, 12).toUpperCase()), Map.class);
        assertEquals(1.0, byUid.get("total"), "Part of a queue UID, in any case");
        @SuppressWarnings("unchecked")
        Map<String, Object> none = gson.fromJson(listJson("?search=absent"), Map.class);
        assertEquals(0.0, none.get("total"));
    }

    @Test
    void testQueueAdoptNeedsANodeIdAndASourceNode() throws Exception {
        assertEquals(400, postAdopt("{}").statusCode());
        HttpResponse<String> response = postAdopt("{\"fromNode\":\"node-a\",\"dryRun\":true}");
        assertEquals(409, response.statusCode(), "A queue whose rows have no owners cannot adopt rows");
    }

    private RelaySession queueWithFile(PersistentQueue<RelaySession> queue, Path received) {
        RelaySession relaySession = new RelaySession(new Session().addEnvelope(
                new MessageEnvelope().setFile(received.toString())));
        assertTrue(QueueFiles.persistEnvelopeFiles(relaySession));
        assertTrue(Files.exists(queueFile(relaySession)));
        queue.enqueue(relaySession);
        return relaySession;
    }

    private static Path queueFile(RelaySession relaySession) {
        return Path.of(relaySession.getSession().getEnvelopes().getFirst().getFile());
    }

    @Test
    void aFailedRequestIsAnsweredWithoutTheExceptionDetail() throws Exception {
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/list?retryMin=secret-detail"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(500, response.statusCode());
        assertEquals("Internal Server Error", response.body());
    }

    @Test
    void aPageFarPastTheEndListsNothing() throws Exception {
        PersistentQueue.getInstance().enqueue(new RelaySession(new Session().setUID("far-page")));

        // Page 2^24 + 1 of 256 starts at 2^32, which wraps to 0 in int arithmetic.
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/list?page=16777217&limit=256"))
                .header("Accept", "application/json")
                .GET().build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(gson.fromJson(response.body(), Map.class).get("items").toString().equals("[]"), response.body());
    }

    private HttpResponse<String> postDelete(Map<String, Object> payload) throws Exception {
        return post("delete", payload);
    }

    private HttpResponse<String> post(String action, Map<String, Object> payload) throws Exception {
        return httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/" + action))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload))).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postAdopt(String body) throws Exception {
        return httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/adopt"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private String listJson(String query) throws Exception {
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/list" + query))
                .header("Accept", "application/json")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("application/json"));
        return response.body();
    }

    private Set<String> activeSessionUids(PersistentQueue<RelaySession> queue) {
        return queue.list(0, 100, com.mimecast.robin.queue.QueueListFilter.activeOnly()).items().stream()
                .map(item -> item.getPayload().getSession().getUID())
                .collect(Collectors.toSet());
    }
}
