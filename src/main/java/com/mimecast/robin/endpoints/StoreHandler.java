package com.mimecast.robin.endpoints;

import com.google.gson.Gson;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.scanners.ScannerDeliveryMetadata;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.stream.Stream;

/**
 * Handler for the /store endpoint.
 *
 * <p>Provides storage browser and mutation operations for Maildir-style email storage:
 * <ul>
 *   <li><b>GET /store[/...]</b> — Browse directories and serve .eml files.</li>
 *   <li><b>POST/PATCH/DELETE /store/{domain}/{user}/folders/...</b> — Folder operations.</li>
 *   <li><b>POST /store/{domain}/{user}/messages/...</b> — Message operations.</li>
 *   <li><b>POST/PUT/DELETE /store/{domain}/{user}/drafts/...</b> — Draft operations.</li>
 * </ul>
 *
 * <p>Directory listings are returned as HTML with clickable links, or as JSON
 * if the Accept header contains "application/json".
 */
public class StoreHandler implements ApiHandler {
    private static final Logger log = LogManager.getLogger(StoreHandler.class);
    private static final String PATH = "/store";

    /**
     * Methods that change what is stored.
     */
    private static final Set<String> MUTATIONS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final HttpEndpoint endpoint;
    private final HttpAuth auth;
    private final Gson gson = ApiEndpointUtils.getGson();
    private final String storagePathOverride;

    private final StoreFolderOperations folderOps;
    private final StoreMessageOperations messageOps;
    private final StoreDraftOperations draftOps;

    /**
     * Constructs a new StoreHandler.
     *
     * @param endpoint            The parent HTTP endpoint for response utilities.
     * @param auth                The authentication handler.
     * @param storagePathOverride Optional storage path override (null to use config).
     */
    public StoreHandler(HttpEndpoint endpoint, HttpAuth auth, String storagePathOverride) {
        this.endpoint = endpoint;
        this.auth = auth;
        this.storagePathOverride = (storagePathOverride == null || storagePathOverride.isBlank())
                ? null : storagePathOverride;
        this.folderOps = new StoreFolderOperations(this);
        this.messageOps = new StoreMessageOperations(this);
        this.draftOps = new StoreDraftOperations(this);
    }

    @Override
    public String getPath() {
        return PATH;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        log.debug("Handling store request: method={}, uri={}, remote={}",
                exchange.getRequestMethod(), exchange.getRequestURI(), exchange.getRemoteAddress());

        if (!auth.isAuthenticated(exchange)) {
            auth.sendAuthRequired(exchange);
            return;
        }

        String method = exchange.getRequestMethod();
        boolean jsonResponse = ApiEndpointUtils.acceptsJson(exchange);

        Path basePath = getBasePath();
        String decoded = parseStorePath(exchange.getRequestURI().getPath());

        if (decoded.contains("..")) {
            sendForbidden(exchange, jsonResponse);
            return;
        }

        Path target = decoded.isEmpty() ? basePath : basePath.resolve(decoded).toAbsolutePath().normalize();
        if (!target.startsWith(basePath)) {
            sendForbidden(exchange, jsonResponse);
            return;
        }

        List<String> segments = decoded.isEmpty()
                ? new ArrayList<>()
                : new ArrayList<>(Arrays.stream(decoded.split("/"))
                .filter(s -> s != null && !s.isBlank())
                .toList());

        // Scanner references are served only with their message, and only by Robin.
        if (segments.stream().anyMatch(ScannerDeliveryMetadata::isReserved)) {
            sendForbidden(exchange, jsonResponse);
            return;
        }

        // Route mutations to appropriate handlers.
        if (MUTATIONS.contains(method.toUpperCase(Locale.ROOT))) {
            handleMutation(exchange, method, basePath, segments);
            return;
        }
        // HEAD and OPTIONS pass the cross-site check as methods that change nothing, so they must change nothing.
        if (!"GET".equalsIgnoreCase(method)) {
            endpoint.sendText(exchange, 405, "Method Not Allowed");
            return;
        }

        // Check for folder properties endpoint.
        if (isFolderPropertiesPath(segments)) {
            folderOps.handleFolderProperties(exchange, basePath, segments);
            return;
        }

        // Serve individual .eml files as text/plain.
        if (Files.isRegularFile(target)) {
            serveEmlFile(exchange, target, jsonResponse, decoded);
            return;
        }

        // Generate directory listing.
        if (!Files.exists(target) || !Files.isDirectory(target)) {
            sendNotFound(exchange, jsonResponse);
            return;
        }

        if (jsonResponse) {
            Map<String, Object> response = new HashMap<>();
            response.put("path", "/" + decoded);
            StorageDirectoryListing.Children listing =
                    StorageDirectoryListing.listChildren(target, StorageDirectoryListing.MAX_ITEMS);
            response.put("items", buildStoreItems(listing.children(), decoded));
            if (listing.truncated()) {
                response.put("truncated", true);
            }
            endpoint.sendJson(exchange, 200, gson.toJson(response));
            return;
        }

        StorageDirectoryListing listing = new StorageDirectoryListing("/store");
        String template = endpoint.readResourceFile("store-browser-ui.html");
        String items = listing.generateItems(target, decoded);

        String html = template
                .replace("{{PATH}}", ApiEndpointUtils.escapeHtml("/" + decoded))
                .replace("{{ITEMS}}", items);

        endpoint.sendHtml(exchange, 200, html);
    }

    /**
     * Routes mutations to the appropriate handler based on URL structure.
     */
    private void handleMutation(HttpExchange exchange, String method, Path basePath, List<String> segments) throws IOException {
        if (segments.size() < 3) {
            endpoint.sendJson(exchange, 404, "{\"error\":\"Not Found\"}");
            return;
        }

        String scope = segments.get(2);
        if ("folders".equals(scope)) {
            folderOps.handleMutation(exchange, method, basePath, segments);
            return;
        }
        if ("messages".equals(scope)) {
            messageOps.handleMutation(exchange, method, basePath, segments);
            return;
        }
        if ("drafts".equals(scope)) {
            draftOps.handleMutation(exchange, method, basePath, segments);
            return;
        }

        endpoint.sendJson(exchange, 404, "{\"error\":\"Not Found\"}");
    }

    // ========== Path Resolution Utilities ==========

    /**
     * Gets the base storage path from config or override.
     */
    Path getBasePath() {
        String base = storagePathOverride != null
                ? storagePathOverride
                : Config.getServer().getStorage().getStringProperty("path", "/tmp/store");
        return Paths.get(base).toAbsolutePath().normalize();
    }

    /**
     * Parses the store path from the request URI.
     *
     * @param requestPath Request path, already decoded by {@link java.net.URI#getPath()}.
     */
    private String parseStorePath(String requestPath) {
        String prefix = "/store";
        String rel = requestPath.length() > prefix.length() ? requestPath.substring(prefix.length()) : "/";
        String decoded = rel.replace('\\', '/');

        while (decoded.startsWith("/")) {
            decoded = decoded.substring(1);
        }
        while (decoded.endsWith("/") && !decoded.isEmpty()) {
            decoded = decoded.substring(0, decoded.length() - 1);
        }
        return decoded;
    }

    /**
     * Resolves the user's root directory from path segments.
     */
    Path resolveUserRoot(Path basePath, List<String> segments) throws IOException {
        if (segments.size() < 2) {
            throw new IOException("Missing domain/user path");
        }
        Path userRoot = basePath.resolve(segments.get(0)).resolve(segments.get(1)).toAbsolutePath().normalize();
        if (!userRoot.startsWith(basePath)) {
            throw new IOException("Forbidden");
        }
        return userRoot;
    }

    /**
     * Resolves a folder path under the user's root directory.
     */
    Path resolveFolderPath(Path userRoot, String folderPath) throws IOException {
        String clean = folderPath == null ? "" : folderPath.replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        while (clean.endsWith("/") && !clean.isEmpty()) clean = clean.substring(0, clean.length() - 1);
        if (clean.contains("..")) throw new IOException("Forbidden");

        Path folder = clean.isEmpty() ? userRoot : userRoot.resolve(clean).toAbsolutePath().normalize();
        if (!folder.startsWith(userRoot)) throw new IOException("Forbidden");
        return folder;
    }

    /**
     * Normalizes a Maildir folder path.
     */
    String normalizeMaildirFolderPath(String folderPath) throws IOException {
        String clean = folderPath == null ? "" : folderPath.replace('\\', '/').trim();
        while (clean.startsWith("/")) clean = clean.substring(1);
        while (clean.endsWith("/") && !clean.isEmpty()) clean = clean.substring(0, clean.length() - 1);
        if (clean.isEmpty() || "inbox".equalsIgnoreCase(clean)) {
            return "";
        }
        if (clean.contains("..")) {
            throw new IOException("Forbidden");
        }

        List<String> normalized = new ArrayList<>();
        for (String part : clean.split("/")) {
            String p = part == null ? "" : part.trim();
            if (p.isEmpty()) {
                continue;
            }
            if (normalized.isEmpty() && "inbox".equalsIgnoreCase(p)) {
                continue;
            }
            if (isMaildirInternalDirectoryName(p)) {
                normalized.add(p.toLowerCase());
                continue;
            }
            String folder = p.startsWith(".") ? p : "." + p;
            if (ScannerDeliveryMetadata.isReserved(folder)) {
                throw new IOException("Reserved folder name.");
            }
            normalized.add(folder);
        }
        return String.join("/", normalized);
    }

    /**
     * Normalizes a Maildir folder name.
     */
    String normalizeMaildirFolderName(String rawName) throws IOException {
        String name = rawName == null ? "" : rawName.trim().replace('\\', '/');
        if (name.isBlank()) {
            throw new IOException("Folder name is required.");
        }
        if (name.contains("/") || ".".equals(name)) {
            throw new IOException("Invalid folder name.");
        }
        if (name.contains("..")) {
            throw new IOException("Forbidden");
        }
        String folder = name.startsWith(".") ? name : "." + name;
        if (ScannerDeliveryMetadata.isReserved(folder)) {
            throw new IOException("Reserved folder name.");
        }
        return folder;
    }

    /**
     * Resolves a folder path with Maildir normalization.
     */
    Path resolveStoreFolderPath(Path userRoot, String folderPath) throws IOException {
        return resolveFolderPath(userRoot, normalizeMaildirFolderPath(folderPath));
    }

    /**
     * Resolves an existing folder path, checking both normalized and legacy paths.
     */
    Path resolveExistingStoreFolderPath(Path userRoot, String folderPath) throws IOException {
        Path normalized = resolveStoreFolderPath(userRoot, folderPath);
        if (Files.exists(normalized)) {
            return normalized;
        }
        Path legacy = resolveFolderPath(userRoot, folderPath);
        if (Files.exists(legacy)) {
            return legacy;
        }
        return normalized;
    }

    /**
     * Resolves the appropriate Maildir leaf directory.
     */
    Path resolveMaildirLeaf(Path folderPath, String preferredLeaf) {
        if (isMaildirLeaf(folderPath)) {
            if (folderPath.getFileName() != null && preferredLeaf.equals(folderPath.getFileName().toString())) {
                return folderPath;
            }
            Path parent = folderPath.getParent();
            return parent == null ? folderPath : parent.resolve(preferredLeaf);
        }
        return folderPath.resolve(preferredLeaf);
    }

    /**
     * Checks if a path is a Maildir leaf directory.
     */
    boolean isMaildirLeaf(Path path) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString();
        return "new".equals(name) || "cur".equals(name);
    }

    /**
     * Checks if a name is a Maildir internal directory name.
     */
    boolean isMaildirInternalDirectoryName(String name) {
        if (name == null) return false;
        return "new".equals(name) || "cur".equals(name) || "tmp".equals(name);
    }

    /**
     * Joins segments of a path from a list.
     */
    String joinSegments(List<String> segments, int fromInclusive, int toExclusive) {
        if (fromInclusive >= toExclusive || fromInclusive >= segments.size()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = fromInclusive; i < toExclusive && i < segments.size(); i++) {
            if (sb.length() > 0) sb.append('/');
            sb.append(segments.get(i));
        }
        return sb.toString();
    }

    // ========== File Utilities ==========

    /**
     * Checks if a path is a regular .eml file.
     */
    boolean isEmlFile(Path path) {
        return Files.isRegularFile(path) && path.getFileName().toString().toLowerCase().endsWith(".eml");
    }

    /**
     * Recursively copies a directory and its contents.
     */
    void copyRecursively(Path source, Path target) throws IOException {
        if (!Files.exists(source)) throw new IOException("Source not found");
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path src : walk.toList()) {
                Path rel = source.relativize(src);
                Path dst = target.resolve(rel).toAbsolutePath().normalize();
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dst);
                } else {
                    Files.createDirectories(dst.getParent());
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /**
     * Recursively deletes a directory and all its contents.
     */
    void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    // ========== Response Helpers ==========

    /**
     * Sends the HTTP endpoint reference for use by operation helpers.
     */
    HttpEndpoint getEndpoint() {
        return endpoint;
    }

    /**
     * Gets the Gson instance.
     */
    Gson getGson() {
        return gson;
    }

    private void sendForbidden(HttpExchange exchange, boolean jsonResponse) throws IOException {
        if (jsonResponse) {
            endpoint.sendJson(exchange, 403, "{\"error\":\"Forbidden\"}");
        } else {
            endpoint.sendText(exchange, 403, "Forbidden");
        }
    }

    private void sendNotFound(HttpExchange exchange, boolean jsonResponse) throws IOException {
        if (jsonResponse) {
            endpoint.sendJson(exchange, 404, "{\"error\":\"Not Found\"}");
        } else {
            endpoint.sendText(exchange, 404, "Not Found");
        }
    }

    /**
     * Checks if the path corresponds to folder properties endpoint.
     */
    private boolean isFolderPropertiesPath(List<String> segments) {
        return segments.size() >= 5
                && "folders".equals(segments.get(2))
                && "properties".equals(segments.get(segments.size() - 1));
    }

    /**
     * Gets the external scanner references of a served message in a mailbox.
     *
     * @param decodedPath Store path of the message: domain, user, then its folders and name.
     * @param target      Message file.
     * @param content     Bytes of the message as served.
     * @return References, or an empty map when there are none or they cannot be read.
     */
    private Map<String, Object> scannerMetadata(String decodedPath, Path target, byte[] content) {
        List<String> parts = Arrays.stream(decodedPath.split("/")).filter(part -> !part.isBlank()).toList();
        if (parts.size() < 3) {
            return Map.of();
        }
        try {
            return ScannerDeliveryMetadata.read(getBasePath().resolve(parts.get(0)).resolve(parts.get(1)), target, content);
        } catch (IOException e) {
            log.warn("Could not read scanner references for {} ({})", decodedPath, e.getClass().getSimpleName());
            return Map.of();
        }
    }

    /**
     * Serves an individual .eml file.
     */
    private void serveEmlFile(HttpExchange exchange, Path target, boolean jsonResponse, String decodedPath) throws IOException {
        if (!target.getFileName().toString().toLowerCase().endsWith(".eml")) {
            sendNotFound(exchange, jsonResponse);
            return;
        }

        if (jsonResponse) {
            Map<String, Object> response = new HashMap<>();
            response.put("path", "/store/" + decodedPath);
            response.put("name", target.getFileName().toString());
            response.put("size", Files.size(target));
            // Read once, so the references are checked against the very bytes served. A message that is not
            // UTF-8, as 8-bit mail in another charset may be, is served base64 encoded so no byte is lost.
            byte[] content = Files.readAllBytes(target);
            try {
                response.put("content", StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString());
            } catch (CharacterCodingException e) {
                response.put("content", Base64.getEncoder().encodeToString(content));
                response.put("contentEncoding", "base64");
            }
            Map<String, Object> scannerMetadata = scannerMetadata(decodedPath, target, content);
            if (!scannerMetadata.isEmpty()) {
                response.put("scanner_metadata", scannerMetadata);
            }
            endpoint.sendJson(exchange, 200, gson.toJson(response));
            return;
        }

        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/plain; charset=utf-8");
        long len = Files.size(target);
        exchange.sendResponseHeaders(200, len);

        try (OutputStream os = exchange.getResponseBody();
             InputStream is = Files.newInputStream(target)) {
            is.transferTo(os);
        }
        log.debug("Served eml file: {} ({} bytes)", target.toString(), len);
    }

    /**
     * Builds the store items of a JSON listing from the entries shown.
     */
    static List<Map<String, Object>> buildStoreItems(List<Path> children, String relativePath) throws IOException {
        List<Map<String, Object>> items = new ArrayList<>();
        if (!relativePath.isEmpty()) {
            Path parent = Paths.get(relativePath).getParent();
            String parentPath = parent == null ? "" : parent.toString().replace('\\', '/');
            Map<String, Object> parentItem = new HashMap<>();
            parentItem.put("type", "dir");
            parentItem.put("name", "..");
            parentItem.put("path", "/store/" + parentPath);
            items.add(parentItem);
        }

        for (Path child : children) {
            String name = child.getFileName().toString();
            if (Files.isDirectory(child)) {
                Map<String, Object> item = new HashMap<>();
                item.put("type", "dir");
                item.put("name", name);
                item.put("path", "/store/" + (relativePath.isEmpty() ? name : relativePath + "/" + name) + "/");
                items.add(item);
            } else {
                Map<String, Object> item = new HashMap<>();
                item.put("type", "file");
                item.put("name", name);
                item.put("path", "/store/" + (relativePath.isEmpty() ? name : relativePath + "/" + name));
                try {
                    item.put("size", Files.size(child));
                } catch (NoSuchFileException e) {
                    // Moved or deleted since the folder was read, as a mail server does with a new message.
                    continue;
                }
                items.add(item);
            }
        }
        return items;
    }
}

