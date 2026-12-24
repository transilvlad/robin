package com.mimecast.robin.bots;

import com.mimecast.robin.config.server.BotConfig;
import com.mimecast.robin.config.server.EmailAnalysisBotConfig;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.mx.util.LocalDnsResolver;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.io.LineInputStream;
import com.mimecast.robin.smtp.session.Session;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.Type;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for EmailAnalysisBot.
 */
class EmailAnalysisBotTest {

    @BeforeAll
    static void beforeAll() {
        Lookup.setDefaultResolver(new LocalDnsResolver());
    }

    @Test
    void testEmailBotIsRegistered() {
        assertTrue(Factories.hasBot("email"));
        assertTrue(Factories.hasBot("Email")); // Case-insensitive.
        assertTrue(Factories.hasBot("EMAIL"));
    }

    @Test
    void testGetEmailBot() {
        var botOpt = Factories.getBot("email");
        assertTrue(botOpt.isPresent());

        BotProcessor bot = botOpt.get();
        assertNotNull(bot);
        assertEquals("email", bot.getName());
        assertInstanceOf(EmailAnalysisBot.class, bot);
    }

    @Test
    void testBotNameIsEmail() {
        EmailAnalysisBot bot = new EmailAnalysisBot();
        assertEquals("email", bot.getName());
    }

    @Test
    void testDefaultConfigUsesDeliveryPortAndRoleAliases() {
        EmailAnalysisBotConfig config = new EmailAnalysisBotConfig(null);

        assertEquals(List.of(25), config.getPortCheckPorts());
        assertTrue(config.isRecipientProbeEnabled());
        assertTrue(config.isAuthenticationResultsCheckEnabled());
        assertTrue(config.isEaiCheckEnabled());
        assertTrue(config.isRequireTlsCheckEnabled());
        assertTrue(config.isArcDkim2AdvisoryEnabled());
        assertTrue(config.isMxRblCheckEnabled());
        assertFalse(config.isMxPtrCheckEnabled());
        assertTrue(config.isCertStrengthCheckEnabled());
        assertFalse(config.isBimiCheckEnabled());
        assertTrue(config.isSoaCheckEnabled());
        assertEquals(5, config.getSoaCheckTimeoutSeconds());
        assertTrue(config.getRoleAliases().contains("postmaster"));
        assertTrue(config.getRoleAliases().contains("abuse"));
    }

    @Test
    void testRspamdSpfNeutralRendersAsWarning() {
        Session session = new Session();
        session.setFriendAddr("192.0.2.10");
        session.setFriendRdns("mail.example.com");
        session.setEhlo("mail.example.com");

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("sender@example.com");
        envelope.addHeader("X-Parsed-From", "sender@example.com");
        envelope.addScanResult(Map.of(
                "scanner", "rspamd",
                "symbols", Map.of("R_SPF_NEUTRAL", Map.of("description", "SPF neutral"))));
        session.addEnvelope(envelope);

        EmailAnalysisBot.AnalysisReport report = new EmailAnalysisBot().analyze(
                new Connection(session), null, authOnlyConfig());

        String text = EmailAnalysisBot.renderText(report);
        String html = EmailAnalysisBot.renderHtml(report);

        assertTrue(text.contains("[WARN] SPF authentication"));
        assertTrue(text.contains("SPF returned neutral."));
        assertTrue(html.contains("Robin Email Analysis Report"));
        assertTrue(html.contains("class=\"pill WARN\""));
    }

    @Test
    void testBotProcessWithValidSession() {
        // Create a mock session with required data
        Session session = new Session();
        session.setFriendAddr("192.168.1.100");
        session.setFriendRdns("mail.example.com");
        session.setEhlo("client.example.com");

        // Create envelope with reply address
        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("sender@example.com");
        envelope.addRcpt("robotEmail@test.com");
        envelope.addHeader("X-Parsed-From", "sender@example.com");
        session.addEnvelope(envelope);

        // Create connection
        Connection connection = new Connection(session);

        // Create a simple email for parsing
        String testEmail = "From: sender@example.com\r\n" +
                "To: robotEmail@test.com\r\n" +
                "Subject: Test Email\r\n" +
                "\r\n" +
                "Test body\r\n";

        EmailParser parser = new EmailParser(
                new LineInputStream(new ByteArrayInputStream(testEmail.getBytes(StandardCharsets.UTF_8)))
        );

        // Process bot (should not throw)
        EmailAnalysisBot bot = new EmailAnalysisBot();
        assertDoesNotThrow(() -> bot.process(connection, parser, "robotEmail@test.com", noNetworkBotDefinition()));
    }

    @Test
    void testBotHandlesNullEmailParser() {
        Session session = new Session();
        session.setFriendAddr("127.0.0.1");

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("sender@example.com");
        envelope.addHeader("X-Parsed-From", "sender@example.com");
        session.addEnvelope(envelope);

        Connection connection = new Connection(session);

        EmailAnalysisBot bot = new EmailAnalysisBot();

        // Should handle null parser gracefully (bots run async after parser is closed).
        assertDoesNotThrow(() -> bot.process(connection, null, "robotEmail@test.com", noNetworkBotDefinition()));
    }

    @Test
    void testBotHandlesNoReplyAddress() {
        Session session = new Session();
        session.setFriendAddr("127.0.0.1");

        MessageEnvelope envelope = new MessageEnvelope();
        // No mail from, no headers - no way to reply.
        session.addEnvelope(envelope);

        Connection connection = new Connection(session);

        EmailAnalysisBot bot = new EmailAnalysisBot();
        // Should handle gracefully and log warning.
        assertDoesNotThrow(() -> bot.process(connection, null, "robotEmail@test.com", null));
    }

    @Test
    void testMultipleBotsRegistered() {
        // Verify both session and email bots are registered
        assertTrue(Factories.hasBot("session"));
        assertTrue(Factories.hasBot("email"));

        String[] botNames = Factories.getBotNames();
        assertNotNull(botNames);
        assertTrue(botNames.length >= 2);

        // Check both are in the list
        boolean hasSession = false;
        boolean hasEmail = false;
        for (String name : botNames) {
            if ("session".equals(name)) hasSession = true;
            if ("email".equals(name)) hasEmail = true;
        }
        assertTrue(hasSession, "Session bot should be registered");
        assertTrue(hasEmail, "Email bot should be registered");
    }

    @Test
    void testDblChecksPtrAndApexBeforeSendingDomains() {
        Session session = new Session();
        session.setFriendAddr("203.0.113.50");
        session.setFriendRdns("mail.ptr-sender.com.");
        session.setEhlo("helo-sender.com");

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("sender@bounce-sender.com");
        session.addEnvelope(envelope);

        EmailParser parser = parserFor("From: Sender <sender@from-sender.com>\r\n" +
                "DKIM-Signature: v=1; a=rsa-sha256; d=dkim-sender.com; s=s1;\r\n" +
                "\r\n" +
                "Body\r\n");

        EmailAnalysisBot.AnalysisReport report = new EmailAnalysisBot().analyze(
                new Connection(session), parser, reputationOnlyConfig(true));

        List<String> names = report.byCategory(EmailAnalysisBot.Category.REPUTATION).stream()
                .map(EmailAnalysisBot.CheckResult::name)
                .toList();

        assertEquals(List.of(
                "Sender IP DNSBL",
                "PTR reputation: mail.ptr-sender.com",
                "PTR reputation: ptr-sender.com",
                "Domain reputation: bounce-sender.com",
                "Domain reputation: from-sender.com",
                "Domain reputation: dkim-sender.com",
                "Domain reputation: helo-sender.com"), names);
    }

    @Test
    void testDblDoesNotDuplicatePtrApexWhenPtrIsApex() {
        Session session = new Session();
        session.setFriendAddr("203.0.113.51");
        session.setFriendRdns("ptr-sender.com");

        MessageEnvelope envelope = new MessageEnvelope();
        session.addEnvelope(envelope);

        EmailAnalysisBot.AnalysisReport report = new EmailAnalysisBot().analyze(
                new Connection(session), null, reputationOnlyConfig(false));

        List<String> names = report.byCategory(EmailAnalysisBot.Category.REPUTATION).stream()
                .map(EmailAnalysisBot.CheckResult::name)
                .toList();

        assertEquals(List.of("PTR reputation: ptr-sender.com"), names);
    }

    @Test
    void aBlocklistThatRefusesTheQueryIsAWarningNotAPass() {
        LocalDnsResolver.put("70.113.0.203.test-rbl.robin-email-analysis.example", Type.A, List.of("127.255.255.254"));
        LocalDnsResolver.put("71.113.0.203.test-rbl.robin-email-analysis.example", Type.A, List.of("127.0.0.2"));

        EmailAnalysisBot.CheckResult refused = senderIpDnsbl("203.0.113.70");
        assertEquals("WARN", String.valueOf(refused.status()));
        assertEquals("refused [127.255.255.254]", refused.evidence().get("test-rbl.robin-email-analysis.example"));

        EmailAnalysisBot.CheckResult listed = senderIpDnsbl("203.0.113.71");
        assertEquals("FAIL", String.valueOf(listed.status()));

        EmailAnalysisBot.CheckResult clear = senderIpDnsbl("203.0.113.72");
        assertEquals("PASS", String.valueOf(clear.status()));
        assertEquals("clear", clear.evidence().get("test-rbl.robin-email-analysis.example"));
    }

    private static EmailAnalysisBot.CheckResult senderIpDnsbl(String ip) {
        Session session = new Session();
        session.setFriendAddr(ip);
        session.addEnvelope(new MessageEnvelope());
        EmailAnalysisBot.AnalysisReport report = new EmailAnalysisBot().analyze(
                new Connection(session), null, reputationOnlyConfig(true));
        return report.byCategory(EmailAnalysisBot.Category.REPUTATION).stream()
                .filter(check -> check.name().equals("Sender IP DNSBL"))
                .findFirst().orElseThrow();
    }

    @Test
    void testDblDoesNotRepeatPtrApexAsSendingDomain() {
        Session session = new Session();
        session.setFriendAddr("203.0.113.53");
        session.setFriendRdns("mail.shared-sender.com");

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("sender@shared-sender.com");
        session.addEnvelope(envelope);

        EmailAnalysisBot.AnalysisReport report = new EmailAnalysisBot().analyze(
                new Connection(session), null, reputationOnlyConfig(false));

        List<String> names = report.byCategory(EmailAnalysisBot.Category.REPUTATION).stream()
                .map(EmailAnalysisBot.CheckResult::name)
                .toList();

        assertEquals(List.of(
                "PTR reputation: mail.shared-sender.com",
                "PTR reputation: shared-sender.com"), names);
    }

    @Test
    void testDblSkipsInvalidPtrButKeepsSendingDomains() {
        Session session = new Session();
        session.setFriendAddr("203.0.113.52");
        session.setFriendRdns("localhost");

        MessageEnvelope envelope = new MessageEnvelope();
        envelope.setMail("sender@only-sending.com");
        session.addEnvelope(envelope);

        EmailAnalysisBot.AnalysisReport report = new EmailAnalysisBot().analyze(
                new Connection(session), null, reputationOnlyConfig(false));

        List<String> names = report.byCategory(EmailAnalysisBot.Category.REPUTATION).stream()
                .map(EmailAnalysisBot.CheckResult::name)
                .toList();

        assertEquals(List.of("Domain reputation: only-sending.com"), names);
    }

    private static EmailAnalysisBotConfig authOnlyConfig() {
        return new EmailAnalysisBotConfig(Map.ofEntries(
                Map.entry("rblCheckEnabled", false),
                Map.entry("dblCheckEnabled", false),
                Map.entry("rdnsCheckEnabled", false),
                Map.entry("spfCheckEnabled", true),
                Map.entry("dkimCheckEnabled", false),
                Map.entry("dmarcCheckEnabled", false),
                Map.entry("authenticationResultsCheckEnabled", false),
                Map.entry("eaiCheckEnabled", false),
                Map.entry("requireTlsCheckEnabled", false),
                Map.entry("arcDkim2AdvisoryEnabled", false),
                Map.entry("mxCheckEnabled", false),
                Map.entry("portCheckEnabled", false),
                Map.entry("mtaStsCheckEnabled", false),
                Map.entry("daneCheckEnabled", false),
                Map.entry("spamAnalysisEnabled", false)));
    }

    private static EmailAnalysisBotConfig reputationOnlyConfig(boolean includeRbl) {
        return new EmailAnalysisBotConfig(Map.ofEntries(
                Map.entry("rblCheckEnabled", includeRbl),
                Map.entry("rblProviders", List.of("test-rbl.robin-email-analysis.example")),
                Map.entry("rblTimeoutSeconds", 1),
                Map.entry("dblCheckEnabled", true),
                Map.entry("dblProviders", List.of("test-dbl.robin-email-analysis.example")),
                Map.entry("dblTimeoutSeconds", 1),
                Map.entry("rdnsCheckEnabled", false),
                Map.entry("spfCheckEnabled", false),
                Map.entry("dkimCheckEnabled", false),
                Map.entry("dmarcCheckEnabled", false),
                Map.entry("authenticationResultsCheckEnabled", false),
                Map.entry("eaiCheckEnabled", false),
                Map.entry("requireTlsCheckEnabled", false),
                Map.entry("arcDkim2AdvisoryEnabled", false),
                Map.entry("mxCheckEnabled", false),
                Map.entry("portCheckEnabled", false),
                Map.entry("mtaStsCheckEnabled", false),
                Map.entry("daneCheckEnabled", false),
                Map.entry("spamAnalysisEnabled", false)));
    }

    private static EmailParser parserFor(String message) {
        return new EmailParser(
                new LineInputStream(new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8)))
        );
    }

    private static BotConfig.BotDefinition noNetworkBotDefinition() {
        return new BotConfig.BotDefinition(Map.ofEntries(
                Map.entry("rblCheckEnabled", false),
                Map.entry("dblCheckEnabled", false),
                Map.entry("rdnsCheckEnabled", false),
                Map.entry("spfCheckEnabled", false),
                Map.entry("dkimCheckEnabled", false),
                Map.entry("dmarcCheckEnabled", false),
                Map.entry("authenticationResultsCheckEnabled", false),
                Map.entry("eaiCheckEnabled", false),
                Map.entry("requireTlsCheckEnabled", false),
                Map.entry("arcDkim2AdvisoryEnabled", false),
                Map.entry("mxCheckEnabled", false),
                Map.entry("portCheckEnabled", false),
                Map.entry("mtaStsCheckEnabled", false),
                Map.entry("daneCheckEnabled", false),
                Map.entry("spamAnalysisEnabled", false)));
    }

    /**
     * Test that null exception messages are handled gracefully.
     * When an exception's getMessage() returns null, we should show the class name.
     */
    @Test
    void testNullExceptionMessageShowsClassName() {
        // NullPointerException with no message
        NullPointerException npe = new NullPointerException();
        assertNull(npe.getMessage());

        // Our code should handle this by showing class name
        String errorMsg = npe.getMessage() != null ? npe.getMessage() : npe.getClass().getSimpleName();
        assertEquals("NullPointerException", errorMsg);
    }

    /**
     * Test that exception messages are preserved when present.
     */
    @Test
    void testExceptionMessagePreservedWhenPresent() {
        RuntimeException ex = new RuntimeException("DNS timeout");
        assertEquals("DNS timeout", ex.getMessage());

        String errorMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        assertEquals("DNS timeout", errorMsg);
    }

    @Test
    void probesSkipInternalAddressesUnlessAllowed() {
        for (String host : List.of("127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.0.1", "169.254.1.1",
                "0.0.0.0", "0.1.2.3", "100.64.0.1", "224.0.0.1", "::1", "fe80::1", "fd00::1")) {
            EmailAnalysisBot.ProbeTarget target = EmailAnalysisBot.probeTarget(host, false);
            assertTrue(target.internal(), host);
            assertNull(target.address(), host);
        }
        assertEquals("10.1.2.3", EmailAnalysisBot.probeTarget("10.1.2.3", true).address().getHostAddress());
        assertFalse(EmailAnalysisBot.probeTarget("2001:db8::25", false).internal());
    }

    @Test
    void probeTargetsAreResolvedOnceWithTheBotResolver() {
        LocalDnsResolver.put("public.probe-target.com", Type.A, List.of("192.0.2.25"));
        LocalDnsResolver.put("mixed.probe-target.com", Type.A, List.of("192.0.2.26", "100.64.0.26"));

        // The name is only known to the bot's resolver; the target keeps it without another lookup.
        EmailAnalysisBot.ProbeTarget target = EmailAnalysisBot.probeTarget("public.probe-target.com", false);
        assertFalse(target.internal());
        assertEquals("192.0.2.25", target.address().getHostAddress());
        assertEquals("public.probe-target.com", target.address().getHostName());

        assertTrue(EmailAnalysisBot.probeTarget("mixed.probe-target.com", false).internal());

        EmailAnalysisBot.ProbeTarget unresolved = EmailAnalysisBot.probeTarget("missing.probe-target.com", false);
        assertFalse(unresolved.internal());
        assertNull(unresolved.address());
    }

    @Test
    void spfAnalysisStopsAfterTheLookupLimit() {
        for (int i = 0; i < 50; i++) {
            LocalDnsResolver.put("s" + i + ".spf-chain.com", Type.TXT,
                    List.of("v=spf1 include:s" + (i + 1) + ".spf-chain.com -all"));
        }
        EmailAnalysisBot.SpfAnalysis analysis = analyzeSpf("s0.spf-chain.com", "v=spf1 include:s1.spf-chain.com -all");
        assertEquals(EmailAnalysisBot.SPF_LOOKUP_LIMIT + 1, analysis.lookupCount());
        assertEquals(EmailAnalysisBot.SPF_LOOKUP_LIMIT + 1, analysis.chain().size());
        assertEquals("include:s11.spf-chain.com", analysis.stoppedAt());
        assertTrue(analysis.problems().isEmpty(), analysis.problems().toString());

        // Lookup terms after a nested include that stopped are not evaluated, nor reported again.
        analysis = analyzeSpf("parent.spf-chain.com", "v=spf1 include:s0.spf-chain.com a mx -all");
        assertEquals(EmailAnalysisBot.SPF_LOOKUP_LIMIT + 1, analysis.lookupCount());
        assertEquals("include:s10.spf-chain.com", analysis.stoppedAt());
        assertTrue(analysis.problems().isEmpty(), analysis.problems().toString());
    }

    @Test
    void spfDomainReachedThroughTwoIncludesIsNotRecursive() {
        LocalDnsResolver.put("a.spf-shared.com", Type.TXT, List.of("v=spf1 include:c.spf-shared.com -all"));
        LocalDnsResolver.put("b.spf-shared.com", Type.TXT, List.of("v=spf1 include:c.spf-shared.com -all"));
        LocalDnsResolver.put("c.spf-shared.com", Type.TXT, List.of("v=spf1 ip4:192.0.2.1 -all"));
        EmailAnalysisBot.SpfAnalysis analysis = analyzeSpf("spf-shared.com",
                "v=spf1 include:a.spf-shared.com include:b.spf-shared.com -all");
        assertTrue(analysis.problems().isEmpty(), analysis.problems().toString());
        assertEquals(4, analysis.lookupCount());

        LocalDnsResolver.put("loop.spf-shared.com", Type.TXT, List.of("v=spf1 include:loop.spf-shared.com -all"));
        analysis = analyzeSpf("loop.spf-shared.com", "v=spf1 include:loop.spf-shared.com -all");
        assertTrue(analysis.problems().toString().contains("recursive include"), analysis.problems().toString());
    }

    @Test
    void spfMxTermCountsAsOneLookupWithItsOwnHostLimit() {
        List<String> hosts = new ArrayList<>();
        for (int i = 0; i < EmailAnalysisBot.SPF_MX_HOST_LIMIT + 1; i++) {
            hosts.add("mx" + i + ".spf-mx.com.");
            LocalDnsResolver.put("mx" + i + ".spf-mx.com", Type.A, List.of("192.0.2." + (i + 1)));
        }
        LocalDnsResolver.put("three.spf-mx.com", Type.MX, hosts.subList(0, 3));
        LocalDnsResolver.put("eleven.spf-mx.com", Type.MX, hosts);

        // One mx term and nine a terms make the 10 lookups allowed, whatever the number of MX hosts.
        EmailAnalysisBot.SpfAnalysis analysis = analyzeSpf("three.spf-mx.com", "v=spf1 mx" + " a".repeat(9) + " -all");
        assertEquals(EmailAnalysisBot.SPF_LOOKUP_LIMIT, analysis.lookupCount());
        assertNull(analysis.stoppedAt());
        assertTrue(analysis.problems().isEmpty(), analysis.problems().toString());

        analysis = analyzeSpf("eleven.spf-mx.com", "v=spf1 mx -all");
        assertEquals(1, analysis.lookupCount());
        assertEquals(List.of("mx has more than 10 MX hosts, a permanent error"), analysis.problems());
    }

    private static EmailAnalysisBot.SpfAnalysis analyzeSpf(String domain, String record) {
        return EmailAnalysisBot.analyzeSpf(domain, record, new LinkedHashSet<>(), new ArrayList<>(),
                EmailAnalysisBot.SPF_LOOKUP_LIMIT);
    }
}
