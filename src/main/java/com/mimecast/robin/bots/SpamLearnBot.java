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
import java.nio.file.Files;
import java.util.ArrayList;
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
                switch (learn(endpoint, message, connection, botDefinition)) {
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
            if (messages.size() >= limit) {
                log.warn("{} bot takes the first {} attached messages of a report and leaves the rest", getName(), limit);
                break;
            }
            byte[] content = content(part);
            if (content.length > 0) {
                messages.add(content);
            }
        }
        return messages;
    }

    /**
     * Sends one message to the Rspamd controller's learn API.
     *
     * @param endpoint      Base URL of the Rspamd controller.
     * @param message       Raw message.
     * @param connection    SMTP connection, for Magic replacement.
     * @param botDefinition Bot definition.
     * @return Outcome of the request.
     */
    Outcome learn(String endpoint, byte[] message, Connection connection, BotConfig.BotDefinition botDefinition) {
        String url = (endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint)
                + (spam ? "/learnspam" : "/learnham");
        try {
            Request.Builder request = new Request.Builder().url(url).post(RequestBody.create(message, MESSAGE));
            String password = Magic.configMagicReplace(botDefinition.getAuthValue(), connection.getSession());
            if (!password.isEmpty()) {
                request.header("Password", password);
            }
            Map<String, String> headers = botDefinition.getHeaders();
            if (headers != null) {
                for (Map.Entry<String, String> header : headers.entrySet()) {
                    request.header(header.getKey(), Magic.configMagicReplace(header.getValue(), connection.getSession()));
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
            log.warn("{} bot could not reach {}: {}", getName(), url, e.getMessage());
            return Outcome.FAILED;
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
