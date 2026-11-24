package com.mimecast.robin.scanners;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Strict JSON and response validation for the scanner protocol.
 */
public final class ScannerProtocol {
    private static final JsonObject SCHEMA = loadSchema();
    private static final Map<String, Pattern> PATTERNS = new ConcurrentHashMap<>();

    private ScannerProtocol() {
    }

    /**
     * Parses one strict JSON object, rejecting duplicate fields, trailing content and deep nesting.
     *
     * @param body JSON text.
     * @return Parsed object.
     * @throws IOException If the text is not a single valid JSON object.
     */
    public static JsonObject parse(String body) throws IOException {
        try (JsonReader reader = new JsonReader(new StringReader(body))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement value = read(reader, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT || !value.isJsonObject()) {
                throw new IOException("Invalid scanner JSON document");
            }
            return value.getAsJsonObject();
        } catch (IllegalStateException | NumberFormatException e) {
            throw new IOException("Invalid scanner JSON document");
        }
    }

    /**
     * Validates an inline scan response against the bundled schema and the active request.
     *
     * @param response  Parsed response body.
     * @param requestId Request identifier the response must echo.
     * @throws IOException If the response is invalid, mismatched, expired or not terminal.
     */
    public static void validateResponse(JsonObject response, String requestId) throws IOException {
        validate(response, SCHEMA.getAsJsonObject("definitions").getAsJsonObject("response"));
        if (!requestId.equals(response.get("request_id").getAsString())) {
            throw new IOException("Scanner response request ID mismatch");
        }
        if (response.get("expires_at").getAsLong() <= Instant.now().getEpochSecond()) {
            throw new IOException("Scanner response has expired");
        }
        if (!response.get("state").getAsString().matches("completed|failed")) {
            throw new IOException("Inline scanner returned a pending result");
        }
    }

    private static JsonObject loadSchema() {
        try (var input = ScannerProtocol.class.getResourceAsStream("/schema/scanner.schema.json")) {
            if (input == null) {
                throw new IOException("Missing scanner protocol schema");
            }
            return parse(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static JsonElement read(JsonReader reader, int depth) throws IOException {
        if (depth > 16) {
            throw new IOException("Scanner JSON nesting limit exceeded");
        }
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                JsonObject object = new JsonObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if (object.has(name)) {
                        throw new IOException("Duplicate scanner JSON field");
                    }
                    object.add(name, read(reader, depth + 1));
                }
                reader.endObject();
                yield object;
            }
            case BEGIN_ARRAY -> {
                JsonArray array = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) {
                    array.add(read(reader, depth + 1));
                }
                reader.endArray();
                yield array;
            }
            case STRING -> new JsonPrimitive(reader.nextString());
            case NUMBER -> new JsonPrimitive(new BigDecimal(reader.nextString()));
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NULL -> {
                reader.nextNull();
                yield JsonNull.INSTANCE;
            }
            default -> throw new IOException("Invalid scanner JSON value");
        };
    }

    // This validator implements the keywords used by the bundled, fixed protocol schema.
    private static void validate(JsonElement value, JsonObject schema) throws IOException {
        if (schema.has("$ref")) {
            String name = schema.get("$ref").getAsString().substring("#/definitions/".length());
            validate(value, SCHEMA.getAsJsonObject("definitions").getAsJsonObject(name));
            return;
        }
        if (schema.has("oneOf")) {
            int matches = 0;
            for (JsonElement option : schema.getAsJsonArray("oneOf")) {
                try {
                    validate(value, option.getAsJsonObject());
                    matches++;
                } catch (IOException ignored) {
                    // Each alternative is tested; exactly one must satisfy the protocol.
                }
            }
            require(matches == 1);
        }
        if (schema.has("type")) {
            boolean valid = switch (schema.get("type").getAsString()) {
                case "object" -> value.isJsonObject();
                case "array" -> value.isJsonArray();
                case "string" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
                case "boolean" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
                case "number" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber();
                case "integer" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                        && value.getAsBigDecimal().stripTrailingZeros().scale() <= 0;
                default -> false;
            };
            require(valid);
        }
        if (schema.has("enum")) {
            boolean found = false;
            for (JsonElement option : schema.getAsJsonArray("enum")) {
                found |= option.equals(value);
            }
            require(found);
        }
        if (value.isJsonObject()) {
            JsonObject object = value.getAsJsonObject();
            if (schema.has("required")) {
                for (JsonElement field : schema.getAsJsonArray("required")) {
                    require(object.has(field.getAsString()));
                }
            }
            JsonObject properties = schema.has("properties") ? schema.getAsJsonObject("properties") : new JsonObject();
            for (var entry : object.entrySet()) {
                if (properties.has(entry.getKey())) {
                    validate(entry.getValue(), properties.getAsJsonObject(entry.getKey()));
                } else {
                    require(!schema.has("additionalProperties") || schema.get("additionalProperties").getAsBoolean());
                }
            }
        } else if (value.isJsonArray()) {
            JsonArray array = value.getAsJsonArray();
            bound(array.size(), schema, "minItems", "maxItems");
            if (schema.has("items")) {
                for (JsonElement element : array) {
                    validate(element, schema.getAsJsonObject("items"));
                }
            }
        } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String text = value.getAsString();
            bound(text.codePointCount(0, text.length()), schema, "minLength", "maxLength");
            if (schema.has("pattern")) {
                require(PATTERNS.computeIfAbsent(schema.get("pattern").getAsString(), Pattern::compile)
                        .matcher(text).find());
            }
        } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            BigDecimal number = value.getAsBigDecimal();
            if (schema.has("minimum")) {
                require(number.compareTo(schema.get("minimum").getAsBigDecimal()) >= 0);
            }
            if (schema.has("maximum")) {
                require(number.compareTo(schema.get("maximum").getAsBigDecimal()) <= 0);
            }
        }
    }

    private static void bound(int value, JsonObject schema, String minimum, String maximum) throws IOException {
        if (schema.has(minimum)) {
            require(value >= schema.get(minimum).getAsInt());
        }
        if (schema.has(maximum)) {
            require(value <= schema.get(maximum).getAsInt());
        }
    }

    private static void require(boolean condition) throws IOException {
        if (!condition) {
            throw new IOException("Invalid scanner response schema");
        }
    }
}
