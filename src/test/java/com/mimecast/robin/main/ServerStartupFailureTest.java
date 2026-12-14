package com.mimecast.robin.main;

import com.mimecast.robin.Main;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A server that fails to start must end its process, so whatever supervises it sees the failure and can restart it.
 */
class ServerStartupFailureTest {

    private static final String SECRET = "ROBIN_STARTUP_FAILURE_TEST_SECRET";

    @TempDir
    Path dir;

    @Test
    void aServerThatFailsToStartExits() throws Exception {
        // The shipped configuration, with the test keystore and a shared limit password whose secret is missing:
        // startup fails after the server has started threads of its own.
        copyShippedConfiguration();
        Path rate = dir.resolve("distributed-rate.json5");
        String config = Files.readString(rate);
        String failing = config.replace("password: \"\"", "password: \"{$secret:" + SECRET + "}\"");
        assertTrue(!failing.equals(config), "The shared limit password is set");
        Files.writeString(rate, failing);

        String log = runServer();
        assertTrue(log.contains("Missing required secret: " + SECRET), log);
    }

    @Test
    void aServerThatCannotListenOnItsPortExits() throws Exception {
        // The shipped configuration, its files and endpoints moved out of the way, with an SMTP port already taken.
        copyShippedConfiguration();
        String folder = dir.toAbsolutePath().toString().replace('\\', '/');
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                Files.writeString(file, Files.readString(file).replace("/usr/local/robin", folder));
            }
        }
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Path server = dir.resolve("server.json5");
            Files.writeString(server, Files.readString(server)
                    .replace("bind: \"::\",", "bind: \"127.0.0.1\",")
                    .replace("smtpPort: 25,", "smtpPort: " + taken.getLocalPort() + ",")
                    .replace("securePort: 465,", "securePort: 0,")
                    .replace("submissionPort: 587,", "submissionPort: 0,")
                    .replace("port: 8080,", "port: " + freePort() + ",")
                    .replace("port: 8090,", "port: " + freePort() + ","));

            String log = runServer();
            assertTrue(log.contains("Unable to listen on port " + taken.getLocalPort()), log);
        }
    }

    /**
     * Copies the shipped configuration to the test folder, with the test keystore.
     */
    private void copyShippedConfiguration() throws IOException {
        try (Stream<Path> files = Files.list(Path.of("cfg"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Files.copy(file, dir.resolve(file.getFileName()));
            }
        }
        Path server = dir.resolve("server.json5");
        String keystore = Path.of("src/test/resources/keystore.jks").toAbsolutePath().toString().replace('\\', '/');
        Files.writeString(server, Files.readString(server).replace("/usr/local/robin/keystore.jks", keystore));
    }

    /**
     * Runs the server on the test folder's configuration and checks it exits with status 1.
     *
     * @return Its output.
     */
    private String runServer() throws Exception {
        Path output = dir.resolve("server.log");
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName(),
                "--server", dir.toString() + "/")
                .redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().remove(SECRET);
        builder.environment().remove(SECRET + "_FILE");
        Process process = builder.start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            fail("The server kept running after it failed to start:\n" + Files.readString(output, StandardCharsets.UTF_8));
        }

        String log = Files.readString(output, StandardCharsets.UTF_8);
        assertEquals(1, process.exitValue(), log);
        return log;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
