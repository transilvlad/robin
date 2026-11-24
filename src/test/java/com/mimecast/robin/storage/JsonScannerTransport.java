package com.mimecast.robin.storage;

import com.google.gson.JsonObject;
import com.mimecast.robin.config.server.ScannerConfig.Stage;
import com.mimecast.robin.scanners.ExternalScannerClient;

import java.io.IOException;

/**
 * Test transport that receives each scan request as materialized JSON.
 */
@FunctionalInterface
interface JsonScannerTransport {
    JsonObject scan(Stage stage, JsonObject request) throws IOException;

    static ExternalScannerClient.Transport of(JsonScannerTransport transport) {
        return (stage, request) -> transport.scan(stage, request.toJson());
    }
}
