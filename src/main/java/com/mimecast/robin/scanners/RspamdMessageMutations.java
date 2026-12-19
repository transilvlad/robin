package com.mimecast.robin.scanners;

import com.mimecast.robin.mime.headers.MimeHeader;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.RefCountedFileMessageSource;
import com.mimecast.robin.smtp.io.LineInputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Applies trusted scanner header changes without reserializing signed MIME bodies.
 */
public final class RspamdMessageMutations {
    private record Header(String name, byte[] raw) {
    }

    private record Addition(String name, String value, int order) {
    }

    private RspamdMessageMutations() {
    }

    /**
     * Selects existing headers to remove by lower-case name and value.
     */
    @FunctionalInterface
    public interface Removal {
        boolean test(String name, String value);
    }

    public static boolean apply(MessageEnvelope envelope, Map<String, Object> result) throws IOException {
        return apply(envelope, result, List.of(), (name, value) -> false);
    }

    /**
     * Applies the scanner's changes and Robin's own headers in one rewrite of the header block.
     *
     * @param envelope Envelope whose message is rewritten.
     * @param result   Scanner result; may be empty.
     * @param prepend  Name and value pairs to prepend, in order.
     * @param removal  Selects existing headers to remove before prepending.
     * @return Whether a fresh DKIM signature was added.
     * @throws IOException When the message cannot be read or a change is not valid.
     */
    public static boolean apply(MessageEnvelope envelope, Map<String, Object> result,
                                List<String[]> prepend, Removal removal) throws IOException {
        return apply(envelope, result, prepend, removal, false);
    }

    /**
     * Applies scanner and trusted headers, optionally rewriting the header block even when no
     * headers are being added so that untrusted headers can still be removed.
     *
     * @param envelope              Envelope whose message is rewritten.
     * @param result                Scanner result; may be empty.
     * @param prepend               Name and value pairs to prepend, in order.
     * @param removal               Selects existing headers to remove before prepending.
     * @param rewriteWhenEmpty      Whether to inspect and rewrite headers when no additions exist.
     * @return Whether a fresh DKIM signature was added.
     * @throws IOException When the message cannot be read or a change is not valid.
     */
    public static boolean apply(MessageEnvelope envelope, Map<String, Object> result,
                                List<String[]> prepend, Removal removal, boolean rewriteWhenEmpty)
            throws IOException {
        Map<?, ?> milter = result.get("milter") instanceof Map<?, ?> value ? value : Map.of();
        for (String unsupported : List.of("change_from", "add_rcpt", "del_rcpt")) {
            if (milter.containsKey(unsupported)) {
                throw new IOException("Rspamd requested unsupported envelope mutation");
            }
        }
        List<Addition> additions = new ArrayList<>();
        if (milter.get("add_headers") instanceof Map<?, ?> headers) {
            for (var entry : headers.entrySet()) {
                add(additions, entry.getKey().toString(), entry.getValue());
            }
        }
        Object signature = result.get("dkim-signature");
        if (signature instanceof String value) {
            add(additions, "DKIM-Signature", value);
        }
        if ("rewrite subject".equals(result.get("action"))) {
            if (!(result.get("subject") instanceof String subject)) {
                throw new IOException("Rspamd subject rewrite has no subject");
            }
            add(additions, "Subject", subject);
        }
        if ("add header".equals(result.get("action"))
                && additions.stream().noneMatch(header -> header.name().equalsIgnoreCase("X-Spam"))) {
            add(additions, "X-Spam", "Yes");
        }
        Map<?, ?> removals = milter.get("remove_headers") instanceof Map<?, ?> value ? value : Map.of();
        List<Addition> own = new ArrayList<>();
        for (int i = 0; i < prepend.size(); i++) {
            // Order i keeps them in the given order at the top of the header block.
            add(own, prepend.get(i)[0], Map.of("value", prepend.get(i)[1], "order", i));
        }
        if (additions.isEmpty() && removals.isEmpty() && own.isEmpty() && !rewriteWhenEmpty) {
            return false;
        }
        boolean signed = additions.stream().anyMatch(header ->
                header.name().equalsIgnoreCase("DKIM-Signature") && !header.value().isBlank());
        rewrite(envelope, headers -> {
            for (var entry : removals.entrySet()) {
                String name = entry.getKey().toString();
                validateName(name);
                if (!(entry.getValue() instanceof Number index)) {
                    throw new IOException("Invalid Rspamd header removal");
                }
                remove(headers, name, index.intValue());
            }
            if ("rewrite subject".equals(result.get("action"))) {
                remove(headers, "Subject", 0);
            }
            insert(headers, additions);
            headers.removeIf(header -> {
                String text = new String(header.raw(), StandardCharsets.ISO_8859_1);
                return removal.test(header.name(), text.substring(text.indexOf(':') + 1).replaceAll("\\r?\\n$", "").trim());
            });
            insert(headers, own);
            return true;
        });
        return signed;
    }

    /**
     * Removes untrusted external scanner headers and prepends the scanner's authorized values,
     * without invalidating existing message signatures.
     *
     * @param envelope Envelope whose message is rewritten.
     * @param strip    Lower-case header names to remove even when no value replaces them.
     * @param headers  Name and value pairs to prepend; their names are also removed first.
     * @throws IOException When a change would affect a signed header or the rewrite fails.
     */
    public static void applyExternalHeaders(MessageEnvelope envelope, Set<String> strip, List<String[]> headers)
            throws IOException {
        Set<String> added = new HashSet<>();
        List<Addition> own = new ArrayList<>();
        for (int i = 0; i < headers.size(); i++) {
            String name = headers.get(i)[0];
            String value = headers.get(i)[1];
            added.add(name.toLowerCase(Locale.ROOT));
            // The protocol allows empty and space-only values, which Rspamd additions reject.
            if (value.matches(" *")) {
                validateName(name);
                own.add(new Addition(name, value, i));
            } else {
                add(own, name, Map.of("value", value, "order", i));
            }
        }
        Set<String> removed = new HashSet<>(added);
        strip.forEach(name -> removed.add(name.toLowerCase(Locale.ROOT)));
        if (removed.isEmpty()) {
            return;
        }
        rewrite(envelope, existing -> {
            // Stripping an absent header changes nothing, so only present or added names are protected.
            Set<String> touched = new HashSet<>(added);
            existing.stream().map(Header::name).filter(removed::contains).forEach(touched::add);
            if (touched.isEmpty()) {
                return false;
            }
            protectSignedHeaders(existing, touched);
            existing.removeIf(header -> removed.contains(header.name()));
            insert(existing, own);
            return true;
        });
    }

    private static void protectSignedHeaders(List<Header> headers, Set<String> names) throws IOException {
        for (Header header : headers) {
            if (!header.name().equals("dkim-signature") && !header.name().equals("arc-message-signature")) {
                continue;
            }
            String value = new String(header.raw(), StandardCharsets.ISO_8859_1);
            value = value.substring(value.indexOf(':') + 1);
            for (String tag : value.split(";")) {
                String[] pair = tag.split("=", 2);
                if (pair.length != 2 || !pair[0].trim().equalsIgnoreCase("h")) {
                    continue;
                }
                for (String name : pair[1].split(":")) {
                    if (names.contains(name.trim().toLowerCase(Locale.ROOT))) {
                        throw new IOException("External scanner header would invalidate a message signature");
                    }
                }
            }
        }
    }

    @FunctionalInterface
    private interface HeaderEdit {
        /**
         * @return Whether the headers changed; false leaves the current message source in place.
         */
        boolean apply(List<Header> headers) throws IOException;
    }

    private static void insert(List<Header> headers, List<Addition> additions) {
        for (Addition addition : additions) {
            byte[] bytes = (addition.name() + ": " + addition.value() + "\r\n")
                    .getBytes(StandardCharsets.UTF_8);
            int index = addition.order() < 0 ? headers.size() : Math.min(addition.order(), headers.size());
            headers.add(index, new Header(addition.name(), bytes));
        }
    }

    private static void rewrite(MessageEnvelope envelope, HeaderEdit edit) throws IOException {
        Path destination = envelope.getFile() == null ? Path.of(System.getProperty("java.io.tmpdir"))
                : Path.of(envelope.getFile()).toAbsolutePath().getParent();
        Files.createDirectories(destination);
        Path rewritten = Files.createTempFile(destination, "rspamd-", ".eml");
        boolean published = false;
        try {
            try (LineInputStream input = new LineInputStream(envelope.openMessageStream(), 8192);
                 var output = Files.newOutputStream(rewritten)) {
                List<Header> headers = readHeaders(input);
                if (!edit.apply(headers)) {
                    return;
                }
                for (Header header : headers) {
                    output.write(header.raw());
                }
                output.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                input.transferTo(output);
            }
            var oldSource = envelope.getMessageSource();
            envelope.setMessageSource(new RefCountedFileMessageSource(rewritten));
            published = true;
            if (oldSource != null) {
                oldSource.release();
            }
        } finally {
            if (!published) {
                Files.deleteIfExists(rewritten);
            }
        }
    }

    private static void add(List<Addition> additions, String name, Object entry) throws IOException {
        validateName(name);
        if (entry instanceof List<?> entries) {
            for (Object value : entries) {
                add(additions, name, value);
            }
            return;
        }
        Object raw = entry instanceof Map<?, ?> header ? header.get("value") : entry;
        if (!(raw instanceof String value) || value.isBlank()) {
            throw new IOException("Invalid Rspamd header value");
        }
        String normalized = value.replace("\r\n", "\n");
        if (normalized.contains("\r") || normalized.indexOf('\0') >= 0
                || normalized.matches("(?s).*\\n(?![ \\t]).*")) {
            throw new IOException("Invalid Rspamd header folding");
        }
        int order = entry instanceof Map<?, ?> header && header.get("order") instanceof Number number
                ? number.intValue() : 0;
        additions.add(new Addition(name, normalized.replace("\n", "\r\n"), order));
    }

    private static void validateName(String name) throws IOException {
        if (!MimeHeader.isValidName(name) || name.equalsIgnoreCase("From") || name.equalsIgnoreCase("Sender")) {
            throw new IOException("Unsupported Rspamd header mutation");
        }
    }

    private static List<Header> readHeaders(LineInputStream input) throws IOException {
        List<Header> headers = new ArrayList<>();
        ByteArrayOutputStream current = new ByteArrayOutputStream();
        String name = null;
        int length = 0;
        byte[] line;
        while ((line = input.readLine()) != null) {
            length += line.length;
            if (length > 1024 * 1024) {
                throw new IOException("Message headers exceed scanner rewrite limit");
            }
            String text = new String(line, StandardCharsets.ISO_8859_1);
            if (text.equals("\r\n") || text.equals("\n")) {
                if (name != null) headers.add(new Header(name, current.toByteArray()));
                return headers;
            }
            if (line[0] != ' ' && line[0] != '\t') {
                if (name != null) headers.add(new Header(name, current.toByteArray()));
                current.reset();
                int colon = text.indexOf(':');
                // Obsolete syntax allows whitespace before the colon; readers still treat it as the same field.
                name = colon < 1 ? "" : text.substring(0, colon).strip().toLowerCase(Locale.ROOT);
                if (name.isEmpty()) throw new IOException("Malformed message header");
            } else if (name == null) {
                throw new IOException("Header continuation has no field");
            }
            current.write(line);
        }
        throw new IOException("Message has no header/body boundary");
    }

    private static void remove(List<Header> headers, String name, int order) {
        List<Header> matching = headers.stream().filter(header -> header.name().equalsIgnoreCase(name)).toList();
        if (order == 0) {
            headers.removeAll(matching);
        } else {
            int index = order > 0 ? order - 1 : matching.size() + order;
            if (index >= 0 && index < matching.size()) {
                headers.remove(matching.get(index));
            }
        }
    }
}
