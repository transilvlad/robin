package com.mimecast.robin.bots;

import com.mimecast.robin.mime.EmailParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ReportExtractionTest {
    private static Object extract(Object bot, String method, String message) throws Exception {
        try (EmailParser parser = new EmailParser(new ByteArrayInputStream(message.getBytes(StandardCharsets.US_ASCII))).parse()) {
            Method extraction = bot.getClass().getDeclaredMethod(method, EmailParser.class);
            extraction.setAccessible(true);
            return extraction.invoke(bot, parser);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"filename=report", "filename*=UTF-8''report", "filename*=UTF-8''caf%C3%A9",
            "filename*=ISO-8859-1''caf%E9", "filename=\"report+name"})
    void reportBotsDispatchSupportedFilenameForms(String prefix) throws Exception {
        String end = prefix.startsWith("filename=\"") ? "\"" : "";
        String header = "Content-Type: application/octet-stream\r\nContent-Disposition: attachment; ";
        assertArrayEquals("<report/>\r\n".getBytes(StandardCharsets.US_ASCII),
                (byte[]) extract(new DmarcBot(), "extractDmarcReport",
                        header + prefix + ".XML" + end + "\r\n\r\n<report/>\r\n"));
        assertEquals("{}\r\n", extract(new TlsrptBot(), "extractTlsrptReport",
                header + prefix + ".JSON" + end + "\r\n\r\n{}\r\n"));
    }

    @Test
    void typeNameFallbackAndMissingFilenameKeepDispatchContracts() throws Exception {
        assertArrayEquals("<report/>\r\n".getBytes(StandardCharsets.US_ASCII),
                (byte[]) extract(new DmarcBot(), "extractDmarcReport",
                        "Content-Type: application/octet-stream; name*=UTF-8''report.xml\r\n\r\n<report/>\r\n"));
        assertEquals("{}\r\n", extract(new TlsrptBot(), "extractTlsrptReport",
                "Content-Type: application/octet-stream; name*=UTF-8''report.json\r\n\r\n{}\r\n"));
        assertNull(extract(new DmarcBot(), "extractDmarcReport",
                "Content-Type: application/octet-stream\r\n\r\n<report/>\r\n"));
        assertNull(extract(new TlsrptBot(), "extractTlsrptReport",
                "Content-Type: application/octet-stream\r\n\r\n{}\r\n"));
    }

    @Test
    void reportBotsSkipPartsWithUnparseableContentType() throws Exception {
        String raw = "Content-Type: multipart/report; boundary=b\r\n\r\n"
                + "--b\r\nContent-Type:\r\n\r\n<report/>\r\n"
                + "--b\r\nContent-Type: (comment)\r\n\r\n{}\r\n--b--\r\n";
        assertNull(extract(new DmarcBot(), "extractDmarcReport", raw));
        assertNull(extract(new TlsrptBot(), "extractTlsrptReport", raw));
        assertNull(extract(new ForensicBot(), "extractForensicReport", raw));
    }

    @Test
    void forensicConsumerUsesOriginalHeaderBlockNotBodyOrDescendant() throws Exception {
        String headers = "From: sender@example.test\r\nSubject: original\r\nX-Note: first\r\n\tsecond\r\n";
        String raw = "Content-Type: multipart/report; boundary=b\r\n\r\n"
                + "--b\r\nContent-Type: message/feedback-report\r\n\r\nFeedback-Type: auth-failure\r\n"
                + "--b\r\nContent-Type: message/rfc822\r\nContent-Disposition: attachment\r\n\r\n"
                + headers + "\r\nSubject: body only\r\n--b--\r\n";
        Object value = extract(new ForensicBot(), "extractForensicReport", raw);
        assertInstanceOf(Map.class, value);
        Map<?, ?> report = (Map<?, ?>) value;
        assertEquals("auth-failure", report.get("feedbackType"));
        assertEquals(headers, report.get("originalHeaders"));
        assertEquals("original", report.get("subject"));
    }

    @Test
    void forensicHeaderSourcesDoNotMatchSubstringOrOverwriteOuterSource() throws Exception {
        String raw = "Content-Type: multipart/mixed; boundary=outer\r\n\r\n"
                + "--outer\r\nContent-Type: message/rfc822\r\n\r\n"
                + "X-Subject: not the subject\r\nSubject: outer\r\n"
                + "Content-Type: multipart/mixed; boundary=inner\r\n\r\n"
                + "--inner\r\nContent-Type: message/rfc822\r\n\r\n"
                + "Subject: inner\r\n\r\nBody\r\n--inner--\r\n--outer--\r\n";
        Map<?, ?> report = (Map<?, ?>) extract(new ForensicBot(), "extractForensicReport", raw);
        assertEquals("outer", report.get("subject"));
        assertFalse(((String) report.get("originalHeaders")).contains("Subject: inner"));
        Map<?, ?> headersOnly = (Map<?, ?>) extract(new ForensicBot(), "extractForensicReport",
                "Content-Type: text/rfc822-headers\r\n\r\nSubject: header source\r\n\r\nSubject: body\r\n");
        assertEquals("header source", headersOnly.get("subject"));
        assertEquals("Subject: header source\r\n", headersOnly.get("originalHeaders"));
    }

    @Test
    void forensicOriginalHeadersCrossReadBufferBoundaries() throws Exception {
        String headers = "X-Note: content\r\n".repeat(600) + "Subject: original\r\n";
        String raw = "Content-Type: multipart/report; boundary=b\r\n\r\n"
                + "--b\r\nContent-Type: message/feedback-report\r\n\r\nFeedback-Type: auth-failure\r\n"
                + "--b\r\nContent-Type: message/rfc822\r\n\r\n"
                + headers + "\r\nSubject: body only\r\n--b--\r\n";

        Map<?, ?> report = (Map<?, ?>) extract(new ForensicBot(), "extractForensicReport", raw);
        assertEquals(headers, report.get("originalHeaders"));
        assertEquals("original", report.get("subject"));
    }

    private static byte[] gzip(byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content);
        }
        return out.toByteArray();
    }

    private static byte[] zip(int entries, String name, byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (int i = 1; i < entries; i++) {
                zip.putNextEntry(new ZipEntry("padding" + i + ".txt"));
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry(name));
            zip.write(content);
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private static String attachment(String contentType, byte[] content) {
        return "Content-Type: " + contentType + "\r\nContent-Transfer-Encoding: base64\r\n\r\n"
                + Base64.getMimeEncoder().encodeToString(content) + "\r\n";
    }

    @Test
    void reportBotsStopReadingDecompressionBombs() throws Exception {
        byte[] bomb = new byte[BotHelper.MAX_REPORT_BYTES + 1];
        assertNull(extract(new DmarcBot(), "extractDmarcReport", attachment("application/gzip", gzip(bomb))));
        assertNull(extract(new DmarcBot(), "extractDmarcReport", attachment("application/zip", zip(1, "r.xml", bomb))));
        assertNull(extract(new TlsrptBot(), "extractTlsrptReport", attachment("application/tlsrpt+gzip", gzip(bomb))));

        // An entry passed over is inflated too.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("a.bin"));
            zip.write(bomb);
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("r.xml"));
            zip.write("<report/>".getBytes(StandardCharsets.US_ASCII));
            zip.closeEntry();
        }
        assertNull(extract(new DmarcBot(), "extractDmarcReport", attachment("application/zip", out.toByteArray())));
    }

    @Test
    void reportBotsReadReportsWithinLimits() throws Exception {
        byte[] xml = "<report/>".getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(xml, (byte[]) extract(new DmarcBot(), "extractDmarcReport",
                attachment("application/gzip", gzip(xml))));
        assertArrayEquals(xml, (byte[]) extract(new DmarcBot(), "extractDmarcReport",
                attachment("application/zip", zip(BotHelper.MAX_ZIP_ENTRIES, "r.xml", xml))));
        assertNull(extract(new DmarcBot(), "extractDmarcReport",
                attachment("application/zip", zip(BotHelper.MAX_ZIP_ENTRIES + 1, "r.xml", xml))));
        assertEquals("{}", extract(new TlsrptBot(), "extractTlsrptReport",
                attachment("application/tlsrpt+gzip", gzip("{}".getBytes(StandardCharsets.US_ASCII)))));
    }
}
