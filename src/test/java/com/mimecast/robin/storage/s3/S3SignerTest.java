package com.mimecast.robin.storage.s3;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class S3SignerTest {

    /**
     * The "PUT Object" example of the Amazon S3 Signature Version 4 documentation.
     */
    @Test
    void aPutIsSignedAsTheDocumentedExample() {
        String payloadHash = S3Signer.sha256("Welcome to Amazon S3.".getBytes(StandardCharsets.UTF_8));
        assertEquals("44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072", payloadHash);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Host", "examplebucket.s3.amazonaws.com");
        headers.put("Date", "Fri, 24 May 2013 00:00:00 GMT");
        headers.put("x-amz-date", "20130524T000000Z");
        headers.put("x-amz-storage-class", "REDUCED_REDUNDANCY");
        headers.put("x-amz-content-sha256", payloadHash);

        assertEquals("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, "
                        + "SignedHeaders=date;host;x-amz-content-sha256;x-amz-date;x-amz-storage-class, "
                        + "Signature=98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd",
                S3Signer.authorization("PUT", S3Signer.encodePath("/test$file.text"), headers, payloadHash,
                        "us-east-1", "AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"));
    }

    @Test
    void aPathKeepsItsSlashesAndEncodesTheRest() {
        assertEquals("/mail/2026/12/31/a-b_c.1~x.eml", S3Signer.encodePath("/mail/2026/12/31/a-b_c.1~x.eml"));
        assertEquals("/a%20b/%C3%A9%2B%3D%24", S3Signer.encodePath("/a b/é+=$"));
    }

    @Test
    void theTimestampIsInUtc() {
        assertEquals("20261231T230501Z",
                S3Signer.timestamp(ZonedDateTime.of(2027, 1, 1, 0, 5, 1, 0, ZoneId.of("+01:00"))));
    }
}
