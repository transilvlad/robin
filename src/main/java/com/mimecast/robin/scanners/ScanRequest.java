package com.mimecast.robin.scanners;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.mimecast.robin.smtp.MessageSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Scanner protocol request whose MIME is Base64-encoded from the message source while it is written.
 *
 * <p>The message is never held in memory, so its size does not multiply across stages and recipient groups. It is
 * hashed while it is written, so the scan can name the bytes its scanner received without reading them again.
 */
public final class ScanRequest {
    private static final Gson GSON = new Gson();

    private final String requestId;
    private final MessageSource message;
    private final long messageBytes;
    private final byte[] prefix;
    private final byte[] suffix;
    private volatile String messageSha256;

    /**
     * Constructs a new ScanRequest instance.
     *
     * @param messageId Envelope identifier sent as {@code message.id}.
     * @param message   Message whose bytes are sent as {@code message.mime_base64}.
     * @param fields    Remaining request fields, including {@code request_id} and excluding {@code message}.
     * @throws IOException If the message size cannot be read.
     */
    public ScanRequest(String messageId, MessageSource message, JsonObject fields) throws IOException {
        this.requestId = fields.get("request_id").getAsString();
        this.message = message;
        this.messageBytes = message.size();
        this.prefix = ("{\"message\":{\"id\":" + GSON.toJson(messageId) + ",\"mime_base64\":\"")
                .getBytes(StandardCharsets.UTF_8);
        // The remaining fields follow the message object inside the same top-level object.
        this.suffix = ("\"}," + fields.toString().substring(1)).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Gets the request identifier.
     *
     * @return UUID string.
     */
    public String getRequestId() {
        return requestId;
    }

    /**
     * Gets the size of the original message.
     *
     * @return Message size in bytes.
     */
    public long getMessageBytes() {
        return messageBytes;
    }

    /**
     * Gets the hash of the message as last written whole.
     *
     * @return Lowercase hexadecimal SHA-256, or null if the body was not written whole.
     */
    public String getMessageSha256() {
        return messageSha256;
    }

    /**
     * Gets the exact size of the JSON body.
     *
     * @return Body size in bytes.
     */
    public long getContentLength() {
        return prefix.length + 4 * ((messageBytes + 2) / 3) + suffix.length;
    }

    /**
     * Writes the JSON body, streaming the message through a Base64 encoder and hashing it.
     *
     * @param output Destination; left open.
     * @throws IOException If the message cannot be read or the destination fails.
     */
    public void writeTo(OutputStream output) throws IOException {
        output.write(prefix);
        MessageDigest digest = ScannerDeliveryMetadata.sha256();
        try (InputStream input = new DigestInputStream(message.openStream(), digest);
             OutputStream encoder = Base64.getEncoder().wrap(new Unclosed(output))) {
            input.transferTo(encoder);
        }
        output.write(suffix);
        messageSha256 = HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Materializes the complete JSON body, including the encoded message.
     *
     * @return Request JSON.
     * @throws IOException If the message cannot be read.
     */
    public JsonObject toJson() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        writeTo(output);
        return ScannerProtocol.parse(output.toString(StandardCharsets.UTF_8));
    }

    /**
     * Lets the encoder write its final padding without closing the request body.
     */
    private static final class Unclosed extends OutputStream {
        private final OutputStream output;

        private Unclosed(OutputStream output) {
            this.output = output;
        }

        @Override
        public void write(int value) throws IOException {
            output.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            output.write(bytes, offset, length);
        }

        @Override
        public void close() {
            // The request body owns the underlying stream.
        }
    }
}
