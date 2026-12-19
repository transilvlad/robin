package com.mimecast.robin.endpoints;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test for StorageDirectoryListing class.
 */
class StorageDirectoryListingTest {

    private StorageDirectoryListing listing;
    private Path testBasePath;

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws IOException {
        testBasePath = tempDir.resolve("storage");
        Files.createDirectories(testBasePath);
        listing = new StorageDirectoryListing("/store");
    }

    @Test
    void testGenerateItemsForEmptyDirectory() throws IOException {
        String items = listing.generateItems(testBasePath, "");
        assertNotNull(items);
        assertEquals("", items.trim());
    }

    @Test
    void listingsKeepFoldersAndTheNewestMessages() throws IOException {
        long now = System.currentTimeMillis();
        String[] names = {"a.eml", "B.eml", "c.eml", "notes.txt"};
        long[] ages = {3, 1, 2, 0};
        for (int i = 0; i < names.length; i++) {
            Path file = testBasePath.resolve(names[i]);
            Files.writeString(file, "Subject: Test\r\n\r\nTest");
            Files.setLastModifiedTime(file, FileTime.fromMillis(now - ages[i] * 60_000));
        }
        Files.createDirectory(testBasePath.resolve("z"));

        StorageDirectoryListing.Children children = StorageDirectoryListing.listChildren(testBasePath, 3);

        assertEquals(List.of("B.eml", "c.eml", "z"), children.children().stream().map(p -> p.getFileName().toString()).toList());
        assertTrue(children.truncated());
        assertFalse(StorageDirectoryListing.listChildren(testBasePath, 4).truncated());

        String items = new StorageDirectoryListing("/store", 3).generateItems(testBasePath, "");
        assertFalse(items.contains("a.eml"), items);
        assertTrue(items.contains("Only 3 entries are shown: folders, then the newest messages."), items);
    }

    @Test
    void linksAreEncodedAndEscaped() throws IOException {
        Files.createDirectories(testBasePath.resolve("a'b&c"));
        Files.writeString(testBasePath.resolve("x'y#z.eml"), "Subject: Test\r\n\r\nTest");

        String items = listing.generateItems(testBasePath, "in\"><script>alert(1)</script>");

        assertFalse(items.contains("<script>"), items);
        assertFalse(items.contains("\"><"), items);
        assertTrue(items.contains("href=\"/store/in%22%3E%3Cscript%3Ealert%281%29%3C/script%3E/a%27b%26c/\""), items);
        assertTrue(items.contains("/x%27y%23z.eml\""), items);
    }

    @Test
    void testGenerateItemsWithEmlFile() throws IOException {
        // Create a test .eml file
        Path emlFile = testBasePath.resolve("test.eml");
        Files.write(emlFile, "From: test@example.com\r\nSubject: Test\r\n\r\nTest content".getBytes());

        String items = listing.generateItems(testBasePath, "");

        assertNotNull(items);
        assertTrue(items.contains("test.eml"));
        assertTrue(items.contains("📧")); // File icon
        assertTrue(items.contains("bytes")); // File size info
    }

    @Test
    void testGenerateItemsWithDirectoryContainingEmlFile() throws IOException {
        // Create a subdirectory with an .eml file
        Path subDir = testBasePath.resolve("subdir");
        Files.createDirectories(subDir);
        Path emlFile = subDir.resolve("message.eml");
        Files.write(emlFile, "From: test@example.com\r\nSubject: Test\r\n\r\nTest content".getBytes());

        String items = listing.generateItems(testBasePath, "");

        assertNotNull(items);
        assertTrue(items.contains("subdir"));
        assertTrue(items.contains("📁")); // Directory icon
    }

    @Test
    void testGenerateItemsIncludesEmptyDirectory() throws IOException {
        // Create an empty subdirectory
        Path emptyDir = testBasePath.resolve("empty");
        Files.createDirectories(emptyDir);

        String items = listing.generateItems(testBasePath, "");

        assertNotNull(items);
        assertTrue(items.contains("empty"));
    }

    @Test
    void testGenerateItemsIncludesMaildirInternalDirectories() throws IOException {
        Files.createDirectories(testBasePath.resolve("new"));
        Files.createDirectories(testBasePath.resolve("cur"));
        Files.createDirectories(testBasePath.resolve("tmp"));
        Files.createDirectories(testBasePath.resolve(".Reports"));

        String items = listing.generateItems(testBasePath, "");

        assertNotNull(items);
        assertTrue(items.contains(">new<"));
        assertTrue(items.contains(">cur<"));
        assertTrue(items.contains(">tmp<"));
        assertTrue(items.contains(".Reports"));
    }

    @Test
    void testGenerateItemsIgnoresNonEmlFiles() throws IOException {
        // Create a non-.eml file
        Path txtFile = testBasePath.resolve("readme.txt");
        Files.write(txtFile, "This is a readme file".getBytes());

        String items = listing.generateItems(testBasePath, "");

        assertNotNull(items);
        assertFalse(items.contains("readme.txt")); // Should not include non-.eml files
    }

    @Test
    void testGenerateItemsWithParentLink() throws IOException {
        // Create subdirectory
        Path subDir = testBasePath.resolve("subdir");
        Files.createDirectories(subDir);

        String items = listing.generateItems(subDir, "subdir");

        assertNotNull(items);
        assertTrue(items.contains(".. (parent)")); // Should include parent link for subdirectories
    }

    @Test
    void testGenerateItemsNoParentLinkForRoot() throws IOException {
        String items = listing.generateItems(testBasePath, "");

        assertNotNull(items);
        assertFalse(items.contains(".. (parent)")); // Should not include parent link for root
    }
}
