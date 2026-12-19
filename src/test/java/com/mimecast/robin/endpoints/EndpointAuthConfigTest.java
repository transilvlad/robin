package com.mimecast.robin.endpoints;

import com.mimecast.robin.config.server.EndpointConfig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EndpointAuthConfigTest {

    @Test
    void authValueIsMissingOnlyWhenAuthIsAskedFor() {
        assertTrue(new EndpointConfig(Map.of("authType", "basic", "authValue", " ")).isAuthValueMissing());
        assertTrue(new EndpointConfig(Map.of("authType", "bearer")).isAuthValueMissing());
        assertFalse(new EndpointConfig(Map.of("authType", "basic", "authValue", "admin:secret")).isAuthValueMissing());
        assertFalse(new EndpointConfig(Map.of("authType", "none")).isAuthValueMissing());
        assertFalse(new EndpointConfig(Map.of()).isAuthValueMissing());
    }

    @Test
    void anEndpointAskingForAuthWithoutAValueDoesNotStart() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        ApiEndpoint endpoint = new ApiEndpoint();

        IOException e = assertThrows(IOException.class, () -> endpoint.start(new EndpointConfig(
                Map.of("port", port, "authType", "basic", "authValue", ""))));

        assertTrue(e.getMessage().contains("authValue is blank"), e.getMessage());
        assertNull(endpoint.server);
        try (ServerSocket socket = new ServerSocket(port)) {
            assertEquals(port, socket.getLocalPort());
        }
    }
}
