package com.mimecast.robin.bots;

import com.mimecast.robin.config.server.BotConfig;
import com.mimecast.robin.mime.EmailParser;
import com.mimecast.robin.mime.headers.MimeHeader;
import com.mimecast.robin.mime.parts.FileMimePart;
import com.mimecast.robin.mime.parts.MimePart;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.util.Magic;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Spam and ham reporting bot.
 * <p>Users report a message by sending it, as an attachment, to a reporting address. Each enclosed
 * {@code message/rfc822} part is passed to the learn API of an Rspamd controller, as spam for the
 * {@code learnspam} bot and as ham for the {@code learnham} bot, so the statistics Rspamd scores
 * with follow what users report.
 * <p>The report itself is not learned unless {@code wholeMessage} is set: a message forwarded
 * inline carries the reporter's own headers and wording, not those of the mail reported.
 * <p>The endpoint is either the Rspamd controller itself or a service that keeps the reports and has
 * Rspamd learn them, such as Robin Admin, which then lists them with who reported each. Every request
 * says who reported the message and to which address, in headers Rspamd ignores.
 * <p>Nothing is retried and no reply is sent. A report that cannot be learned is logged.
 */
public class SpamLearnBot implements BotProcessor {
    private static final Logger log = LogManager.getLogger(SpamLearnBot.class);
    private static final MediaType MESSAGE = MediaType.parse("message/rfc822");

    /**
     * Bot name for reports of spam.
     */
    public static final String LEARN_SPAM = "learnspam";

    /**
     * Bot name for reports of ham.
     */
    public static final String LEARN_HAM = "learnham";

    /**
     * Header naming the reporting address a report was sent to.
     */
    public static final String REPORT_ADDRESS_HEADER = "X-Robin-Report-Address";

    /**
     * Header naming the authenticated user who sent a report; absent when the sender did not sign in.
     */
    public static final String REPORTER_HEADER = "X-Robin-Reporter";

    /**
     * Header carrying the UID of the session a report arrived in.
     */
    public static final String SESSION_HEADER = "X-Robin-Session";

    /**
     * Outcome of one learn request.
     */
    enum Outcome {
        LEARNED, ALREADY_KNOWN, FAILED
    }

    private final boolean spam;

    /**
     * Constructs a new SpamLearnBot instance.
     *
     * @param spam True to learn reports as spam, false to learn them as ham.
     */
    public SpamLearnBot(boolean spam) {
        this.spam = spam;
    }

    @Override
    public String getName() {
        return spam ? LEARN_SPAM : LEARN_HAM;
    }

    @Override
    public void process(Connection connection, EmailParser emailParser, String botAddress, BotConfig.BotDefinition botDefinition) {
        String endpoint = botDefinition != null ? botDefinition.getEndpoint() : "";
        if (endpoint.isEmpty()) {
            log.warn("{} bot has no endpoint configured, cannot learn the report sent to {}", getName(), botAddress);
            return;
        }
        if (emailParser == null) {
            log.warn("{} bot received null email parser, cannot process", getName());
            return;
        }

        String uid = connection.getSession().getUID();
        try {
            emailParser.parse();

            int limit = botDefinition.getMaxMessages();
            List<byte[]> messages = enclosedMessages(emailParser, limit);
            if (messages.isEmpty() && botDefinition.isWholeMessage()) {
                try (InputStream whole = connection.getSession().getEnvelopes().getLast().openMessageStream()) {
                    if (whole != null) {
                        messages.add(whole.readAllBytes());
                    }
                }
            }
            if (messages.isEmpty()) {
                log.info("{} bot found no attached message in the report sent to {} by {} (session {})",
                        getName(), botAddress, reporter(connection), uid);
                return;
            }

            int learned = 0;
            int known = 0;
            int failed = 0;
            for (byte[] message : messages) {
                switch (learn(endpoint, message, botAddress, connection, botDefinition)) {
                    case LEARNED -> learned++;
                    case ALREADY_KNOWN -> known++;
                    default -> failed++;
                }
            }
            log.info("{} bot handled the report sent to {} by {} (session {}): {} learned, {} already known, {} failed",
                    getName(), botAddress, reporter(connection), uid, learned, known, failed);
        } catch (Exception e) {
            log.error("Error processing {} bot for session UID: {}", getName(), uid, e);
        }
    }

    /**
     * Collects the messages enclosed in a report.
     * <p>The parser also lists the parts of an attached message, so a message attached to that one is left out:
     * it is learned as part of the message reported, not as a report of its own.
     *
     * @param emailParser Parsed report.
     * @param limit       Most messages to take.
     * @return Raw enclosed messages, in the order they appear.
     * @throws IOException Enclosed message unreadable.
     */
    List<byte[]> enclosedMessages(EmailParser emailParser, int limit) throws IOException {
        List<byte[]> messages = new ArrayList<>();
        for (MimePart part : emailParser.getParts()) {
            MimeHeader type = part.getHeader("Content-Type");
            if (type == null || !"message/rfc822".equals(type.getCleanValue().toLowerCase(Locale.ROOT))) {
                continue;
            }
            byte[] content = content(part);
            if (content.length == 0 || isEnclosed(content, messages)) {
                continue;
            }
            if (messages.size() >= limit) {
                log.warn("{} bot takes the first {} attached messages of a report and leaves the rest", getName(), limit);
                break;
            }
            messages.add(content);
        }
        return messages;
    }

    /**
     * Checks whether a message is within one already taken, which comes before its own parts.
     */
    private static boolean isEnclosed(byte[] content, List<byte[]> messages) {
        String text = new String(content, StandardCharsets.ISO_8859_1);
        return messages.stream().anyMatch(message -> new String(message, StandardCharsets.ISO_8859_1).contains(text));
    }

    /**
     * Sends one message to the learn API of the endpoint.
     *
     * @param endpoint      Base URL of the Rspamd controller, or of a service that answers as it does.
     * @param message       Raw message.
     * @param botAddress    Reporting address the report was sent to.
     * @param connection    SMTP connection, for Magic replacement.
     * @param botDefinition Bot definition.
     * @return Outcome of the request.
     */
    Outcome learn(String endpoint, byte[] message, String botAddress, Connection connection, BotConfig.BotDefinition botDefinition) {
        String url = (endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint)
                + (spam ? "/learnspam" : "/learnham");
        try {
            Request.Builder request = new Request.Builder().url(url).post(RequestBody.create(message, MESSAGE));
            Map<String, String> headers = new LinkedHashMap<>();
            putIfSendable(headers, REPORT_ADDRESS_HEADER, botAddress);
            // A sign-in that failed leaves its name on the session.
            if (connection.getSession().isAuth()) {
                putIfSendable(headers, REPORTER_HEADER, connection.getSession().getUsername());
            }
            putIfSendable(headers, SESSION_HEADER, connection.getSession().getUID());

            // Rspamd's controller takes its password in a header of its own; anything else signs in as the other bots do.
            String authType = botDefinition.getAuthType();
            if ("basic".equalsIgnoreCase(authType) || "bearer".equalsIgnoreCase(authType)) {
                BotEndpointCaller.addAuthentication(headers, connection, botDefinition);
            } else {
                String password = Magic.configMagicReplace(botDefinition.getAuthValue(), connection.getSession());
                if (!password.isEmpty()) {
                    headers.put("Password", password);
                }
            }
            BotEndpointCaller.addCustomHeaders(headers, connection, botDefinition);
            for (Map.Entry<String, String> header : headers.entrySet()) {
                try {
                    request.header(header.getKey(), header.getValue());
                } catch (IllegalArgumentException e) {
                    // The message of the exception shows the value, which may be a secret.
                    log.warn("{} bot has an invalid name or value of HTTP header: {}", getName(), header.getKey());
                    return Outcome.FAILED;
                }
            }

            try (Response response = BotEndpointCaller.client(botDefinition.isInsecure()).newCall(request.build()).execute()) {
                // Rspamd answers 208 for a message it has already learned as this class.
                if (response.code() == 208) {
                    return Outcome.ALREADY_KNOWN;
                }
                if (response.isSuccessful()) {
                    return Outcome.LEARNED;
                }
                log.warn("{} bot was refused by {} with HTTP {}", getName(), url, response.code());
                return Outcome.FAILED;
            }
        } catch (IOException | IllegalArgumentException e) {
            // Named, as the message of some is only a host name.
            log.warn("{} bot could not reach {}: {}: {}", getName(), url, e.getClass().getSimpleName(), e.getMessage());
            return Outcome.FAILED;
        }
    }

    /**
     * Adds a header describing the report, unless its value cannot be sent as one.
     * <p>An internationalised address is left out rather than failing the report.
     */
    private static void putIfSendable(Map<String, String> headers, String name, String value) {
        if (value != null && !value.isEmpty() && value.chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            headers.put(name, value);
        }
    }

    /**
     * Gets content bytes from a MIME part.
     */
    private static byte[] content(MimePart part) throws IOException {
        if (part instanceof FileMimePart filePart) {
            File file = filePart.getFile();
            if (file != null && file.exists()) {
                return Files.readAllBytes(file.toPath());
            }
        }
        byte[] bytes = part.getBytes();
        return bytes != null ? bytes : new byte[0];
    }

    /**
     * Names who sent the report, for the log.
     */
    private static String reporter(Connection connection) {
        String username = connection.getSession().getUsername();
        return username != null && !username.isEmpty() ? username : "an unauthenticated sender";
    }
}
