package com.mimecast.robin.storage;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.config.server.ProxyRule;
import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.main.Foundation;
import com.mimecast.robin.queue.PersistentQueue;
import com.mimecast.robin.scanners.ClamAVMockServer;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.ProxyEmailDelivery;
import com.mimecast.robin.smtp.connection.ConnectionMock;
import com.mimecast.robin.smtp.connection.LogCapture;
import com.mimecast.robin.smtp.extension.server.ServerData;
import com.mimecast.robin.smtp.verb.Verb;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class ScannerProcessingTest {

    @Test
    void aScannerFailureIsLoggedWithItsCause() throws IOException {
        try (LogCapture capture = new LogCapture(ScannerFailurePolicy.class)) {
            assertTrue(ScannerFailurePolicy.apply(null, new MessageEnvelope(), "clamav", "continue",
                    new IOException("INSTREAM size limit exceeded")));

            assertTrue(capture.getLog().contains("INSTREAM size limit exceeded"), capture.getLog());
        }
    }
    @TempDir
    Path dir;

    private List<Callable<StorageProcessor>> originalProcessors;
    private Map<String, Object> originalConfig;
    private MockWebServer rspamd;
    private ClamAVMockServer clamav;
    private final AtomicInteger downstreamCalls = new AtomicInteger();
    private final AtomicInteger proxyCalls = new AtomicInteger();
    private final AtomicInteger externalCalls = new AtomicInteger();
    private final AtomicReference<byte[]> storedMessage = new AtomicReference<>();
    private final AtomicReference<Path> storedPath = new AtomicReference<>();

    @BeforeEach
    void setup() throws Exception {
        Foundation.init("src/test/resources/cfg/");
        originalConfig = new HashMap<>(Config.getServer().getMap());
        ServerConfig fixture = new ServerConfig("src/test/resources/cfg/server.json5");
        Config.getServer().getMap().put("storage", fixture.getStorage().getMap());
        Config.getServer().getMap().put("relay", fixture.getRelay().getMap());
        Config.getServer().getMap().put("clamav", fixture.getClamAV().getMap());
        Config.getServer().getMap().put("rspamd", fixture.getRspamd().getMap());
        originalProcessors = new ArrayList<>(Factories.getStorageProcessors());
        rspamd = new MockWebServer();
        rspamd.start();
        clamav = new ClamAVMockServer(0);
        assertTrue(clamav.start());
        Config.getServer().getClamAV().getMap().putAll(Map.of(
                "host", "localhost", "port", clamav.getPort(), "timeout", 1, "enabled", false));
        Config.getServer().getMap().put("chaosHeaders", false);
        Config.getServer().getMap().put("renameHeaderEnabled", false);
        Config.getServer().getMap().put("webhooks", Map.of("raw", Map.of("enabled", true)));
        Config.getServer().getStorage().getMap().put("path", dir.toString());
        Config.getServer().getRspamd().getMap().putAll(Map.of(
                "host", "localhost", "port", rspamd.getPort(), "timeout", 1,
                "enabled", false, "rejectThreshold", 15.0, "discardThreshold", 25.0));
        Factories.setStorageProcessors(List.of(SpamStorageProcessor::new, AVStorageProcessor::new,
                () -> (connection, parser) -> {
                    downstreamCalls.incrementAndGet();
                    return true;
                }));
        Factories.setWebhookCaller(() -> { throw new AssertionError("Discarded/rejected message reached RAW webhook"); });
    }

    @AfterEach
    void cleanup() throws Exception {
        rspamd.shutdown();
        clamav.stop();
        Factories.setStorageProcessors(originalProcessors);
        Factories.setWebhookCaller(null);
        Config.getServer().getMap().clear();
        Config.getServer().getMap().putAll(originalConfig);
    }

    @ParameterizedTest
    @CsvSource({"14.99,true,true,false", "15.0,true,false,false",
            "24.99,true,false,false", "25.0,true,true,true", "100.0,false,false,false"})
    void spamThresholdBoundaries(double score, boolean discardEnabled, boolean accepted, boolean discarded) throws Exception {
        Config.getServer().getMap().put("webhooks", Map.of());
        Config.getServer().getRspamd().getMap().putAll(Map.of("enabled", true, "discardEnabled", discardEnabled));
        rspamd.enqueue(new MockResponse().setBody("{\"score\":" + score + ",\"symbols\":{}}"));
        ConnectionMock connection = receipt(false, "ordinary message");
        try {
            boolean result = new ServerData().process(connection, new Verb("DATA"));
            assertEquals(accepted, result);
            assertEquals(discarded, connection.getSession().getEnvelopes().getLast().isBlackholed());
            assertEquals(accepted && !discarded ? 1 : 0, downstreamCalls.get());
            assertEquals(1, connection.getOutput().lines().filter(line -> line.startsWith("250") || line.startsWith("541")).count());
            if (discarded) assertDiscarded(connection);
        } finally {
            connection.getSession().close();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void scannerDiscardStopsDeliveryRelayWebhooksAndProxy(boolean antivirus, boolean binary) throws Exception {
        enableScanner(antivirus, true);
        Config.getServer().getStorage().getMap().put("messageBufferMaxBytes", 0);
        Config.getServer().getRelay().getMap().put("inboundEnabled", true);
        long queuedBefore = PersistentQueue.getInstance().size();
        ConnectionMock connection = receipt(binary, antivirus ? "SIMULATED_VIRUS" : "spam");
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        connection.getSession().getProxyConnections().put(new ProxyRule(Map.of("hosts", List.of("localhost"))), new ProxyEmailDelivery(connection.getSession(), envelope) {
            @Override
            public boolean isConnected() { return true; }
            @Override
            public boolean sendData() { proxyCalls.incrementAndGet(); return true; }
        });
        try {
            assertTrue(new ServerData().process(connection, verb(binary, antivirus ? "SIMULATED_VIRUS" : "spam")));
            assertDiscarded(connection);
            assertEquals(0, downstreamCalls.get());
            assertEquals(0, proxyCalls.get());
            assertEquals(queuedBefore, PersistentQueue.getInstance().size());
            assertEquals(1, connection.getOutput().lines().filter(line -> line.startsWith("250")).count());
        } finally {
            connection.getSession().close();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void scannerOutageReturnsOne451AndNoDelivery(boolean antivirus, boolean binary) throws Exception {
        enableScanner(antivirus, false);
        if (antivirus) {
            clamav.stop();
        } else {
            rspamd.shutdown();
        }
        ConnectionMock connection = receipt(binary, "ordinary message");
        try {
            assertFalse(new ServerData().process(connection, verb(binary, "ordinary message")));
            assertEquals(0, downstreamCalls.get());
            assertEquals(1, connection.getOutput().lines().filter(line -> line.startsWith("451 ")).count());
            assertFalse(connection.getOutput().contains("250 "));
        } finally {
            connection.getSession().close();
        }
    }

    @ParameterizedTest
    @CsvSource({"true,ClamAVClient", "false,RspamdClient"})
    void chaosHeaderFailsTheScanAsAnOutageDoes(boolean antivirus, String target) throws Exception {
        Config.getServer().getMap().put("chaosHeaders", true);
        if (antivirus) {
            Config.getServer().getClamAV().getMap().put("enabled", true);
        } else {
            Config.getServer().getRspamd().getMap().put("enabled", true);
        }
        ConnectionMock connection = new ConnectionMock(new StringBuilder(
                "X-Robin-Chaos: " + target + "\r\n" + content("ordinary message") + ".\r\n"));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope().setMail("sender@example.test").addRcpt("tony@example.com"));
        try {
            assertFalse(new ServerData().process(connection, new Verb("DATA")));
            assertEquals(0, downstreamCalls.get());
            assertEquals(0, rspamd.getRequestCount(), "the scan fails before Rspamd is called");
            assertEquals(1, connection.getOutput().lines()
                    .filter(line -> line.startsWith("451 4.7.1 Message temporarily deferred because a scanner failed")).count());
            assertEquals("failed", connection.getSession().getEnvelopes().getLast().getScanResults().getFirst().get("state"));
        } finally {
            connection.getSession().close();
        }
    }

    @Test
    void invalidRspamdResponseReturns451RatherThanAccepting() throws Exception {
        Config.getServer().getRspamd().getMap().put("enabled", true);
        rspamd.enqueue(new MockResponse().setBody("{}"));
        ConnectionMock connection = receipt(false, "ordinary message");
        try {
            assertFalse(new ServerData().process(connection, new Verb("DATA")));
            assertEquals(0, downstreamCalls.get());
            assertEquals(1, connection.getOutput().lines().filter(line -> line.startsWith("451 ")).count());
        } finally {
            connection.getSession().close();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,reject,550", "true,reject,550", "false,defer,451", "true,defer,451"})
    void externalRefusalSendsOneReply(boolean binary, String action, String code) throws Exception {
        enableCleanScanners();
        installExternalPipeline((stage, request) -> response(request, "suspicious", action));
        Config.getServer().getRelay().getMap().put("inboundEnabled", true);
        long queuedBefore = PersistentQueue.getInstance().size();
        ConnectionMock connection = receipt(binary, "ordinary message");
        try {
            assertFalse(new ServerData().process(connection, verb(binary, "ordinary message")));
            assertEquals(1, externalCalls.get());
            assertEquals(0, downstreamCalls.get());
            assertEquals(queuedBefore, PersistentQueue.getInstance().size());
            assertEquals(1, connection.getOutput().lines().filter(line -> line.startsWith(code + " ")).count());
            assertFalse(connection.getOutput().contains("250 "));
            assertFalse(connection.getSession().getEnvelopes().getLast().isBlackholed());
        } finally {
            connection.getSession().close();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void externalScansReceivedBytes(boolean binary, boolean fileBacked)
            throws Exception {
        Config.getServer().getMap().put("webhooks", Map.of());
        Config.getServer().getStorage().getMap().put("messageBufferMaxBytes", fileBacked ? 0 : 1048576);
        Config.getServer().getRspamd().getMap().put("enabled", true);
        Config.getServer().getClamAV().getMap().putAll(Map.of("enabled", true, "scanAttachments", false));
        rspamd.enqueue(new MockResponse().setBody(
                "{\"score\":0,\"symbols\":{},\"action\":\"rewrite subject\",\"subject\":\"Rspamd rewrite\"}"));
        ConnectionMock connection = receipt(binary, "ordinary message");
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        AtomicReference<JsonObject> externalRequest = new AtomicReference<>();
        AtomicReference<Path> rspamdPath = new AtomicReference<>();
        installExternalPipeline((stage, request) -> {
            assertEquals(List.of("rspamd", "clamav"), envelope.getScanResults().stream()
                    .map(result -> result.get("scanner")).toList());
            assertEquals(0, downstreamCalls.get());
            externalRequest.set(request.deepCopy());
            rspamdPath.set(Path.of(envelope.getFile()));
            assertTrue(new String(envelope.readMessageBytes(), StandardCharsets.US_ASCII).contains("Subject: Rspamd rewrite\r\n"));
            var result = response(request, "suspicious", "tag");
            result.getAsJsonObject("result").add("headers", new Gson().toJsonTree(
                    List.of(Map.of("name", "X-Scanner-Result", "value", "suspicious"))));
            return result;
        });
        try {
            assertTrue(new ServerData().process(connection, verb(binary, "ordinary message")));
            assertEquals(1, externalCalls.get());
            assertTrue(downstreamCalls.get() > 0);
            assertTrue(connection.getOutput().contains("250 "));
            var rspamdRequest = rspamd.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(rspamdRequest);
            assertArrayEquals(rspamdRequest.getBody().readByteArray(), Base64.getDecoder().decode(
                    externalRequest.get().getAsJsonObject("message").get("mime_base64").getAsString()));
            String delivered = new String(storedMessage.get(), StandardCharsets.US_ASCII);
            assertTrue(delivered.contains("Subject: Rspamd rewrite\r\n"));
            assertTrue(delivered.contains("x-scanner-result: suspicious\r\n"));
        } finally {
            connection.getSession().close();
        }
        assertFalse(Files.exists(rspamdPath.get()));
        assertFalse(Files.exists(storedPath.get()));
        try (var files = Files.walk(dir)) {
            assertTrue(files.noneMatch(Files::isRegularFile));
        }
    }

    @ParameterizedTest
    @CsvSource({"rspamd,reject,false", "rspamd,discard,false", "clamav,reject,false", "clamav,discard,false",
            "rspamd,reject,true", "rspamd,discard,true", "clamav,reject,true", "clamav,discard,true"})
    void earlierRefusalSkipsExternal(String scanner, String action, boolean binary) throws Exception {
        Config.getServer().getStorage().getMap().put("messageBufferMaxBytes", 0);
        Config.getServer().getRspamd().getMap().putAll(Map.of("enabled", true, "discardEnabled", true));
        Config.getServer().getClamAV().getMap().putAll(Map.of("enabled", true, "scanAttachments", false, "onVirus", action));
        boolean antivirus = scanner.equals("clamav");
        String rspamdAction = antivirus ? "rewrite subject" : action;
        rspamd.enqueue(new MockResponse().setBody("{\"score\":0,\"symbols\":{},\"action\":\""
                + rspamdAction + "\",\"subject\":\"Rspamd rewrite\"}"));
        installExternalPipeline((stage, request) -> response(request, "no_finding", "none"));
        String body = antivirus ? "SIMULATED_VIRUS" : "ordinary message";
        ConnectionMock connection = receipt(binary, body);
        try {
            assertEquals(action.equals("discard"), new ServerData().process(connection, verb(binary, body)));
            assertEquals(0, externalCalls.get());
            assertEquals(0, downstreamCalls.get());
            assertEquals(action.equals("discard"), connection.getSession().getEnvelopes().getLast().isBlackholed());
        } finally {
            connection.getSession().close();
        }
        try (var files = Files.walk(dir)) {
            assertTrue(files.noneMatch(Files::isRegularFile));
        }
    }

    @ParameterizedTest
    @CsvSource({"rspamd", "clamav"})
    void earlierOutageSkipsExternal(String scanner) throws Exception {
        enableCleanScanners();
        if (scanner.equals("rspamd")) {
            rspamd.shutdown();
        } else {
            clamav.stop();
        }
        installExternalPipeline((stage, request) -> response(request, "no_finding", "none"));
        ConnectionMock connection = receipt(false, "ordinary message");
        try {
            assertFalse(new ServerData().process(connection, new Verb("DATA")));
            assertEquals(0, externalCalls.get());
            assertEquals(0, downstreamCalls.get());
            assertEquals(1, connection.getOutput().lines().filter(line -> line.startsWith("451 ")).count());
        } finally {
            connection.getSession().close();
        }
    }

    @Test
    void tagKeepsRspamdSignature() throws Exception {
        Config.getServer().getRspamd().getMap().put("enabled", true);
        Config.getServer().getClamAV().getMap().putAll(Map.of("enabled", true, "scanAttachments", false));
        rspamd.enqueue(new MockResponse().setBody("{\"score\":0,\"symbols\":{},\"action\":\"no action\","
                + "\"dkim-signature\":\"v=1; d=example.org; h=from:x-scanner-result; b=synthetic\"}"));
        installExternalPipeline((stage, request) -> {
            var result = response(request, "suspicious", "tag");
            result.getAsJsonObject("result").add("headers", new Gson().toJsonTree(
                    List.of(Map.of("name", "X-Scanner-Result", "value", "suspicious"))));
            return result;
        });
        ConnectionMock connection = receipt(false, "ordinary message");
        try {
            assertFalse(new ServerData().process(connection, new Verb("DATA")));
            assertEquals(1, externalCalls.get());
            assertEquals(0, downstreamCalls.get());
            assertEquals(1, connection.getOutput().lines().filter(line -> line.startsWith("451 ")).count());
            String message = new String(connection.getSession().getEnvelopes().getLast().readMessageBytes(),
                    StandardCharsets.US_ASCII);
            assertTrue(message.contains("DKIM-Signature: v=1;"));
            assertFalse(message.contains("x-scanner-result:"));
        } finally {
            connection.getSession().close();
        }
    }

    private void enableCleanScanners() {
        Config.getServer().getRspamd().getMap().put("enabled", true);
        Config.getServer().getClamAV().getMap().putAll(Map.of("enabled", true, "scanAttachments", false));
        rspamd.enqueue(new MockResponse().setBody("{\"score\":0,\"symbols\":{},\"action\":\"no action\"}"));
    }

    private void installExternalPipeline(JsonScannerTransport transport) throws Exception {
        Config.getServer().getMap().put("scanners", Map.of("enabled", true, "stages", List.of(
                Map.of("id", "first", "url", "https://scanner.example", "token", "synthetic-token")),
                "policies", List.of(Map.of("id", "all", "recipientDomains", List.of("*"),
                        "allowedHeaders", List.of("X-Scanner-Result"), "stages", List.of(Map.of("stage", "first"))))));
        List<Callable<StorageProcessor>> processors = new ArrayList<>();
        for (Callable<StorageProcessor> factory : originalProcessors) {
            StorageProcessor processor = factory.call();
            if (processor instanceof ScannerStorageProcessor) {
                processors.add(() -> new ScannerStorageProcessor((stage, request) -> {
                    externalCalls.incrementAndGet();
                    return transport.scan(stage, request.toJson());
                }));
            } else if (processor instanceof SpamStorageProcessor || processor instanceof AVStorageProcessor) {
                processors.add(factory);
            } else {
                processors.add(() -> (connection, parser) -> {
                    assertEquals(1, externalCalls.get());
                    if (storedMessage.get() == null) {
                        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
                        storedMessage.set(envelope.readMessageBytes());
                        if (envelope.getFile() != null) storedPath.set(Path.of(envelope.getFile()));
                    }
                    downstreamCalls.incrementAndGet();
                    return true;
                });
            }
        }
        Factories.setStorageProcessors(processors);
    }

    private JsonObject response(JsonObject request, String verdict, String action) {
        return new Gson().toJsonTree(Map.of(
                "request_id", request.get("request_id").getAsString(), "state", "completed",
                "expires_at", Instant.now().getEpochSecond() + 7200,
                "result", Map.of("verdict", verdict, "recommendation", action))).getAsJsonObject();
    }

    private void enableScanner(boolean antivirus, boolean discard) {
        if (antivirus) {
            Config.getServer().getClamAV().getMap().putAll(Map.of("enabled", true, "onVirus", discard ? "discard" : "reject"));
        } else {
            Config.getServer().getRspamd().getMap().putAll(Map.of("enabled", true, "discardEnabled", discard));
            rspamd.enqueue(new MockResponse().setBody("{\"score\":30,\"symbols\":{}}"));
        }
    }

    private String content(String body) {
        return "From: sender@example.test\r\nTo: tony@example.com\r\nSubject: scanner safety\r\n\r\n" + body + "\r\n";
    }

    private ConnectionMock receipt(boolean binary, String body) {
        ConnectionMock connection = new ConnectionMock(new StringBuilder(content(body) + (binary ? "" : ".\r\n")));
        connection.setSocket(new Socket());
        connection.getSession().addEnvelope(new MessageEnvelope().setMail("sender@example.test").addRcpt("tony@example.com"));
        return connection;
    }

    private Verb verb(boolean binary, String body) {
        return new Verb(binary ? "BDAT " + content(body).length() + " LAST" : "DATA");
    }

    private void assertDiscarded(ConnectionMock connection) throws Exception {
        MessageEnvelope envelope = connection.getSession().getEnvelopes().getLast();
        assertTrue(envelope.isBlackholed());
        assertNull(envelope.getFile());
        assertNull(envelope.getMessageSource());
        assertFalse(envelope.getScanResults().isEmpty());
        try (var files = Files.walk(dir)) {
            assertTrue(files.noneMatch(Files::isRegularFile));
        }
    }
}
