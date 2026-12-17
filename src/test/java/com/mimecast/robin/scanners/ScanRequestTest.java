package com.mimecast.robin.scanners;

import com.google.gson.JsonObject;
import com.mimecast.robin.smtp.InMemoryMessageSource;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ScanRequestTest {
    @Test
    void streamsCanonicalBase64WithExactLength() throws Exception {
        String requestId = UUID.randomUUID().toString();
        for (int size = 0; size <= 4; size++) {
            byte[] message = new byte[size];
            for (int i = 0; i < size; i++) {
                message[i] = (byte) (250 + i);
            }
            JsonObject fields = new JsonObject();
            fields.addProperty("request_id", requestId);
            fields.addProperty("mode", "inline");
            ScanRequest request = new ScanRequest("id-<1>", new InMemoryMessageSource(message), fields);

            assertNull(request.getMessageSha256(), "Not written yet");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            request.writeTo(body);
            assertEquals(request.getContentLength(), body.size());
            assertEquals(HexFormat.of().formatHex(ScannerDeliveryMetadata.sha256().digest(message)),
                    request.getMessageSha256(), "Hashed as it is written");

            JsonObject json = request.toJson();
            assertEquals(requestId, json.get("request_id").getAsString());
            assertEquals("inline", json.get("mode").getAsString());
            assertEquals("id-<1>", json.getAsJsonObject("message").get("id").getAsString());
            assertEquals(Base64.getEncoder().encodeToString(message),
                    json.getAsJsonObject("message").get("mime_base64").getAsString());
        }
    }
}
