package com.mimecast.robin.endpoints;

import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.NoSuchFileException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiEndpointUtilsTest {

    @Test
    void escapedJsonParsesBackToTheSameText() {
        String text = "Path \"C:\\store\"\nline\ttab\u0001 <b>&</b>";
        JsonReader reader = new JsonReader(new StringReader("{\"msg\":\"" + ApiEndpointUtils.escapeJson(text) + "\"}"));
        reader.setStrictness(Strictness.STRICT);

        assertEquals(text, JsonParser.parseReader(reader).getAsJsonObject().get("msg").getAsString());
        assertEquals("", ApiEndpointUtils.escapeJson(null));
    }

    @Test
    void storageFailuresAreToldWithoutTheirDetail() {
        assertEquals("Storage operation failed",
                ApiEndpointUtils.clientErrorMessage(new NoSuchFileException("/var/store/example.com/tony/.Sent")));
        assertEquals("Storage operation failed",
                ApiEndpointUtils.clientErrorMessage(new IOException("Unable to open store", new IOException("/var/db"))));
        assertEquals("Folder not found.", ApiEndpointUtils.clientErrorMessage(new IOException("Folder not found.")));
    }
}
