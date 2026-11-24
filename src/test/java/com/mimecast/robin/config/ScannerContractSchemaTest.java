package com.mimecast.robin.config;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScannerContractSchemaTest {
    private static final Path SCHEMA = Path.of("src/main/resources/schema/scanner.schema.json");
    private static final Path DOCUMENTATION = Path.of("doc/features/scanner-protocol.md");
    private static final Pattern JSON_BLOCK = Pattern.compile("(?s)```json\\R(.*?)\\R```");
    private static final Gson GSON = new Gson();
    private static final TypeToken<Map<String, Object>> MAP_TYPE = new TypeToken<>() {};

    @Test
    void documentedRequestsAndResponsesMatchSchema() throws IOException {
        var validator = validator();
        List<JsonObject> examples = examples();
        assertFalse(examples.isEmpty());

        JsonObject request = examples.stream().filter(value -> value.has("message")).findFirst().orElseThrow();
        String requestId = request.get("request_id").getAsString();
        String encoded = request.getAsJsonObject("message").get("mime_base64").getAsString();
        byte[] message = Base64.getDecoder().decode(encoded);
        assertEquals(encoded, Base64.getEncoder().encodeToString(message));
        assertTrue(new String(message, StandardCharsets.US_ASCII).contains("\r\n\r\n"));

        Set<String> states = examples.stream().filter(value -> value.has("state"))
                .map(value -> value.get("state").getAsString()).collect(Collectors.toSet());
        assertTrue(states.containsAll(Set.of("queued", "completed", "failed")));
        for (JsonObject example : examples) {
            assertEquals(requestId, example.get("request_id").getAsString());
            List<String> errors = validator.validate(asMap(example));
            assertTrue(errors.isEmpty(), errors.toString());
        }
    }

    @Test
    void rejectsInvalidRequests() throws IOException {
        var validator = validator();
        JsonObject request = exampleWith("message");

        JsonObject invalidId = request.deepCopy();
        invalidId.addProperty("request_id", "not-a-uuid");
        assertRejected(validator, invalidId);

        JsonObject trailingNewline = request.deepCopy();
        trailingNewline.addProperty("request_id", request.get("request_id").getAsString() + "\n");
        assertRejected(validator, trailingNewline);

        JsonObject noRecipients = request.deepCopy();
        noRecipients.getAsJsonObject("envelope").add("recipients", new JsonArray());
        assertRejected(validator, noRecipients);

        JsonObject invalidMime = request.deepCopy();
        invalidMime.getAsJsonObject("message").addProperty("mime_base64", "not base64!");
        assertRejected(validator, invalidMime);

        JsonObject nonCanonicalMime = request.deepCopy();
        nonCanonicalMime.getAsJsonObject("message").addProperty("mime_base64", "Zh==");
        assertRejected(validator, nonCanonicalMime);
    }

    @Test
    void acceptsNullReversePathAndEarlierFailure() throws IOException {
        var validator = validator();
        JsonObject request = exampleWith("message");
        request.addProperty("mode", "inline");
        request.getAsJsonObject("envelope").addProperty("mail_from", "");
        request.getAsJsonObject("envelope").addProperty("direction", "outbound");
        request.remove("connection");
        JsonObject previousFailure = new JsonObject();
        previousFailure.addProperty("stage_id", "basic");
        previousFailure.addProperty("state", "failed");
        JsonArray previous = new JsonArray();
        previous.add(previousFailure);
        request.add("previous_results", previous);
        List<String> errors = validator.validate(asMap(request));
        assertTrue(errors.isEmpty(), errors.toString());

        previousFailure.add("result", exampleWithState("completed").get("result"));
        assertRejected(validator, request);
    }

    @Test
    void validatesLargeEncodedMessages() throws IOException {
        var validator = validator();
        JsonObject request = exampleWith("message");
        byte[] content = new byte[256 * 1024];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) i;
        }
        String encoded = Base64.getEncoder().encodeToString(content);
        request.getAsJsonObject("message").addProperty("mime_base64", encoded);
        List<String> errors = validator.validate(asMap(request));
        assertTrue(errors.isEmpty(), errors.toString());

        request.getAsJsonObject("message").addProperty("mime_base64", encoded + "!");
        assertRejected(validator, request);
    }

    @Test
    void rejectsInvalidResultsAndStateCombinations() throws IOException {
        var validator = validator();
        JsonObject completed = exampleWithState("completed");

        JsonObject missingResult = completed.deepCopy();
        missingResult.remove("result");
        assertRejected(validator, missingResult);

        JsonObject pendingWithResult = completed.deepCopy();
        pendingWithResult.addProperty("state", "queued");
        assertRejected(validator, pendingWithResult);

        JsonObject invalidRecommendation = completed.deepCopy();
        invalidRecommendation.getAsJsonObject("result").addProperty("recommendation", "deliver");
        assertRejected(validator, invalidRecommendation);

        JsonObject invalidConfidence = completed.deepCopy();
        invalidConfidence.getAsJsonObject("result").addProperty("confidence", 1.01);
        assertRejected(validator, invalidConfidence);

        JsonObject invalidExpiry = completed.deepCopy();
        invalidExpiry.addProperty("expires_at", -1);
        assertRejected(validator, invalidExpiry);

        JsonObject unexpectedUrl = completed.deepCopy();
        unexpectedUrl.addProperty("status_url", "https://example.net/status");
        assertRejected(validator, unexpectedUrl);

        JsonObject injectedHeader = completed.deepCopy();
        injectedHeader.getAsJsonObject("result").getAsJsonArray("headers").get(0)
                .getAsJsonObject().addProperty("value", "value\r\nInjected: true");
        assertRejected(validator, injectedHeader);

        JsonObject trailingNewline = completed.deepCopy();
        trailingNewline.getAsJsonObject("result").getAsJsonArray("headers").get(0)
                .getAsJsonObject().addProperty("value", "value\n");
        assertRejected(validator, trailingNewline);

        JsonObject failedWithoutError = exampleWithState("failed");
        failedWithoutError.remove("error");
        assertRejected(validator, failedWithoutError);
    }

    private static void assertRejected(CaseFilesSchemaTest.SchemaValidator validator, JsonObject value) {
        assertFalse(validator.validate(asMap(value)).isEmpty(), value.toString());
    }

    private static JsonObject exampleWith(String key) throws IOException {
        return examples().stream().filter(value -> value.has(key)).findFirst().orElseThrow();
    }

    private static JsonObject exampleWithState(String state) throws IOException {
        return examples().stream().filter(value -> value.has("state")
                && state.equals(value.get("state").getAsString())).findFirst().orElseThrow();
    }

    private static List<JsonObject> examples() throws IOException {
        Matcher matcher = JSON_BLOCK.matcher(Files.readString(DOCUMENTATION, StandardCharsets.UTF_8));
        List<JsonObject> values = new ArrayList<>();
        while (matcher.find()) {
            values.add(JsonParser.parseString(matcher.group(1)).getAsJsonObject());
        }
        return values;
    }

    private static CaseFilesSchemaTest.SchemaValidator validator() throws IOException {
        return new CaseFilesSchemaTest.SchemaValidator(
                GSON.fromJson(Files.readString(SCHEMA, StandardCharsets.UTF_8), MAP_TYPE.getType()));
    }

    private static Map<String, Object> asMap(JsonObject value) {
        return GSON.fromJson(value, MAP_TYPE.getType());
    }
}
