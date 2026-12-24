package com.mimecast.robin.mx;

import com.mimecast.robin.config.BasicConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.EmailDelivery;
import com.mimecast.robin.smtp.security.SecureMxRecord;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.transaction.SessionTransactionList;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Resolves a queued recipient domain at delivery time, keeping per-MX TLS policy.
 */
public class MXDelivery {
    private final MXResolver resolver;
    private final Function<SecureMxRecord, List<String>> addresses;
    private final Consumer<Session> sender;

    public MXDelivery() {
        this(new MXResolver(), session -> new EmailDelivery(session).send());
    }

    MXDelivery(MXResolver resolver, Consumer<Session> sender) {
        this(resolver, mx -> new MXServer(mx.getHostname(), mx.getPriority()).getIpAddresses(), sender);
    }

    /**
     * @param addresses Resolves the addresses of an MX host.
     */
    MXDelivery(MXResolver resolver, Function<SecureMxRecord, List<String>> addresses, Consumer<Session> sender) {
        this.resolver = resolver;
        this.addresses = addresses;
        this.sender = sender;
    }

    /**
     * Gets how many MX hosts a delivery may look up and how many addresses it may try, from
     * {@code relay.maxMxCandidates} (default 16), none when it is below 0.
     */
    static int candidateLimit(BasicConfig relay) {
        return (int) Math.clamp(relay.getLongProperty("maxMxCandidates", 16L), 0L, Integer.MAX_VALUE);
    }

    /**
     * Whether the delivery has run past its deadline, recording that it has unless an attempt
     * already did; no further MX is then resolved or tried.
     */
    private static boolean pastDeadline(Session queued, SessionTransactionList result) {
        long deadline = queued.getDeadlineEpochMillis();
        if (deadline <= 0 || System.currentTimeMillis() < deadline) {
            return false;
        }
        if (result.getErrors().stream().noneMatch(error -> EmailDelivery.DEADLINE_ERROR.equals(error.getResponse()))) {
            result.addTransaction("SMTP", EmailDelivery.DEADLINE_ERROR, true);
        }
        return true;
    }

    public void deliver(Session queued) {
        SessionTransactionList result = queued.getSessionTransactionList();
        result.clear();
        if (queued.getMx() == null || queued.getMx().size() != 1) {
            throw new IllegalArgumentException("MX delivery requires one queued recipient domain");
        }
        try {
            List<SecureMxRecord> records = new ArrayList<>(resolver.resolveDeliveryMx(queued.getMx().getFirst()));
            records.sort(Comparator.comparingInt(SecureMxRecord::getPriority));
            int candidates = 0;
            int limit = candidateLimit(Config.getServer().getRelay());
            // Hosts past the limit are not resolved either, whether or not they have addresses, as
            // a domain's owner may list any number of them.
            for (SecureMxRecord mx : records.subList(0, Math.min(records.size(), limit))) {
                if (candidates >= limit || pastDeadline(queued, result)) {
                    break;
                }
                for (String address : addresses.apply(mx)) {
                    if (++candidates > limit || pastDeadline(queued, result)) {
                        break;
                    }
                    Session attempt = new Session().setDirection(queued.getDirection())
                            .setEhlo(Config.getServer().getHostname())
                            .setMx(List.of(address)).setPort(25).setTls(true)
                            .setSecurityPolicy(mx.getSecurityPolicy())
                            .setBind(queued.getBind()).setConnectTimeout(queued.getConnectTimeout())
                            .setTimeout(queued.getTimeout()).setExtendedTimeout(queued.getExtendedTimeout())
                            .setReplyListener(queued.getReplyListener())
                            .setDeadlineEpochMillis(queued.getDeadlineEpochMillis());
                    // Delivery borrows queue-owned envelopes; never close/delete their sources here.
                    queued.getEnvelopes().forEach(attempt::addEnvelope);
                    // Set first, so a reply listener of the queued session sees the server that replies.
                    queued.setFriendRdns(mx.getHostname()).setFriendAddr(address);
                    sender.accept(attempt);
                    result.clear();
                    result.getTransactions().addAll(attempt.getSessionTransactionList().getTransactions());
                    result.getEnvelopes().addAll(attempt.getSessionTransactionList().getEnvelopes());
                    // Once MAIL has started, DATA may have committed; do not duplicate on another MX.
                    if (!result.getEnvelopes().isEmpty()) {
                        return;
                    }
                }
            }
            if (result.getErrors().isEmpty()) {
                result.addTransaction("DNS", "451 4.4.3 No reachable MX address", true);
            }
        } catch (MailRoutingException e) {
            result.addTransaction("DNS", (e.isPermanent() ? "550 5.1.2 " : "451 4.4.3 ") + e.getMessage(), true);
        }
    }
}
