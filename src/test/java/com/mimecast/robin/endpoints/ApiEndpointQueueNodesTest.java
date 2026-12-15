package com.mimecast.robin.endpoints;

import com.google.gson.Gson;
import com.mimecast.robin.config.server.EndpointConfig;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.queue.NodeOwnedQueueDatabase;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.queue.RelaySession;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Queue endpoints on a node sharing a queue table whose rows record the node that owns them.
 * <p>These tests replace the singleton queue, so they must run serially.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
@Isolated
class ApiEndpointQueueNodesTest {

    private static final int TEST_PORT = 8098;
    private static final String BASE_URL = "http://localhost:" + TEST_PORT;
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final Gson gson = new Gson();
    private NodeOwnedQueueDatabase database;

    @TempDir
    Path directory;

    @BeforeAll
    void setUp() throws Exception {
        Foundation.init("src/test/resources/cfg/");

        Map<String, Object> configMap = new HashMap<>();
        configMap.put("port", TEST_PORT);
        configMap.put("authType", "none");
        new ApiEndpoint().start(new EndpointConfig(configMap));
        Thread.sleep(200);
    }

    @BeforeEach
    void useNodeOwnedQueue() {
        PersistentQueue.getInstance().close();
        database = new NodeOwnedQueueDatabase("node-a");
        Factories.setQueueDatabase(() -> database);
    }

    @AfterEach
    void restoreQueue() {
        PersistentQueue.getInstance().close();
        Factories.setQueueDatabase(null);
    }

    @Test
    void infoAndListReportOwners() throws Exception {
        String theirs = enqueue("theirs", "node-b", null);

        HttpResponse<String> info = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/info")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, info.statusCode());
        assertEquals("node-a", json(info.body()).get("nodeId"));
        assertNotNull(database.getQueueId());
        assertEquals(database.getQueueId(), json(info.body()).get("queueId"));

        HttpResponse<String> list = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/client/queue/list?node=node-b"))
                .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) json(list.body()).get("items");
        assertEquals(1, items.size());
        assertEquals(theirs, items.getFirst().get("uid"));
        assertEquals("node-b", items.getFirst().get("ownerNode"));
    }

    @Test
    void aBounceListsAnotherNodesItemsUnderTheirOwner() throws Exception {
        String ours = enqueue("ours", "node-a", null);
        String theirs = enqueue("theirs", "node-b", null);

        HttpResponse<String> response = post("/client/queue/bounce",
                gson.toJson(Map.of("uids", List.of(ours, theirs))));

        assertEquals(200, response.statusCode());
        Map<String, Object> result = json(response.body());
        assertEquals(1.0, result.get("bouncedCount"));
        assertEquals(Map.of(theirs, "node-b"), result.get("otherNode"));
        assertEquals(List.of(), result.get("notReady"));
    }

    @Test
    void adoptionTakesTheRowsWhoseFilesAreHere() throws Exception {
        String present = enqueue("present", "node-b", Files.writeString(directory.resolve("present.eml"), "body"));
        String missing = enqueue("missing", "node-b", directory.resolve("missing.eml"));

        Map<String, Object> dryRun = json(post("/client/queue/adopt", "{\"fromNode\":\"node-b\",\"dryRun\":true}").body());
        assertEquals("node-a", dryRun.get("nodeId"));
        assertEquals("node-b", dryRun.get("fromNode"));
        assertEquals(false, dryRun.get("unowned"));
        assertEquals(true, dryRun.get("dryRun"));
        assertEquals(List.of(present), dryRun.get("adopted"));
        assertEquals(List.of(missing), dryRun.get("missingFiles"));
        assertEquals("node-b", database.getOwner(present), "A dry run changes nothing");

        Map<String, Object> adopted = json(post("/client/queue/adopt", "{\"fromNode\":\"node-b\"}").body());
        assertEquals(1.0, adopted.get("adoptedCount"));
        assertEquals("node-a", database.getOwner(present));
        assertEquals("node-b", database.getOwner(missing));
    }

    @Test
    void adoptionTakesRowsNoNodeOwnsWhenAsked() throws Exception {
        String legacy = enqueue("legacy", null, Files.writeString(directory.resolve("legacy.eml"), "body"));
        String theirs = enqueue("theirs", "node-b", Files.writeString(directory.resolve("theirs.eml"), "body"));

        Map<String, Object> result = json(post("/client/queue/adopt", "{\"unowned\":true}").body());

        assertNull(result.get("fromNode"));
        assertEquals(true, result.get("unowned"));
        assertEquals(List.of(legacy), result.get("adopted"));
        assertEquals("node-a", database.getOwner(legacy));
        assertEquals("node-b", database.getOwner(theirs));
    }

    @Test
    void adoptionRefusesUnclearRequests() throws Exception {
        String theirs = enqueue("theirs", "node-b", Files.writeString(directory.resolve("theirs.eml"), "body"));

        assertEquals(400, post("/client/queue/adopt", "").statusCode());
        assertEquals(400, post("/client/queue/adopt", "{}").statusCode());
        assertEquals(400, post("/client/queue/adopt", "{\"fromNode\":\"node-b\",\"unowned\":true}").statusCode());
        assertEquals(400, post("/client/queue/adopt", "{\"fromNode\":\"node-b\",\"dryRun\":\"true\"}").statusCode());
        assertEquals(400, post("/client/queue/adopt", "{\"fromNode\":\"node-a\"}").statusCode());
        assertEquals("node-b", database.getOwner(theirs), "No refused request takes a row");
    }

    private String enqueue(String sessionUid, String owner, Path file) {
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("");
        envelope.setRcpts(new ArrayList<>(List.of("one@example.net")));
        if (file != null) {
            envelope.setFile(file.toString());
        }
        Session session = new Session().setUID(sessionUid);
        session.addEnvelope(envelope);
        RelaySession relay = new RelaySession(session).setProtocol("mx");
        PersistentQueue.getInstance().enqueue(relay);
        database.setOwner(relay.getUID(), owner);
        return relay.getUID();
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(String body) {
        return gson.fromJson(body, Map.class);
    }
}
