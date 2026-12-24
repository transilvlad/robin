package com.mimecast.robin.endpoints;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.RollingFileAppender;
import org.apache.logging.log4j.core.config.Configuration;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Handler for searching log files.
 *
 * <p>This class provides functionality to search log files for matching query strings.
 * It dynamically discovers log file paths and date formats from log4j2 configuration.
 * <p>Results are capped at {@link #MAX_LINES} lines and {@link #MAX_CHARS} characters, and end with a note when cut.
 * Files are searched newest first, so a cut drops the oldest matches: the live file, then today's rolled files and
 * then yesterday's, each by their number from highest down, as log4j's default rollover gives the newest file the
 * highest number. Lines are read at most {@link #MAX_LINE_CHARS} characters long.
 */
public class LogsHandler {
    private static final Logger log = LogManager.getLogger(LogsHandler.class);

    /**
     * Most matching lines returned.
     */
    static final int MAX_LINES = 5000;

    /**
     * Most characters of matching lines returned.
     */
    static final int MAX_CHARS = 10 * 1024 * 1024;

    /**
     * Most characters of one line read; the rest of a longer line is dropped.
     */
    static final int MAX_LINE_CHARS = 65536;

    private final LoggerContext context;
    private final int maxLines;
    private final int maxChars;

    public LogsHandler() {
        this((LoggerContext) LogManager.getContext(false));
    }

    LogsHandler(LoggerContext context) {
        this(context, MAX_LINES, MAX_CHARS);
    }

    LogsHandler(LoggerContext context, int maxLines, int maxChars) {
        this.context = context;
        this.maxLines = maxLines;
        this.maxChars = maxChars;
    }

    /**
     * Searches current and previous log files for lines matching the query string.
     *
     * @param query The search query string.
     * @return Search results containing matching log lines.
     * @throws LogsSearchException if unable to determine log file configuration or search fails.
     */
    public String searchLogs(String query) throws LogsSearchException {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("Query cannot be null or blank");
        }

        // The query is not logged: this search reads the log it would be written to.
        log.info("Searching logs: queryLength={}", query.length());
        RollingFileAppender appender = getRollingFileAppender();
        if (appender == null) {
            throw new LogsSearchException("Could not determine log file location from log4j2 configuration");
        }
        return searchLogs(query, appender.getFilePattern(), appender.getFileName());
    }

    String searchLogs(String query, String logFilePattern, String currentFile) throws LogsSearchException {
        Results results = new Results();

        if (logFilePattern == null) {
            log.error("Could not determine log file pattern from log4j2 configuration");
            throw new LogsSearchException("Could not determine log file location from log4j2 configuration");
        }

        // Extract date format from the log file pattern
        String dateFormat = extractDateFormatFromPattern(logFilePattern);
        if (dateFormat == null) {
            log.error("Could not extract date format from log file pattern: {}", logFilePattern);
            throw new LogsSearchException("Could not extract date format from log file pattern");
        }

        // Get current date and yesterday's date for log file names
        LocalDate today = LocalDate.now();
        LocalDate yesterday = today.minusDays(1);
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern(dateFormat);

        LinkedHashSet<Path> files = new LinkedHashSet<>();
        if (currentFile != null) {
            files.add(Paths.get(currentFile).toAbsolutePath().normalize());
        }
        String datePatternPlaceholder = "%d{" + dateFormat + "}";
        for (LocalDate date : new LocalDate[]{today, yesterday}) {
            Path datedPattern = Paths.get(logFilePattern.replace(datePatternPlaceholder, date.format(formatter)));
            if (!datedPattern.getFileName().toString().contains("%i")) {
                files.add(datedPattern.toAbsolutePath().normalize());
                continue;
            }
            Path directory = datedPattern.toAbsolutePath().getParent();
            if (!Files.exists(directory)) {
                continue;
            }
            Pattern name = Pattern.compile(Pattern.quote(datedPattern.getFileName().toString())
                    .replace("%i", "\\E([0-9]{1,9})\\Q"));
            try (var entries = Files.list(directory)) {
                entries.filter(Files::isRegularFile)
                        .map(path -> Map.entry(path, name.matcher(path.getFileName().toString())))
                        .filter(entry -> entry.getValue().matches())
                        .sorted(Comparator.comparingInt(
                                (Map.Entry<Path, Matcher> entry) -> Integer.parseInt(entry.getValue().group(1))).reversed())
                        .forEach(entry -> files.add(entry.getKey()));
            } catch (IOException e) {
                throw new LogsSearchException("Could not inspect rolled log files", e);
            }
        }
        for (Path file : files) {
            if (!searchLogFile(file.toString(), query, results)) {
                log.info("Logs search cut at {} lines", results.lines);
                return results.text.append("... results cut at ").append(results.lines)
                        .append(" lines; narrow the query\n").toString();
            }
        }
        log.debug("Logs search completed: matches={}", results.lines);
        return results.text.toString();
    }

    /**
     * Gets the log file pattern from log4j2 configuration by examining appenders.
     *
     * @return The log file pattern (e.g., "/var/log/robin-%d{yyyyMMdd}.log") or null if not found.
     */
    private String getLogFilePatternFromLog4j2() {
        RollingFileAppender appender = getRollingFileAppender();
        return appender != null ? appender.getFilePattern() : null;
    }

    private RollingFileAppender getRollingFileAppender() {
        try {
            Configuration config = context.getConfiguration();
            
            // Iterate through all appenders to find a RollingFileAppender
            for (Map.Entry<String, Appender> entry : config.getAppenders().entrySet()) {
                Appender appender = entry.getValue();
                if (appender instanceof RollingFileAppender) {
                    RollingFileAppender rollingFileAppender = (RollingFileAppender) appender;
                    String filePattern = rollingFileAppender.getFilePattern();
                    if (filePattern != null && !filePattern.isBlank()) {
                        log.debug("Found log file pattern from appender '{}': {}", entry.getKey(), filePattern);
                        return rollingFileAppender;
                    }
                }
            }
            log.warn("No RollingFileAppender found in log4j2 configuration");
        } catch (Exception e) {
            log.error("Error reading log4j2 configuration: {}", e.getMessage(), e);
        }
        return null;
    }

    /**
     * Extracts the date format from a log4j2 file pattern.
     * <p>For example, extracts "yyyyMMdd" from "/var/log/robin-%d{yyyyMMdd}.log"
     *
     * @param filePattern The log file pattern from log4j2 configuration.
     * @return The date format string (e.g., "yyyyMMdd") or null if not found.
     */
    private String extractDateFormatFromPattern(String filePattern) {
        if (filePattern == null || filePattern.isBlank()) {
            return null;
        }
        
        // Look for %d{...} pattern
        int startIndex = filePattern.indexOf("%d{");
        if (startIndex == -1) {
            log.debug("No date pattern found in file pattern: {}", filePattern);
            return null;
        }
        
        int endIndex = filePattern.indexOf("}", startIndex);
        if (endIndex == -1) {
            log.debug("Malformed date pattern in file pattern: {}", filePattern);
            return null;
        }
        
        String dateFormat = filePattern.substring(startIndex + 3, endIndex);
        log.debug("Extracted date format '{}' from pattern '{}'", dateFormat, filePattern);
        return dateFormat;
    }

    /**
     * Searches a log file for lines matching the query string.
     *
     * @param logFilePath Path to the log file.
     * @param query Query string to search for.
     * @param results Matching lines found so far.
     * @return False when the results are full and the search is to stop.
     */
    private boolean searchLogFile(String logFilePath, String query, Results results) throws LogsSearchException {
        Path path = Paths.get(logFilePath);
        if (!Files.exists(path)) {
            log.debug("Log file does not exist: {}", logFilePath);
            return true;
        }

        // The newest matches of a file are its last, so those are the ones kept when it has more than there is room for.
        int roomLines = maxLines - results.lines;
        int roomChars = maxChars - results.text.length();
        ArrayDeque<String> kept = new ArrayDeque<>();
        int keptChars = 0;
        boolean cut = false;
        try (InputStream file = Files.newInputStream(path);
             InputStream decoded = path.toString().endsWith(".gz") ? new GZIPInputStream(file) : file;
             Reader reader = new InputStreamReader(decoded, StandardCharsets.UTF_8)) {
            LineReader lines = new LineReader(reader, MAX_LINE_CHARS);
            String line;
            while ((line = lines.next()) != null) {
                if (line.contains(query)) {
                    kept.addLast(line);
                    keptChars += line.length() + 1;
                    while (!kept.isEmpty() && (kept.size() > roomLines || keptChars > roomChars)) {
                        keptChars -= kept.removeFirst().length() + 1;
                        cut = true;
                    }
                }
            }
            kept.forEach(results::add);
            log.debug("Searched log file: {}, found {} matches", logFilePath, kept.size());
        } catch (IOException e) {
            log.error("Error reading log file {}: {}", logFilePath, e.getMessage());
            throw new LogsSearchException("Could not read log file: " + logFilePath, e);
        }
        return !cut;
    }

    /**
     * Reads lines of at most a number of characters, dropping the rest of a longer one.
     */
    static final class LineReader {
        private final Reader reader;
        private final int maxChars;
        private final char[] buffer = new char[8192];
        private final StringBuilder line = new StringBuilder();
        private int position;
        private int length;

        LineReader(Reader reader, int maxChars) {
            this.reader = reader;
            this.maxChars = maxChars;
        }

        /**
         * Reads the next line, without its line ending.
         *
         * @return Line, or null at the end.
         * @throws IOException If reading fails.
         */
        String next() throws IOException {
            line.setLength(0);
            boolean any = false;
            while (true) {
                if (position == length) {
                    length = reader.read(buffer);
                    position = 0;
                    if (length <= 0) {
                        length = 0;
                        return any ? line.toString() : null;
                    }
                }
                any = true;
                char c = buffer[position++];
                if (c == '\n') {
                    int end = line.length();
                    if (end > 0 && line.charAt(end - 1) == '\r') {
                        line.setLength(end - 1);
                    }
                    return line.toString();
                }
                if (line.length() < maxChars) {
                    line.append(c);
                }
            }
        }
    }

    /**
     * Matching lines found, within the caps.
     */
    private final class Results {
        private final StringBuilder text = new StringBuilder();
        private int lines;

        /**
         * Adds a matching line.
         *
         * @param line Log line.
         * @return False when the line would go over a cap, and was not added.
         */
        boolean add(String line) {
            if (lines >= maxLines || text.length() + line.length() + 1 > maxChars) {
                return false;
            }
            text.append(line).append('\n');
            lines++;
            return true;
        }
    }

    /**
     * Exception thrown when log search operations fail.
     */
    public static class LogsSearchException extends Exception {
        public LogsSearchException(String message) {
            super(message);
        }

        public LogsSearchException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
