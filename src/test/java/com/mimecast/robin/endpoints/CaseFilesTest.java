package com.mimecast.robin.endpoints;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CaseFilesTest {

    @TempDir
    Path allowed;

    private static Map<String, Object> envelopeWith(String key, String value) {
        return Map.of("envelopes", List.of(Map.of("mail", "tony@example.com", key, value)));
    }

    @Test
    void noLocalFileMayBeNamedWithoutACaseFilesPath() {
        assertNotNull(CaseFiles.refusal(envelopeWith("file", "/etc/passwd"), null));
        assertNotNull(CaseFiles.refusal(envelopeWith("folder", "src/test/resources"), null));
        assertNotNull(CaseFiles.refusal(Map.of("envelopes", List.of(Map.of("mime", Map.of("parts",
                List.of(Map.of("pdf", Map.of("image", "secret.png"))))))), null));
        assertNotNull(CaseFiles.refusal(Map.of("assertions", Map.of("external", List.of(Map.of("type", "request",
                "request", Map.of("files", List.of(Map.of("name", "a", "value", "/etc/shadow"))))))), null));

        assertNull(CaseFiles.refusal(Map.of("envelopes", List.of(Map.of("subject", "Hi", "message", "Hello"))), null));
    }

    @Test
    void anImapFolderIsAMailboxNotAFile() {
        assertNull(CaseFiles.refusal(Map.of("assertions", Map.of("external",
                List.of(Map.of("type", "imap", "folder", "INBOX")))), null));
    }

    @Test
    void onlyAnImapAssertionNamesAMailbox() {
        // An envelope reads its folder as a local one whatever type it claims.
        assertNotNull(CaseFiles.refusal(Map.of("envelopes", List.of(Map.of("type", "imap",
                "mail", "tony@example.com", "folder", "/var/mail/example.com/pepper/new"))), null));
        assertNotNull(CaseFiles.refusal(Map.of("type", "imap", "folder", "/var/mail/example.com/pepper/new"), null));
        assertNull(CaseFiles.refusal(Map.of("envelopes", List.of(Map.of("mail", "tony@example.com", "message", "Hello",
                "assertions", Map.of("external", List.of(Map.of("type", "imap", "folder", "INBOX")))))), null));
        assertNotNull(CaseFiles.refusal(Map.of("assertions", Map.of("external",
                List.of(Map.of("type", "imap", "folder", "INBOX", "file", "/etc/passwd")))), null));
    }

    @Test
    void filesMustBeUnderTheCaseFilesPath() throws IOException {
        Path message = Files.writeString(allowed.resolve("message.eml"), "Subject: Hi\r\n\r\nHello");

        assertNull(CaseFiles.refusal(envelopeWith("file", message.toString()), allowed));
        assertNotNull(CaseFiles.refusal(envelopeWith("file", allowed.resolve("../outside.eml").toString()), allowed));
        // A link named before the .. would be followed first, to a parent that is not the one the path reads as.
        assertNotNull(CaseFiles.refusal(envelopeWith("file", allowed + "/link/../message.eml"), allowed));
        assertNotNull(CaseFiles.refusal(envelopeWith("file", "pom.xml"), allowed));
        assertNotNull(CaseFiles.refusal(envelopeWith("file", allowed + "/{$secretPath}"), allowed));
        // Function magic is expanded after the check as well, and an unknown function leaves the value as it is.
        assertNotNull(CaseFiles.refusal(envelopeWith("file", allowed + "/{x$secretPath}/passwd"), allowed));
        assertNotNull(CaseFiles.refusal(envelopeWith("file", allowed + "/{replace(a|b)$secretPath}"), allowed));
        assertNotNull(CaseFiles.refusal(envelopeWith("file", allowed + "/{$secretPath[0][name]}"), allowed));
    }
}
