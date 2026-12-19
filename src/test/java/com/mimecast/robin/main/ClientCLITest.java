package com.mimecast.robin.main;

import com.mimecast.robin.Main;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A client must end its process once it has sent, so scripts that run it go on.
 */
class ClientCLITest {

    @TempDir
    Path dir;

    @Test
    void aClientThatHasSentExits() throws Exception {
        // The shipped configuration, which reloads its files on a schedule.
        try (Stream<Path> files = Files.list(Path.of("cfg"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Files.copy(file, dir.resolve(file.getFileName()));
            }
        }
        assertTrue(Files.readString(dir.resolve("properties.json5")).contains("enabled: true"),
                "The configuration reloads its files");

        Path output = dir.resolve("client.log");
        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName(),
                "--client", "-c", dir.toString() + "/", "-x", "127.0.0.1", "-p", String.valueOf(closedPort()),
                "-m", "sender@example.com", "-r", "recipient@example.com",
                "-f", Path.of("src/test/resources/cases/sources/binary.eml").toString())
                .redirectErrorStream(true).redirectOutput(output.toFile())
                .start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            fail("The client kept running after it sent:\n" + Files.readString(output, StandardCharsets.UTF_8));
        }
    }

    /**
     * A port nothing listens on, so the client's connection is refused at once.
     */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
