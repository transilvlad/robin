package com.mimecast.robin.scanners;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.capybara.clamav.commands.scan.result.ScanResult;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit tests for ClamAVClient.
 * <p>
 * These tests use a mock ClamAV server implementation to avoid requiring a real ClamAV installation.
 * The mock server simulates ClamAV protocol responses for testing client functionality.
 */
class ClamAVClientTest {

    private static final String EICAR_TEST_SIGNATURE = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";
    private static final String CUSTOM_HOST = "localhost";
    // Daemons of one host name listen at both loopback addresses: other 127.0.0.0/8 addresses are not there on macOS.
    private static final InetAddress[] LOOPBACKS = loopbacks();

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
    void stalledResponseHasABoundedDeadline() {
        mockServer.fail(ClamAVMockServer.Fault.STALL);
        ClamAVClient bounded = new ClamAVClient(CUSTOM_HOST, serverPort, 1);
        assertTimeoutPreemptively(Duration.ofSeconds(3), () ->
                assertThrows(UncheckedIOException.class, () -> bounded.scanBytes(new byte[]{1})));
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
        try (var daemon = daemons(0, LOOPBACKS[0])) {
            // Nothing listens on the IPv6 loopback address. Scans start from a different
            // address each time, so one of the two starts with the address that is down.
            ClamAVClient pool = new ClamAVClient("clamav-pool", daemon.getPort(), 5, host ->
                    new InetAddress[]{LOOPBACKS[1], LOOPBACKS[0]});
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertFalse(pool.isInfected(new byte[]{1}));
                assertFalse(pool.isInfected(new byte[]{1}));
            });
            assertEquals(2, daemon.getScanned().size());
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

        assertEquals(List.of(second, first), ClamAVClient.order(addresses, 0, port, now + 1, null));
        assertEquals(List.of(second, first), ClamAVClient.order(addresses, 1, port, now + 1, null));
        assertEquals(List.of(first, second), ClamAVClient.order(addresses, 0, port, now + ClamAVClient.SLOW_NANOS, null),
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
        try (var answering = daemons(0, LOOPBACKS[0]);
             var hung = daemons(answering.getPort(), LOOPBACKS[1])) {
            // Reads the scan and never answers, like a paused daemon.
            hung.fail(ClamAVMockServer.Fault.STALL);
            ClamAVClient pool = new ClamAVClient("clamav-pool", answering.getPort(), 1, host -> LOOPBACKS.clone());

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
            assertEquals(1, hung.getConnections().size());

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (int scan = 0; scan < 6; scan++) {
                    assertFalse(pool.isInfected(new byte[]{1}));
                }
            });
            assertEquals(1, hung.getConnections().size(), "Not tried again while the other address answers");
        }
    }

    @Test
    void aScanTheDaemonDropsIsScannedAgainAtAnotherAddress() throws Exception {
        byte[] content = new byte[64 * 1024];
        File file = File.createTempFile("clamav-test-dropped-", ".eml");
        try (var daemons = daemons(0, LOOPBACKS)) {
            Files.write(file.toPath(), content);
            AtomicInteger opened = new AtomicInteger();
            ClamAVClient pool = client(daemons, 5);
            ClamAVClient.ScanSource source = () -> {
                opened.incrementAndGet();
                return new ByteArrayInputStream(content);
            };
            for (int way = 0; way < 4; way++) {
                daemons.getConnections().clear();
                daemons.getScanned().clear();
                // The first connection is closed after the first chunk, as a daemon that is restarted does,
                // or, the last time, answered with the protocol error a stopping daemon may send instead.
                daemons.fail(way == 3 ? ClamAVMockServer.Fault.PROTOCOL_ERROR : ClamAVMockServer.Fault.CLOSE_MID_STREAM);
                int scan = way;
                assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                    switch (scan) {
                        case 0 -> assertFalse(pool.isInfected(content));
                        case 1 -> assertFalse(pool.isInfected(file));
                        case 2 -> assertFalse(pool.isInfected(source));
                        default -> assertFalse(pool.isInfected(content));
                    }
                });
                List<InetAddress> connections = daemons.getConnections();
                assertEquals(2, connections.size(), "Scanned again once");
                assertNotEquals(connections.get(0), connections.get(1), "At the other address");
                assertEquals(List.of(content.length), daemons.getScanned(), "From the start of the content");
            }
            assertEquals(2, opened.get(), "The source is opened again for the second scan");
        } finally {
            Files.deleteIfExists(file.toPath());
        }
    }

    @Test
    void aScanIsNotTriedAgainAfterAnErrorReplyATimeoutOrWithContentThatCannotBeReadAgain() throws Exception {
        try (var daemons = daemons(0, LOOPBACKS)) {
            daemons.setScanResponse("stream: INSTREAM size limit exceeded ERROR\0");
            assertThrows(UncheckedIOException.class, () -> client(daemons, 5).isInfected(new byte[]{1}));
            assertEquals(1, daemons.getConnections().size(), "An error the daemon replies with");
            daemons.setScanResponse(null);

            daemons.getConnections().clear();
            daemons.fail(ClamAVMockServer.Fault.STALL);
            assertTimeoutPreemptively(Duration.ofSeconds(3), () ->
                    assertThrows(UncheckedIOException.class, () -> client(daemons, 1).isInfected(new byte[]{1})));
            assertEquals(1, daemons.getConnections().size(), "A timeout");

            daemons.getConnections().clear();
            daemons.fail(ClamAVMockServer.Fault.CLOSE_MID_STREAM);
            assertThrows(UncheckedIOException.class,
                    () -> client(daemons, 5).isInfected(new ByteArrayInputStream(new byte[]{1})));
            assertEquals(1, daemons.getConnections().size(), "A stream");

            daemons.getConnections().clear();
            daemons.fail(ClamAVMockServer.Fault.CLOSE_MID_STREAM);
            InputStream once = new ByteArrayInputStream(new byte[]{1});
            assertThrows(UncheckedIOException.class, () -> client(daemons, 5).isInfected(() -> once));
            assertEquals(1, daemons.getConnections().size(), "A source that gives the same stream again");
        }
    }

    @Test
    void theSecondScanHasOnlyWhatIsLeftOfTheTimeout() throws Exception {
        try (var daemons = daemons(0, LOOPBACKS)) {
            // The first scan is dropped late, and the second is not answered.
            daemons.setScanDelay(3200);
            daemons.fail(ClamAVMockServer.Fault.CLOSE, ClamAVMockServer.Fault.STALL);
            ClamAVClient pool = client(daemons, 4);
            long start = System.nanoTime();
            assertTimeoutPreemptively(Duration.ofSeconds(8), () ->
                    assertThrows(UncheckedIOException.class, () -> pool.isInfected(new byte[]{1})));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals(2, daemons.getConnections().size());
            assertTrue(elapsed < 5000, "Both scans within the 4 second timeout, took " + elapsed + " ms");
            assertFalse(ClamAVClient.marked(new InetSocketAddress(daemons.getConnections().get(1), daemons.getPort())),
                    "The address that ran out of the time the other left is not tried last");
        }
    }

    @Test
    void aDaemonThatIsDownIsLoggedOnceAnHourRatherThanForEveryScan() throws Exception {
        Logger logger = (Logger) LogManager.getLogger(ClamAVClient.class);
        String thread = Thread.currentThread().getName();
        List<String> logged = new CopyOnWriteArrayList<>();
        AbstractAppender appender = new AbstractAppender("clamav-client-test", null, null, true,
                Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                // Other tests scan at the same time; these scans run on this thread.
                if (event.getLevel().isMoreSpecificThan(Level.WARN) && thread.equals(event.getThreadName())) {
                    logged.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try (var daemon = daemons(0, LOOPBACKS[0])) {
            // Nothing listens on the IPv6 loopback address, and the other daemon drops every scan.
            daemon.fail(ClamAVMockServer.Fault.CLOSE_MID_STREAM, ClamAVMockServer.Fault.CLOSE_MID_STREAM,
                    ClamAVMockServer.Fault.CLOSE_MID_STREAM, ClamAVMockServer.Fault.CLOSE_MID_STREAM);
            ClamAVClient pool = new ClamAVClient("clamav-down-" + UUID.randomUUID(), daemon.getPort(), 5,
                    host -> new InetAddress[]{LOOPBACKS[1], LOOPBACKS[0]});
            for (int scan = 0; scan < 2; scan++) {
                assertThrows(UncheckedIOException.class, () -> pool.isInfected(new byte[]{1}));
            }
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
        // Other tests may have logged the same address and port within the hour, so those may not be logged at all.
        assertTrue(logged.stream().filter(message -> message.contains("did not accept")).count() <= 1, logged.toString());
        assertTrue(logged.stream().filter(message -> message.contains("dropped the scan")).count() <= 1, logged.toString());
        assertEquals(1, logged.stream().filter(message -> message.startsWith("ClamAV scan failed")).count(),
                logged.toString());
    }

    @Test
    void theHostNameIsLookedUpOnceForAScanThatIsScannedAgain() throws Exception {
        try (var daemons = daemons(0, LOOPBACKS)) {
            daemons.fail(ClamAVMockServer.Fault.CLOSE_MID_STREAM);
            AtomicInteger lookups = new AtomicInteger();
            ClamAVClient pool = new ClamAVClient("clamav-pool", daemons.getPort(), 5, host -> {
                lookups.incrementAndGet();
                return LOOPBACKS.clone();
            });

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertFalse(pool.isInfected(new byte[]{1})));
            assertEquals(2, daemons.getConnections().size(), "Scanned again");
            assertEquals(1, lookups.get());
        }
    }

    @Test
    void aHostNameLookupThatDoesNotAnswerEndsWithTheScanAndIsSharedByTheScansWaitingForIt() throws Exception {
        CountDownLatch answer = new CountDownLatch(1);
        AtomicInteger lookups = new AtomicInteger();
        ClamAVClient.AddressResolver hung = host -> {
            lookups.incrementAndGet();
            try {
                answer.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new InetAddress[]{InetAddress.getByName("127.0.0.1")};
        };
        try {
            for (int scan = 0; scan < 2; scan++) {
                ClamAVClient bounded = new ClamAVClient("clamav-hung-resolver", serverPort, 1, hung);
                assertTimeoutPreemptively(Duration.ofSeconds(3), () ->
                        assertThrows(UncheckedIOException.class, () -> bounded.isInfected(new byte[]{1})));
            }
            assertEquals(1, lookups.get(), "The second scan waits for the lookup the first started");
        } finally {
            answer.countDown();
        }

        // Once the lookup answers, scans use the addresses it found.
        ClamAVClient resolved = new ClamAVClient("clamav-hung-resolver", serverPort, 5, hung);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertFalse(resolved.isInfected(new byte[]{1})));
    }

    @Test
    void anAddressThatDroppedTheScanIsTriedLast() throws Exception {
        InetAddress[] addresses = {InetAddress.getByName("127.0.0.1"), InetAddress.getByName("127.0.0.2"),
                InetAddress.getByName("127.0.0.3")};
        // A port no other test uses, since the marks are shared by all clients.
        int port = 9;
        InetSocketAddress first = new InetSocketAddress(addresses[0], port);
        InetSocketAddress second = new InetSocketAddress(addresses[1], port);
        InetSocketAddress third = new InetSocketAddress(addresses[2], port);
        long now = System.nanoTime();

        assertEquals(List.of(second, third, first), ClamAVClient.order(addresses, 0, port, now, first));
        assertEquals(List.of(third, first, second), ClamAVClient.order(addresses, 2, port, now, second));
        ClamAVClient.slow(third, now);
        assertEquals(List.of(second, third, first), ClamAVClient.order(addresses, 0, port, now + 1, first),
                "After those whose scan timed out");
        assertEquals(List.of(first, second, third), ClamAVClient.order(addresses, 0, port, now + 1,
                new InetSocketAddress(InetAddress.getByName("127.0.0.4"), port)), "Not one of the host's addresses");
    }

    /**
     * Starts daemons at the given addresses on one port, as one host name fronts several, or skips the test
     * where an address is not there.
     *
     * @param port      Port, or 0 for a free one.
     * @param addresses Addresses to listen at.
     * @return Started daemons.
     */
    private static ClamAVMockServer daemons(int port, InetAddress... addresses) {
        ClamAVMockServer daemons = new ClamAVMockServer(port, addresses);
        assumeTrue(daemons.start(), "Needs the IPv4 and IPv6 loopback addresses");
        return daemons;
    }

    /**
     * Gets a client of daemons at both loopback addresses.
     *
     * @param daemons        Daemons.
     * @param timeoutSeconds Scan timeout.
     * @return Client.
     */
    private static ClamAVClient client(ClamAVMockServer daemons, int timeoutSeconds) {
        return new ClamAVClient("clamav-pool", daemons.getPort(), timeoutSeconds, host -> LOOPBACKS.clone());
    }

    /**
     * Gets the IPv4 and IPv6 loopback addresses.
     *
     * @return Addresses.
     */
    private static InetAddress[] loopbacks() {
        try {
            return new InetAddress[]{InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1")};
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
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
