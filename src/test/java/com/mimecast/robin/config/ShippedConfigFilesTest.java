package com.mimecast.robin.config;

import com.google.gson.Gson;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Parses every shipped JSON5 configuration file the way {@link ConfigFoundation} does.
 *
 * <p>Robin's parser accepts comments and unquoted keys but not every JSON5 form: a trailing
 * comma before a closing brace stops the server from starting. Tests load their own copies
 * under {@code src/test/resources}, so the shipped files are checked here.
 */
class ShippedConfigFilesTest {

    private static final List<Path> DIRECTORIES = List.of(
            Path.of("cfg"),
            Path.of(".suite/cfg"),
            Path.of(".suite/cfg-production"),
            Path.of(".integration/cfg"));

    @TestFactory
    Stream<DynamicTest> shippedConfigFilesParse() throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path directory : DIRECTORIES) {
            try (Stream<Path> walk = Files.walk(directory)) {
                files.addAll(walk.filter(p -> p.toString().endsWith(".json5")).sorted().toList());
            }
        }
        assertFalse(files.isEmpty(), "No configuration files found under " + DIRECTORIES);

        return files.stream().map(file -> DynamicTest.dynamicTest(file.toString(), () ->
                assertDoesNotThrow(() -> new Gson().fromJson(Files.readString(file, StandardCharsets.UTF_8), Object.class),
                        file + " cannot be parsed")));
    }
}
