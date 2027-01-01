package com.mimecast.robin.smtp.connection;

import com.mimecast.robin.config.client.LoggingConfig;
import com.mimecast.robin.config.server.ScenarioConfig;
import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.config.server.UserConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.main.Factories;
import com.mimecast.robin.mx.client.XBillDnsRecordClient;
import com.mimecast.robin.smtp.EmailDelivery;
import com.mimecast.robin.smtp.EmailReceipt;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.audit.SmtpAuditContext;
import com.mimecast.robin.smtp.audit.SecurityRecord;
import com.mimecast.robin.smtp.audit.SecurityRecordWriter;
import com.mimecast.robin.smtp.io.LineInputStream;
import com.mimecast.robin.smtp.security.SecurityPolicy;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.util.InternalAddresses;
import com.mimecast.robin.util.Sleep;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.ThreadContext;

import javax.net.ssl.SSLSocket;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Connection controller.
 * <p>This is the single object that passes through all the implementations of the extensions used in a receipt or delivery.
 *
 * @see EmailDelivery
 * @see EmailReceipt
 */
public class Connection extends SmtpFoundation {
    private static final Logger log = LogManager.getLogger(Connection.class);
    private static final int SOCKET_PUSHBACK_BUFFER_SIZE = 8192;
    private static final XBillDnsRecordClient PTR_LOOKUP = new XBillDnsRecordClient();

    /**
     * Session instance.
     */
    protected final Session session;

    /**
     * Connection server.
     */
    private String server = null;

    /**
     * ScenarioConfig instance.
     */
    private ScenarioConfig scenario = null;

    /**
     * SMTP server audit context. Null for outbound client connections.
     */
    private SmtpAuditContext smtpAuditContext;
    private SecurityRecord pendingSecurityRecord;
    private String messageProtocol = "smtp";
    private int lastSmtpStatus;

    /**
     * [Server] Reply that takes the place of the command's own success reply, null for none.
     */
    private String successReply;

    /**
     * If the last line written was one of a multiline reply, with more lines to follow.
     */
    private boolean lastReplyContinues;

    /**
     * [Client] When the last connection attempt started, from {@link System#nanoTime()}, so the greeting can be timed.
     */
    private long connectStarted;

    /**
     * [Client] Constructs a new Connection instance with given Session.
     *
     * @param session Session instance.
     */
    @SuppressWarnings("unchecked")
    public Connection(Session session) {
        this.session = session;

        if (Config.getProperties().hasProperty("logging")) {
            LoggingConfig logging = new LoggingConfig(Config.getProperties().getMapProperty("logging"));
            this.logData = logging.getData();
        }
    }

    /**
     * [Server] Constructs a new Connection instance with given Socket.
     *
     * @param socket Socket instance.
     * @throws IOException Unable to communicate.
     */
    public Connection(Socket socket) throws IOException {
        this(socket, socket.getInetAddress());
    }

    /**
     * [Server] Constructs a new Connection instance with given Socket and client address.
     *
     * @param socket Socket instance.
     * @param client Client address, which differs from the socket's peer behind a load balancer.
     * @throws IOException Unable to communicate.
     */
    public Connection(Socket socket, InetAddress client) throws IOException {
        // Socket.
        this.socket = socket;
        setTimeout(DEFAULTTIMEOUT);

        // Streams.
        buildStreams();

        // Session.
        session = Factories.getSession();

        // Connection info.
        InetAddress localAddress = socket.getLocalAddress();
        String localHostAddress = localAddress.getHostAddress();
        session.setAddr(localHostAddress);
        session.setRdns(localHostAddress);

        String remoteHostAddress = client.getHostAddress();
        session.setFriendAddr(remoteHostAddress);
        if (InternalAddresses.isLocal(client)) {
            session.setFriendRdns(remoteHostAddress);
        } else {
            session.setFriendRdns(PTR_LOOKUP.getPtrRecord(remoteHostAddress).orElse(remoteHostAddress));
        }
    }

    /**
     * Connect to socket.
     * <p>Tries each server in the MX list in order, at least once, before giving up.
     * Retries beyond that start over from the first server after the session's delay.
     *
     * @throws IOException Unable to communicate.
     */
    public void connect() throws IOException {
        if (session.getMx() == null || session.getMx().isEmpty()) {
            throw new SmtpException("No MX to connect to");
        }

        int retry = Math.max(session.getRetry(), session.getMx().size());
        for (int i = 0; i < retry; i++) {
            try {
                server = session.getMx().get(i % session.getMx().size());
                log.info("Connecting to: {}:{}", server, session.getPort());
                connectStarted = System.nanoTime();

                socket = new Socket();
                if (StringUtils.isNotBlank(session.getBind())) {
                    log.info("Binding to: {}", session.getBind());
                    socket.bind(new InetSocketAddress(session.getBind(), 0));
                }
                socket.connect(getServerAddress(), this.session.getConnectTimeout());
                buildStreams();

                log.info("Connected to: {}:{}", server, session.getPort());

                setTimeout(session.getTimeout());
                String read = read("220");
                if (read.isEmpty()) {
                    // No reply: a connection error, as a server that never greets is.
                    throw new IOException("Connection closed before the greeting");
                }
                if (session.getReplyListener() != null) {
                    session.getReplyListener().run();
                }
                if (!read.startsWith("220")) {
                    if (i == retry - 1) {
                        session.getSessionTransactionList().addTransaction("SMTP", read, true);
                        throw new SmtpException("SMTP");
                    } else {
                        close(); // Retry.
                    }
                } else {
                    session.getSessionTransactionList().addTransaction("SMTP", read, false);
                    break;
                }
            } catch (Exception e) {
                if (i == retry - 1) {
                    throw e;
                }
                log.info("Connection error: {}", e.getMessage());
                close(); // A server that accepted but never greeted keeps its socket otherwise.
                if ((i + 1) % session.getMx().size() == 0) {
                    Sleep.nap(session.getDelay() * 1000);
                }
            }
        }
    }

    /**
     * Gets the address of the server to connect to.
     * <p>A server listed by IP address whose host name the session has keeps that name, which is the one
     * its certificate is checked for.
     *
     * @return Socket address.
     * @throws IOException Address not valid.
     */
    private InetSocketAddress getServerAddress() throws IOException {
        String hostname = session.getMxHostnames().get(server);
        return hostname == null ? new InetSocketAddress(server, session.getPort())
                : new InetSocketAddress(InetAddress.getByAddress(hostname, InetAddress.getByName(server).getAddress()),
                session.getPort());
    }

    /**
     * Build input/output streams.
     *
     * @throws IOException Unable to communicate.
     */
    public void buildStreams() throws IOException {
        ThreadContext.put("bCode", socket.getRemoteSocketAddress().toString());
        inc = new LineInputStream(socket.getInputStream(), SOCKET_PUSHBACK_BUFFER_SIZE);
        out = new DataOutputStream(socket.getOutputStream());
    }

    /**
     * Gets Session instance.
     *
     * @return Session instance.
     */
    public Session getSession() {
        return session;
    }

    /**
     * Enables bounded lifecycle auditing for an accepted SMTP server connection.
     *
     * @param listener Listener name.
     */
    public void enableSmtpAudit(String listener) {
        smtpAuditContext = new SmtpAuditContext(listener);
    }

    /**
     * Gets the audit context when lifecycle auditing is enabled.
     *
     * @return Audit context, or null for non-server connections.
     */
    public SmtpAuditContext getSmtpAuditContext() {
        return smtpAuditContext;
    }

    /**
     * Records a terminal DATA or BDAT result when auditing is enabled.
     */
    public void recordMessageOutcome(
            MessageEnvelope envelope,
            String protocol,
            String successfulOutcome,
            boolean processed,
            long bytes,
            long durationMillis) {
        if (smtpAuditContext != null) {
            smtpAuditContext.recordMessage(
                    session, envelope, protocol, successfulOutcome, processed, bytes, durationMillis);
        }
        SecurityRecordWriter.complete(this, envelope, protocol, successfulOutcome, processed,
                lastSmtpStatus, bytes, durationMillis);
    }

    public void setPendingSecurityRecord(SecurityRecord record) {
        pendingSecurityRecord = record;
    }

    public SecurityRecord getPendingSecurityRecord() {
        return pendingSecurityRecord;
    }

    /**
     * Marks the start of a terminal DATA or BDAT command so its own reply status is recorded.
     */
    public void startMessage(String protocol) {
        messageProtocol = protocol == null || protocol.isBlank() ? "smtp" : protocol;
        lastSmtpStatus = 0;
    }

    public String getMessageProtocol() {
        return messageProtocol;
    }

    /**
     * Gets the status code of the last reply written.
     *
     * @return Status code, or 0 if none was written.
     */
    public int getLastSmtpStatus() {
        return lastSmtpStatus;
    }

    /**
     * Sets the reply sent instead of the current command's own success reply.
     * <p>It replaces only a single line reply of the same kind (the same first two digits), so refusals,
     * intermediate replies and the capabilities of an EHLO are sent as they are.
     *
     * @param reply SMTP reply line without its line end, or null for none.
     * @return The reply set before, or null if there was none or it was sent.
     */
    public String setSuccessReply(String reply) {
        String unsent = successReply;
        successReply = reply;
        return unsent;
    }

    /**
     * Gets the bytes to write for a reply: the success reply set for the command, if this is what it replaces.
     *
     * @param bytes Reply bytes.
     * @return Bytes to write.
     */
    private byte[] replaceSuccessReply(byte[] bytes) {
        if (successReply == null || bytes == null || bytes.length < 4 || bytes[0] != '2'
                || bytes[1] != successReply.charAt(1) || bytes[3] != ' ' || lastReplyContinues) {
            return bytes;
        }
        byte[] replaced = (successReply + "\r\n").getBytes(StandardCharsets.UTF_8);
        successReply = null;
        return replaced;
    }

    @Override
    protected void write(byte[] bytes, boolean secret) throws IOException {
        bytes = replaceSuccessReply(bytes);
        super.write(bytes, secret);
        lastReplyContinues = bytes != null && bytes.length > 3 && bytes[3] == '-';
        if (bytes != null && bytes.length >= 3 && isDigit(bytes[0]) && isDigit(bytes[1]) && isDigit(bytes[2])) {
            lastSmtpStatus = (bytes[0] - '0') * 100 + (bytes[1] - '0') * 10 + (bytes[2] - '0');
        }
        if (smtpAuditContext != null) {
            smtpAuditContext.recordResponse(bytes);
        }
    }

    private static boolean isDigit(byte value) {
        return value >= '0' && value <= '9';
    }

    /**
     * Gets the session UID that replies carry.
     *
     * @return Session UID.
     */
    @Override
    protected String getUid() {
        return session != null ? session.getUID() : "";
    }

    /**
     * Gets security policy from session for TLS enforcement.
     *
     * @return SecurityPolicy or null if not set.
     */
    @Override
    protected SecurityPolicy getSecurityPolicy() {
        return session != null ? session.getSecurityPolicy() : null;
    }

    /**
     * Gets SSL socket peer host.
     *
     * @return String.
     */
    public String getPeerHost() {
        return socket instanceof SSLSocket ? ((SSLSocket) socket).getSession().getPeerHost() : "";
    }

    /**
     * Gets connection server.
     *
     * @param server Server name.
     * @return Server string.
     */
    public Connection setServer(String server) {
        this.server = server;
        return this;
    }

    /**
     * Gets connection server.
     *
     * @return Server string.
     */
    public String getServer() {
        return server;
    }

    /**
     * [Client] Gets when the last connection attempt started, from {@link System#nanoTime()}.
     *
     * @return Nanoseconds, or 0 before any attempt.
     */
    public long getConnectStarted() {
        return connectStarted;
    }

    /**
     * [Server] Gets server username.
     *
     * @param username Username string.
     * @return Optional of UserConfig.
     */
    public Optional<UserConfig> getUser(String username) {
        return Config.getServer().getUsers().getUser(username);
    }

    /**
     * Sets scenario.
     *
     * @param scenario Scenario instance.
     * @return Self.
     */
    public Connection setScenario(ScenarioConfig scenario) {
        this.scenario = scenario;
        return this;
    }

    /**
     * [Server] Gets scenarios for given HELO/EHLO.
     *
     * @return Optional of ScenarioConfig.
     */
    public Optional<ScenarioConfig> getScenario() {
        return scenario != null ? Optional.of(scenario) : Optional.ofNullable(Config.getServer())
                .map(ServerConfig::getScenarios)
                .map(s -> {
                    ScenarioConfig c = s.get(session.getEhlo());
                    return c != null ? c : s.get("*");
                });
    }

    /**
     * [Server] Aborts the mail transaction in progress (RSET, EHLO/HELO, STARTTLS).
     *
     * <p>The envelope of an unfinished transaction is dropped with its partial BDAT receipt, so
     * the next MAIL starts clean (RFC 5321 4.1.1.5). Envelopes whose message was received stay.
     * An upstream proxy connection that took part in the aborted transaction is closed, since it
     * still holds that transaction open; the next proxied recipient connects afresh.
     */
    public void reset() {
        var envelopes = session.getEnvelopes();
        if (envelopes.isEmpty() || envelopes.getLast().isTransactionEnded()) {
            return;
        }
        MessageEnvelope aborted = envelopes.removeLast();
        aborted.abortPendingReceipt();
        session.getProxyConnections().values().removeIf(delivery -> {
            if (!delivery.isForCurrentEnvelope(aborted)) {
                return false;
            }
            delivery.close();
            return true;
        });
        log.debug("Mail transaction reset: sender={}, recipients={}", aborted.getMail(), aborted.getRcpts().size());
    }
}
