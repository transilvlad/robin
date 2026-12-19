package com.mimecast.robin.endpoints;

import com.mimecast.robin.scanners.ScannerDeliveryMetadata;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.PriorityQueue;
import java.util.stream.Stream;

/**
 * Directory listing generator for the storage browser.
 * <p>Generates HTML content for directory listings, showing .eml files and all
 * directories, including Maildir internals (<code>cur</code>, <code>new</code>, <code>tmp</code>).
 * <p>A listing shows at most {@link #MAX_ITEMS} entries, so a folder holding very many messages cannot make one
 * request read and send them all. Directories are kept first, then the newest messages by modification time: those
 * are the ones a reader looks for, and Maildir and Robin name messages by when they arrived, so keeping the first by
 * name would hide the newest. The entries kept are shown by name.
 */
public class StorageDirectoryListing {
    private static final Logger log = LogManager.getLogger(StorageDirectoryListing.class);

    /**
     * Most entries a listing shows.
     */
    static final int MAX_ITEMS = 10000;

    private static final Comparator<Path> BY_NAME =
            Comparator.comparing((Path path) -> path.getFileName().toString().toLowerCase(Locale.ROOT))
                    .thenComparing(path -> path.getFileName().toString());

    /**
     * Order in which entries are kept: directories, then the newest files, then by name.
     */
    private static final Comparator<Entry> KEPT_FIRST = Comparator.comparing((Entry entry) -> !entry.directory())
            .thenComparing(Comparator.comparingLong(Entry::modified).reversed())
            .thenComparing(Entry::path, BY_NAME);

    /**
     * Directory entry with what deciding whether to keep it needs.
     */
    private record Entry(Path path, boolean directory, long modified) {
    }

    private final String baseUrl;
    private final int maxItems;

    /**
     * Creates a new directory listing generator.
     *
     * @param baseUrl  The base URL path (e.g., "/store").
     */
    public StorageDirectoryListing(String baseUrl) {
        this(baseUrl, MAX_ITEMS);
    }

    /**
     * Creates a new directory listing generator showing at most a number of entries.
     *
     * @param baseUrl  The base URL path (e.g., "/store").
     * @param maxItems Most entries shown.
     */
    StorageDirectoryListing(String baseUrl, int maxItems) {
        this.baseUrl = baseUrl;
        this.maxItems = maxItems;
    }

    /**
     * Entries of a directory a listing shows, and whether some were left out.
     *
     * @param children  Directories and .eml files kept, by name.
     * @param truncated True if there were more than the listing shows.
     */
    record Children(List<Path> children, boolean truncated) {
    }

    /**
     * Lists the directories and .eml files of a directory, skipping reserved names, ordered by name ignoring case.
     * <p>Over the most kept, directories and then the newest files are kept, deciding while reading, so memory stays
     * bounded however many the directory holds.
     *
     * @param dir Directory.
     * @param max Most entries kept.
     * @return Entries kept.
     * @throws IOException If the directory cannot be read.
     */
    static Children listChildren(Path dir, int max) throws IOException {
        PriorityQueue<Entry> kept = new PriorityQueue<>(KEPT_FIRST.reversed());
        boolean truncated = false;
        try (Stream<Path> stream = Files.list(dir)) {
            for (Iterator<Path> it = stream.iterator(); it.hasNext(); ) {
                Path child = it.next();
                String name = child.getFileName().toString();
                if (ScannerDeliveryMetadata.isReserved(name)) {
                    continue;
                }
                BasicFileAttributes attributes;
                try {
                    attributes = Files.readAttributes(child, BasicFileAttributes.class);
                } catch (IOException e) {
                    continue;
                }
                boolean eml = attributes.isRegularFile() && name.toLowerCase(Locale.ROOT).endsWith(".eml");
                if (!attributes.isDirectory() && !eml) {
                    continue;
                }
                kept.add(new Entry(child, attributes.isDirectory(), attributes.lastModifiedTime().toMillis()));
                if (kept.size() > max) {
                    kept.poll();
                    truncated = true;
                }
            }
        }
        List<Path> children = new ArrayList<>(kept.size());
        kept.forEach(entry -> children.add(entry.path()));
        children.sort(BY_NAME);
        if (truncated) {
            log.info("Listing of {} cut at {} entries", dir, max);
        }
        return new Children(children, truncated);
    }

    /**
     * Generates HTML items for the given directory path.
     *
     * @param targetPath    The directory to list.
     * @param relativePath  The relative path from storage root (for URL generation).
     * @return HTML string containing the list items.
     * @throws IOException If directory cannot be read.
     */
    public String generateItems(Path targetPath, String relativePath) throws IOException {
        Children listing = listChildren(targetPath, maxItems);
        List<Path> children = listing.children();

        StringBuilder items = new StringBuilder(Math.max(4096, children.size() * 128));

        // Parent link if not root
        if (!relativePath.isEmpty()) {
            addParentLink(items, relativePath);
        }

        // Add child directories and files
        for (Path child : children) {
            String name = child.getFileName().toString();
            if (Files.isDirectory(child)) {
                addDirectoryItem(items, name, relativePath);
            } else {
                addFileItem(items, child, name, relativePath);
            }
        }
        if (listing.truncated()) {
            items.append("<li>Only ").append(maxItems).append(" entries are shown: folders, then the newest messages.</li>");
        }

        return items.toString();
    }

    /**
     * Adds a parent directory navigation link.
     */
    private void addParentLink(StringBuilder items, String relativePath) {
        int slash = relativePath.lastIndexOf('/');
        String parentHref = href(slash < 0 ? "" : relativePath.substring(0, slash));
        items.append("<li><span class='dir-icon'>📁</span><a href=\"")
                .append(parentHref).append("\">.. (parent)</a></li>");
    }

    /**
     * Adds a directory item to the listing.
     */
    private void addDirectoryItem(StringBuilder items, String name, String relativePath) {
        String href = href((relativePath.isEmpty() ? name : relativePath + "/" + name) + "/");
        items.append("<li><span class='dir-icon'>📁</span><a href=\"")
                .append(href).append("\">")
                .append(ApiEndpointUtils.escapeHtml(name)).append("</a></li>");
    }

    /**
     * Adds a file item to the listing.
     */
    private void addFileItem(StringBuilder items, Path filePath, String name, String relativePath) {
        String href = href(relativePath.isEmpty() ? name : relativePath + "/" + name);
        long size = getFileSize(filePath);
        items.append("<li><span class='file-icon'>📧</span><a href=\"")
                .append(href).append("\">")
                .append(ApiEndpointUtils.escapeHtml(name))
                .append("</a> <span class='description'>&nbsp;(")
                .append(size).append(" bytes)</span></li>");
    }

    /**
     * Gets the file size safely.
     */
    private long getFileSize(Path filePath) {
        try {
            return Files.size(filePath);
        } catch (IOException e) {
            log.debug("Could not get size for file: {}", filePath, e);
            return 0L;
        }
    }

    /**
     * Builds the link to a store path, safe to put in an attribute: each path segment is URL encoded and the
     * whole escaped for HTML, as names come from files on disk and the request.
     *
     * @param relativePath Path under the store, segments separated by slashes.
     * @return Escaped link.
     */
    private String href(String relativePath) {
        return ApiEndpointUtils.escapeHtml(baseUrl + "/" + ApiEndpointUtils.encodePath(relativePath));
    }
}
