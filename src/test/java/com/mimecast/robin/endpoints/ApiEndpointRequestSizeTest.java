package com.mimecast.robin.endpoints;

import com.mimecast.robin.config.server.EndpointConfig;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiEndpointRequestSizeTest {

    @Test
    void theDefaultFitsAMessageAtTheSmtpSizeLimitEncodedInJson() {
        EndpointConfig config = new EndpointConfig(Map.of());

        assertEquals(EndpointConfig.DEFAULT_MAX_REQUEST_BYTES, ApiEndpoint.maxRequestBytes(config, 10242400));
        assertEquals(EndpointConfig.DEFAULT_MAX_REQUEST_BYTES, ApiEndpoint.maxRequestBytes(config, 0));
        assertEquals(52428800L / 3 * 4 + 4 + ApiEndpoint.REQUEST_FRAMING_BYTES,
                ApiEndpoint.maxRequestBytes(config, 52428800L));
    }

    @Test
    void aConfiguredLimitIsKept() {
        EndpointConfig config = new EndpointConfig(Map.of("maxRequestBytes", 2048));

        assertEquals(2048, ApiEndpoint.maxRequestBytes(config, 52428800L));
    }
}
