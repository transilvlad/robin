package com.mimecast.robin.signing;

import org.apache.james.jdkim.DKIMVerifier;
import org.apache.james.jdkim.exceptions.FailException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for NativeDkimSigner.
 * <p>
 * Generates a real RSA-2048 key pair in memory to sign a minimal RFC 5322 email
 * and verify the returned DKIM-Signature header value is structurally correct.
 */
class NativeDkimSignerTest {

    private static final String EMAIL_CONTENT =
            "From: sender@example.com\r\n" +
            "To: rcpt@example.com\r\n" +
            "Subject: Test\r\n" +
            "Date: Thu, 06 Mar 2026 12:00:00 +0000\r\n" +
            "Message-ID: <test@example.com>\r\n" +
            "\r\n" +
            "Test email body.\r\n";

    private NativeDkimSigner signer;
    private File emailFile;
    private String privateKeyBase64;
    private String publicKeyBase64;

    @BeforeEach
    void setUp() throws Exception {
        signer = new NativeDkimSigner();

        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        KeyPair keyPair = keyGen.generateKeyPair();
        privateKeyBase64 = Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded());
        publicKeyBase64 = Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());

        emailFile = File.createTempFile("native-dkim-test-", ".eml");
        Files.writeString(emailFile.toPath(), EMAIL_CONTENT);
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.deleteIfExists(emailFile.toPath());
    }

    @Test
    void testSignProducesValidDkimSignatureValue() throws IOException {
        Optional<String> result = signer.sign(emailFile, "example.com", "default", privateKeyBase64);

        assertTrue(result.isPresent(), "Signing should produce a result");
        String value = result.get();
        assertTrue(value.contains("v=1"), "Signature should contain v=1");
        assertTrue(value.contains("a=rsa-sha256"), "Signature should contain a=rsa-sha256");
        assertTrue(value.contains("d=example.com"), "Signature should contain d=example.com");
        assertTrue(value.contains("s=default"), "Signature should contain s=default");
        assertTrue(value.contains("b="), "Signature should contain b= (signature data)");
    }

    @Test
    void fileAndMemorySigningMatchAcrossBufferBoundaries() throws IOException {
        String email = EMAIL_CONTENT + "long body line\r\n".repeat(1000);
        Files.writeString(emailFile.toPath(), email, StandardCharsets.UTF_8);

        Optional<String> fromFile = signer.sign(emailFile, "example.com", "default", privateKeyBase64);
        Optional<String> fromMemory = signer.sign(email.getBytes(StandardCharsets.UTF_8),
                "example.com", "default", privateKeyBase64);

        assertTrue(fromFile.isPresent());
        assertEquals(fromMemory, fromFile);
    }

    @Test
    void testSignDoesNotIncludeHeaderFieldName() throws IOException {
        Optional<String> result = signer.sign(emailFile, "example.com", "default", privateKeyBase64);

        assertTrue(result.isPresent());
        assertFalse(result.get().startsWith("DKIM-Signature:"),
                "Return value should not include the 'DKIM-Signature:' field name prefix");
    }

    @Test
    void testSignWithDifferentDomainAndSelector() throws IOException {
        Optional<String> result = signer.sign(emailFile, "esp.net", "2024q1", privateKeyBase64);

        assertTrue(result.isPresent());
        assertTrue(result.get().contains("d=esp.net"));
        assertTrue(result.get().contains("s=2024q1"));
    }

    @Test
    void testSignThrowsOnInvalidKey() {
        assertThrows(IOException.class,
                () -> signer.sign(emailFile, "example.com", "default", "not-valid-base64!!!"));
    }

    private DKIMVerifier verifier() {
        return new DKIMVerifier((method, selector, token) -> List.of("v=DKIM1; k=rsa; p=" + publicKeyBase64));
    }

    private String signed(String email) throws IOException {
        return "DKIM-Signature: " + signer.sign(email.getBytes(StandardCharsets.US_ASCII), "example.com", "default",
                privateKeyBase64).orElseThrow() + "\r\n" + email;
    }

    @Test
    void signsContentHeadersAndOversignsFrom() throws Exception {
        String email = "From: sender@example.com\r\nTo: rcpt@example.com\r\nCc: copy@example.com\r\n"
                + "Subject: Test\r\nMIME-Version: 1.0\r\nContent-Type: text/plain\r\n\r\nBody\r\n";
        String message = signed(email);
        assertTrue(message.contains("h=" + NativeDkimSigner.SIGNED_HEADERS + ";"), message);
        assertEquals(1, verifier().verify(new ByteArrayInputStream(
                message.getBytes(StandardCharsets.US_ASCII))).size());

        for (String added : List.of("From: attacker@example.net\r\n", "Reply-To: attacker@example.net\r\n",
                "Content-Type: text/html\r\n")) {
            String tampered = message.replace("\r\n\r\nBody", "\r\n" + added + "\r\nBody");
            assertThrows(FailException.class, () -> verifier().verify(new ByteArrayInputStream(
                    tampered.getBytes(StandardCharsets.US_ASCII))), added);
        }
    }

    @Test
    void refusesKeysShorterThan1024Bits() throws Exception {
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(512);
        String weakKey = Base64.getEncoder().encodeToString(keyGen.generateKeyPair().getPrivate().getEncoded());

        IOException failure = assertThrows(IOException.class,
                () -> signer.sign(emailFile, "example.com", "default", weakKey));
        assertTrue(failure.getMessage().contains("at least " + NativeDkimSigner.MIN_KEY_BITS), failure.getMessage());
    }
}
