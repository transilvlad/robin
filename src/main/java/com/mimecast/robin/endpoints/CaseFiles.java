package com.mimecast.robin.endpoints;

import com.mimecast.robin.util.Magic;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Checks the local files a case sent to the API would make Robin read.
 * <p>A case names files to send or attach with {@code file}, {@code folder}, {@code path}, {@code image} and
 * {@code config} keys, and request {@code files}. Robin reads them as its own user, so a case from the API may only
 * name files under the API's {@code caseFilesPath}; with none configured it may name no local file at all.
 * The {@code folder} of an external {@code imap} assertion names a mailbox, not a local folder, and is not checked.
 */
final class CaseFiles {
    private static final Logger log = LogManager.getLogger(CaseFiles.class);
    private static final Set<String> PATH_KEYS = Set.of("file", "folder", "path", "image", "config");

    private CaseFiles() {
    }

    /**
     * Refuses with 400 a case that names a local file it may not.
     *
     * @param endpoint   Endpoint to answer with.
     * @param exchange   HTTP exchange.
     * @param caseMap    Parsed case.
     * @param allowedDir Directory files must be under, or null to allow none.
     * @return True if the case was refused and answered.
     * @throws IOException If the answer cannot be sent.
     */
    static boolean refused(HttpEndpoint endpoint, HttpExchange exchange, Map<?, ?> caseMap, Path allowedDir)
            throws IOException {
        String refusal = refusal(caseMap, allowedDir);
        if (refusal == null) {
            return false;
        }
        log.warn("Refusing case from {} to {}: {}", exchange.getRemoteAddress(), exchange.getRequestURI().getPath(), refusal);
        endpoint.sendText(exchange, 400, refusal);
        return true;
    }

    /**
     * Finds the first local file a case names that it may not.
     *
     * @param value     Parsed case, or any part of it.
     * @param allowedDir Directory files must be under, or null to allow none.
     * @return Reason the case is refused, or null if it names no file it may not.
     */
    static String refusal(Object value, Path allowedDir) {
        return refusal(value, allowedDir, false, false);
    }

    /**
     * Finds the first local file part of a case names that it may not.
     *
     * @param value      Part of a parsed case.
     * @param allowedDir Directory files must be under, or null to allow none.
     * @param assertions True if the part is the value of an {@code assertions} key.
     * @param external   True if the part is the external assertions or one of them: only those have a mailbox
     *                   as the {@code folder} of an {@code imap} type, an envelope reads its folder whatever its type.
     * @return Reason the case is refused, or null if the part names no file it may not.
     */
    private static String refusal(Object value, Path allowedDir, boolean assertions, boolean external) {
        if (value instanceof Map<?, ?> map) {
            boolean mailbox = external && "imap".equalsIgnoreCase(String.valueOf(map.get("type")));
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                String refusal;
                if (PATH_KEYS.contains(key) && entry.getValue() instanceof String path && !(mailbox && "folder".equals(key))) {
                    refusal = pathRefusal(key, path, allowedDir);
                } else if ("files".equals(key) && entry.getValue() instanceof List<?> files) {
                    refusal = filesRefusal(files, allowedDir);
                } else {
                    refusal = refusal(entry.getValue(), allowedDir, "assertions".equals(key),
                            assertions && "external".equals(key));
                }
                if (refusal != null) {
                    return refusal;
                }
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                String refusal = refusal(item, allowedDir, false, external);
                if (refusal != null) {
                    return refusal;
                }
            }
        }
        return null;
    }

    /**
     * Checks request files, a list of name and value pairs whose value is a path.
     */
    private static String filesRefusal(List<?> files, Path allowedDir) {
        for (Object file : files) {
            if (file instanceof Map<?, ?> map && map.get("value") instanceof String path) {
                String refusal = pathRefusal("files", path, allowedDir);
                if (refusal != null) {
                    return refusal;
                }
            }
        }
        return null;
    }

    /**
     * Checks one path.
     */
    private static String pathRefusal(String key, String path, Path allowedDir) {
        if (path.isBlank()) {
            return null;
        }
        if (allowedDir == null) {
            return "Case may not name local files (" + key + "); send the message inline or as an upload";
        }
        // Magic is replaced after this check, so the path read would not be the one checked.
        if (Magic.hasMagicVariable(path)) {
            return "Case file paths may not use magic (" + key + ")";
        }
        try {
            // Not resolved here as the system would: it follows a link named before a .. first.
            for (Path element : Paths.get(path)) {
                if ("..".equals(element.toString())) {
                    return "Case file paths may not use .. (" + key + ")";
                }
            }
            if (!real(Paths.get(path)).startsWith(real(allowedDir))) {
                return "Case files must be under the configured caseFilesPath (" + key + ")";
            }
        } catch (InvalidPathException | IOException e) {
            return "Case file path is not valid (" + key + ")";
        }
        return null;
    }

    /**
     * Resolves a path to the file it reaches, through links when it exists.
     */
    private static Path real(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        return Files.exists(absolute) ? absolute.toRealPath() : absolute;
    }
}
