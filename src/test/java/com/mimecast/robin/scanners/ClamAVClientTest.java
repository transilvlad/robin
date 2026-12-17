package com.mimecast.robin.scanners;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.capybara.clamav.commands.scan.result.ScanResult;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for ClamAVClient.
 * <p>
 * These tests use a mock ClamAV server implementation to avoid requiring a real ClamAV installation.
 * The mock server simulates ClamAV protocol responses for testing client functionality.
 */
class ClamAVClientTest {

    private static final String EICAR_TEST_SIGNATURE = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";
    private static final String CUSTOM_HOST = "localhost";

    private ClamAVMockServer mockServer;
    private ClamAVClient client;
    private File cleanFile;
    private File virusFile;
    private int serverPort;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        // Allocate an ephemeral free port.
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0)) {
            serverPort = ss.getLocalPort();
        }

        // Start the mock ClamAV server on the specified port.
        mockServer = new ClamAVMockServer(serverPort);
        assertTrue(mockServer.start(), "Mock ClamAV server should start successfully");

        // Brief pause to ensure accept loop started.
        Thread.sleep(100);

        // Initialize client with default settings, pointing to our mock server.
        client = new ClamAVClient(CUSTOM_HOST, serverPort);

        // Create a test clean file.
        cleanFile = File.createTempFile("clamav-test-clean-", ".txt");
        Files.writeString(cleanFile.toPath(), "This is a clean test file.");

        // Create a test virus file using simulated marker to avoid OS AV.
        virusFile = File.createTempFile("clamav-test-virus-", ".txt");
        Files.writeString(virusFile.toPath(), "SIMULATED_VIRUS test payload");
    }

    @AfterEach
    void tearDown() throws IOException {
        // Stop the mock server.
        if (mockServer != null) mockServer.stop();

        // Clean up test files.
        if (cleanFile != null) Files.deleteIfExists(cleanFile.toPath());
        if (virusFile != null) Files.deleteIfExists(virusFile.toPath());
    }

    @Test
    void testConstructorWithDefaultValues() {
        ClamAVClient defaultClient = new ClamAVClient();
        assertNotNull(defaultClient);
    }

    @Test
    void testConstructorWithCustomValues() {
        ClamAVClient customClient = new ClamAVClient(CUSTOM_HOST, serverPort);
        assertNotNull(customClient);
    }

    @Test
    void testPingWithServerAvailable() {
        boolean result = client.ping();
        assertTrue(result, "ClamAV server should be available");
    }

    @Test
    void testPingWithServerUnavailable() {
        // Create client with invalid host/port to ensure it's unavailable.
        ClamAVClient unavailableClient = new ClamAVClient("non-existent-host", 9999);
        boolean result = unavailableClient.ping();
        assertFalse(result, "ClamAV server should not be available with invalid host/port");
    }

    @Test
    void pingAndVersionResolveTheNameWhenCalledNotWhenTheClientIsCreated() {
        AtomicInteger lookups = new AtomicInteger();
        ClamAVClient named = new ClamAVClient("clamav-pool", serverPort, 5, host -> {
            lookups.incrementAndGet();
            return new InetAddress[]{InetAddress.getByName("127.0.0.1")};
        });
        assertEquals(0, lookups.get(), "Creating a client looks up nothing");

        assertTrue(named.ping());
        assertTrue(named.getVersion().isPresent());
        assertEquals(2, lookups.get());
    }

    @Test
    void testGetVersionWithServerAvailable() {
        Optional<String> version = client.getVersion();
        assertTrue(version.isPresent(), "Version should be available when server is running");
        assertFalse(version.get().isEmpty(), "Version should not be empty");
    }

    @Test
    void testGetVersionWithServerUnavailable() {
        // Create client with invalid host/port to ensure it's unavailable.
        ClamAVClient unavailableClient = new ClamAVClient("non-existent-host", 9999);
        Optional<String> version = unavailableClient.getVersion();
        assertFalse(version.isPresent(), "Version should not be available with invalid host/port");
    }

    @Test
    void testScanCleanFile() throws IOException {
        ScanResult result = client.scanFile(cleanFile);
        assertInstanceOf(ScanResult.OK.class, result, "Clean file should return OK result");
    }

    @Test
    void testScanVirusFile() throws IOException {
        ScanResult result = client.scanFile(virusFile);
        assertInstanceOf(ScanResult.VirusFound.class, result, "Virus file should return VirusFound result");
    }

    @Test
    void testScanCleanBytes() {
        String cleanContent = "This is clean content";
        ScanResult result = client.scanBytes(cleanContent.getBytes(StandardCharsets.UTF_8));
        assertInstanceOf(ScanResult.OK.class, result, "Clean stream should return OK result");
    }

    @Test
    void testScanVirusBytes() {
        ScanResult result = client.scanBytes(EICAR_TEST_SIGNATURE.getBytes(StandardCharsets.UTF_8));
        assertInstanceOf(ScanResult.VirusFound.class, result, "Virus stream should return VirusFound result");
    }

    @Test
    void testScanCleanStream() {
        String cleanContent = "This is clean content";
        InputStream inputStream = new ByteArrayInputStream(cleanContent.getBytes(StandardCharsets.UTF_8));
        ScanResult result = client.scanStream(inputStream);
        assertInstanceOf(ScanResult.OK.class, result, "Clean stream should return OK result");
    }

    @Test
    void testScanVirusStream() {
        InputStream inputStream = new ByteArrayInputStream(EICAR_TEST_SIGNATURE.getBytes(StandardCharsets.UTF_8));
        ScanResult result = client.scanStream(inputStream);
        assertInstanceOf(ScanResult.VirusFound.class, result, "Virus stream should return VirusFound result");
    }

    @Test
    void testIsInfectedWithCleanFile() throws IOException {
        boolean isInfected = client.isInfected(cleanFile);
        assertFalse(isInfected, "Clean file should not be reported as infected");
    }

    @Test
    void testIsInfectedWithVirusFile() throws IOException {
        boolean isInfected = client.isInfected(virusFile);
        assertTrue(isInfected, "Virus file should be reported as infected");
    }

    @Test
    void testGetVirusesAfterCleanScan() throws IOException {
        client.isInfected(cleanFile);
        Map<String, Collection<String>> viruses = client.getViruses();
        assertNull(viruses, "No viruses should be reported for clean file");
    }

    @Test
    void testGetVirusesAfterVirusScan() throws IOException {
        client.isInfected(virusFile);
        Map<String, Collection<String>> viruses = client.getViruses();
        assertNotNull(viruses, "Viruses should be reported for virus file");
        assertFalse(viruses.isEmpty(), "Virus map should not be empty");
    }

    @Test
    void cleanScanClearsPreviousViruses() throws IOException {
        assertTrue(client.isInfected(virusFile));
        assertFalse(client.isInfected(cleanFile));
        assertNull(client.getViruses());
    }

    @Test
    void unavailableScannerFailsRatherThanReportingClean() {
        mockServer.stop();
        assertThrows(UncheckedIOException.class, () -> client.isInfected(new byte[]{1}));
    }

    @Test
    void failedScanClearsPreviousViruses() throws IOException {
        assertTrue(client.isInfected(virusFile));
        mockServer.setScanResponse("stream: scan failed ERROR\0");
        assertThrows(UncheckedIOException.class, () -> client.isInfected(new byte[]{1}));
        assertNull(client.getViruses());
    }

    @Test
    void stalledResponseHasABoundedDeadline() throws Exception {
        try (var server = new java.net.ServerSocket(0);
             var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var waiting = new java.util.concurrent.CountDownLatch(1);
            var accepted = worker.submit(() -> {
                try (var socket = server.accept()) {
                    var input = new java.io.DataInputStream(socket.getInputStream());
                    while (input.readByte() != 0) { }
                    int count;
                    while ((count = input.readInt()) != 0) {
                        input.readNBytes(count);
                    }
                    waiting.await();
                }
                return null;
            });
            try {
                ClamAVClient bounded = new ClamAVClient("localhost", server.getLocalPort(), 1);
                assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () ->
                        assertThrows(UncheckedIOException.class, () -> bounded.scanBytes(new byte[]{1})));
            } finally {
                waiting.countDown();
                accepted.get(3, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void scannerErrorsAndTruncatedResponsesFailExplicitly() {
        for (String response : new String[]{"stream: size limit exceeded ERROR\0",
                "unknown\0", "stream: OK", "\0", "stream:  FOUND\0"}) {
            mockServer.setScanResponse(response);
            assertThrows(UncheckedIOException.class, () -> client.isInfected(new byte[]{1}));
            assertNull(client.getViruses());
        }
    }

    @Test
    void scanResponseCrossesBufferBoundaryAndRemainsSizeLimited() {
        String virus = "v".repeat(9000);
        mockServer.setScanResponse("stream: " + virus + " FOUND\0");
        assertTrue(client.isInfected(new byte[]{1}));
        assertEquals(List.of(virus), client.getViruses().get("stream"));

        mockServer.setScanResponse("x".repeat(65537) + "\0");
        assertThrows(UncheckedIOException.class, () -> client.isInfected(new byte[]{1}));
        assertNull(client.getViruses());
    }

    @Test
    void stalledUploadCannotHoldSmtpThreadIndefinitely() throws Exception {
        try (var server = new java.net.ServerSocket(0);
             var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var waiting = new java.util.concurrent.CountDownLatch(1);
            var accepted = worker.submit(() -> {
                try (var socket = server.accept()) {
                    waiting.await();
                }
                return null;
            });
            try {
                ClamAVClient bounded = new ClamAVClient("localhost", server.getLocalPort(), 1);
                assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () ->
                        assertThrows(UncheckedIOException.class, () -> bounded.scanBytes(new byte[32 * 1024 * 1024])));
            } finally {
                waiting.countDown();
                accepted.get(5, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void scansMoveToTheNextAddressOfTheHostWhenOneIsDown() throws Exception {
        try (var server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
             var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var scanned = worker.submit(() -> {
                for (int scan = 0; scan < 2; scan++) {
                    try (var socket = server.accept()) {
                        var input = new DataInputStream(socket.getInputStream());
                        while (input.readByte() != 0) { }
                        int count;
                        while ((count = input.readInt()) != 0) {
                            input.readNBytes(count);
                        }
                        socket.getOutputStream().write("stream: OK\0".getBytes(StandardCharsets.US_ASCII));
                        socket.getOutputStream().flush();
                    }
                }
                return null;
            });
            // Nothing listens on the IPv6 loopback address. Scans start from a different
            // address each time, so one of the two starts with the address that is down.
            ClamAVClient pool = new ClamAVClient("clamav-pool", server.getLocalPort(), 5, host ->
                    new InetAddress[]{InetAddress.getByName("::1"),
                            InetAddress.getByName("127.0.0.1")});
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertFalse(pool.isInfected(new byte[]{1}));
                assertFalse(pool.isInfected(new byte[]{1}));
            });
            scanned.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void anAddressWhoseScanTimedOutIsTriedLastForAMinute() throws Exception {
        InetAddress[] addresses = {InetAddress.getByName("127.0.0.1"), InetAddress.getByName("127.0.0.2")};
        // A port no other test uses, since the marks are shared by all clients.
        int port = 7;
        InetSocketAddress first = new InetSocketAddress(addresses[0], port);
        InetSocketAddress second = new InetSocketAddress(addresses[1], port);
        long now = System.nanoTime();
        ClamAVClient.slow(first, now);

        assertEquals(List.of(second, first), ClamAVClient.order(addresses, 0, port, now + 1));
        assertEquals(List.of(second, first), ClamAVClient.order(addresses, 1, port, now + 1));
        assertEquals(List.of(first, second), ClamAVClient.order(addresses, 0, port, now + ClamAVClient.SLOW_NANOS),
                "First again once the minute is over");
    }

    @Test
    void marksWhoseMinuteIsOverAreDroppedWhenAnAddressIsMarked() throws Exception {
        // A port no other test uses, and times a minute and more in the past, since the marks are shared
        // by all clients and other tests mark addresses at the same time.
        InetSocketAddress gone = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 13);
        InetSocketAddress timedOut = new InetSocketAddress(InetAddress.getByName("127.0.0.2"), 13);
        long now = System.nanoTime();
        ClamAVClient.slow(gone, now - 2 * ClamAVClient.SLOW_NANOS);
        ClamAVClient.slow(timedOut, now - ClamAVClient.SLOW_NANOS / 2);

        assertFalse(ClamAVClient.marked(gone), "No longer kept for an address the host name may not give again");
        assertTrue(ClamAVClient.marked(timedOut));
    }

    @Test
    void aDaemonThatStopsAnsweringIsTriedLastWhileTheOtherAnswers() throws Exception {
        // The servers close first, which ends the tasks waiting to accept, so closing the worker does not wait forever.
        try (var worker = Executors.newVirtualThreadPerTaskExecutor();
             var answering = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
             var hung = new ServerSocket(answering.getLocalPort(), 50, InetAddress.getByName("127.0.0.2"))) {
            AtomicInteger hungConnections = new AtomicInteger();
            List<Socket> held = new CopyOnWriteArrayList<>();
            worker.submit(() -> {
                // Accepts connections and never answers, like a paused daemon.
                while (!hung.isClosed()) {
                    held.add(hung.accept());
                    hungConnections.incrementAndGet();
                }
                return null;
            });
            worker.submit(() -> {
                while (!answering.isClosed()) {
                    Socket socket = answering.accept();
                    worker.submit(() -> {
                        try (socket) {
                            DataInputStream input = new DataInputStream(socket.getInputStream());
                            while (input.readByte() != 0) { }
                            int count;
                            while ((count = input.readInt()) != 0) {
                                input.readNBytes(count);
                            }
                            socket.getOutputStream().write("stream: OK\0".getBytes(StandardCharsets.US_ASCII));
                            socket.getOutputStream().flush();
                        }
                        return null;
                    });
                }
                return null;
            });
            ClamAVClient pool = new ClamAVClient("clamav-pool", answering.getLocalPort(), 1, host ->
                    new InetAddress[]{InetAddress.getByName("127.0.0.1"), InetAddress.getByName("127.0.0.2")});

            // Scans start from each address in turn, so one soon reaches the daemon that does not answer. Other tests
            // move the shared turn too, so it may not be the first or second.
            int failed = 0;
            for (int scan = 0; scan < 20 && failed == 0; scan++) {
                try {
                    pool.isInfected(new byte[]{1});
                } catch (UncheckedIOException e) {
                    failed++;
                }
            }
            assertEquals(1, failed);
            assertEquals(1, hungConnections.get());

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (int scan = 0; scan < 6; scan++) {
                    assertFalse(pool.isInfected(new byte[]{1}));
                }
            });
            assertEquals(1, hungConnections.get(), "Not tried again while the other address answers");
            for (Socket socket : held) {
                socket.close();
            }
        }
    }

    @Test
    void testScanNonExistentFile() {
        File nonExistentFile = new File("non-existent-file.txt");
        assertThrows(IOException.class, () -> client.scanFile(nonExistentFile));
    }

    @Test
    void testGetVersionStripsExtendedMetadata() {
        mockServer.setVERSION_RESPONSE("ClamAV 0.103.9/25213/Wed Oct 23 10:00:00 2025/extra/info");
        Optional<String> version = client.getVersion();
        assertTrue(version.isPresent(), "Version should be present");
        assertEquals("ClamAV 0.103.9", version.get(), "Extended metadata after first slash should be stripped");
    }
}
