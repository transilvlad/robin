package com.mimecast.robin.mx.client;

import com.mimecast.robin.config.server.DnsConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.mx.MailRoutingException;
import com.mimecast.robin.mx.assets.DnsRecord;
import com.mimecast.robin.mx.assets.SimpleDnsRecord;
import com.mimecast.robin.mx.assets.StsRecord;
import com.mimecast.robin.mx.assets.StsReport;
import com.mimecast.robin.mx.assets.XBillDnsRecord;
import com.mimecast.robin.mx.util.LocalDnsResolver;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.xbill.DNS.*;
import org.xbill.DNS.Record;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * XBill Dns Record Client.
 * <p>DNS TXT record lookup client implementation specific for MTA-STS.
 * <p>Uses DNS Java library.
 * <p>A custom resolver can be provided via Lookup.setDefaultResolver().
 * <p>One such resolver is provided for testing purposes.
 * <p>Lookups use the default cache of class IN, which the {@code dns} configuration sets up.
 *
 * @see Lookup
 * @see LocalDnsResolver
 */
public class XBillDnsRecordClient implements DnsRecordClient {
    private static final Logger log = LogManager.getLogger(XBillDnsRecordClient.class);

    static final int PTR_CACHE_MAX_ENTRIES = 10000;

    /**
     * LRU cache of PTR results keyed by IP, so a flood of clients from new addresses cannot grow it
     * without bound.
     */
    @SuppressWarnings("serial")
    private static final Map<String, PtrCacheEntry> PTR_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PtrCacheEntry> eldest) {
                    return size() > PTR_CACHE_MAX_ENTRIES;
                }
            });

    /**
     * PTR Cache Entry.
     * <p>Holds cached PTR record value and expiry timestamp.
     */
    private static class PtrCacheEntry {
        final String value; // Null means miss.
        final long expiresAt;

        PtrCacheEntry(String value, long expiresAt) {
            this.value = value;
            this.expiresAt = expiresAt;
        }
    }

    /**
     * Gets DNS TXT MTA-STS record.
     * <p>Will query the <i>_mta-sts.</i> subdomain of the domain provided.
     * <p>If multiple MTA-STS records found it will return none.
     *
     * @param domain Domain string.
     * @return Optional of StsRecord instance.
     */
    @Override
    public Optional<StsRecord> getStsRecord(String domain) {
        Record[] recordList = getRecord("_mta-sts." + domain, Type.TXT);
        if (recordList != null) {
            List<StsRecord> records = new ArrayList<>();
            for (org.xbill.DNS.Record entry : recordList) {
                StsRecord record = new StsRecord(domain, entry.rdataToString());

                if (record.getVersion() != null && record.getVersion().equalsIgnoreCase("STSv1")) {
                    records.add(record);
                }
            }

            if (records.size() == 1) {
                return Optional.of(records.getFirst());
            }
        }

        return Optional.empty();
    }

    /**
     * Gets DNS TXT TLSRPT record.
     * <p>Will query the <i>_smtp._tls.</i> subdomain of the domain provided.
     * <p>If multiple TLSRPT records found it will return none.
     *
     * @param domain Domain string.
     * @return Optional of StsReport instance.
     */
    @Override
    public Optional<StsReport> getRptRecord(String domain) {
        Record[] recordList = getRecord("_smtp._tls." + domain, Type.TXT);
        if (recordList != null) {
            List<StsReport> records = new ArrayList<>();
            for (org.xbill.DNS.Record entry : recordList) {
                StsReport record = new StsReport(entry.rdataToString());

                if (record.getVersion() != null && record.getVersion().equalsIgnoreCase("TLSRPTv1")) {
                    records.add(record);
                }
            }

            if (records.size() == 1) {
                return Optional.of(records.getFirst());
            }
        }

        return Optional.empty();
    }

    /**
     * Gets A MX records.
     *
     * @param domain Domain string.
     * @return Optional of List of MXRecord instances.
     */
    public Optional<List<DnsRecord>> getARecords(String domain) {
        List<DnsRecord> records = resolveAddressRecords(domain, new HashSet<>(), 0);
        return records.isEmpty() ? Optional.empty() : Optional.of(records);
    }

    /**
     * Gets DNS MX records.
     * <p>Will query for MX records of the domain provided.
     * <p>When no MX records are present, can apply RFC 5321 implicit fallback to
     * the domain's A/AAAA records (configurable).
     * <p>If a Null MX (MX 0 .) is published and Null MX hard-fail is enabled,
     * this method returns empty and no fallback is attempted (RFC 7505).
     *
     * @param domain Domain string.
     * @return Optional of List of MXRecord instances.
     */
    public Optional<List<DnsRecord>> getMxRecords(String domain) {
        Record[] recordList = getRecord(domain, Type.MX);
        if (recordList != null) {
            List<DnsRecord> records = new ArrayList<>();
            for (org.xbill.DNS.Record record : recordList) {
                if (record instanceof MXRecord) {
                    records.add(new XBillDnsRecord(record));
                }
            }

            if (!records.isEmpty()) {
                if (isNullMx(records)) {
                    if (dnsConfig().isMxNullMxHardFailEnabled()) {
                        log.warn("Null MX detected for domain {}, skipping implicit fallback", domain);
                        return Optional.empty();
                    }
                    log.warn("Null MX detected for domain {}, but hard-fail disabled by config", domain);
                }
                return Optional.of(records);
            }
        }

        if (!dnsConfig().isMxImplicitFallbackEnabled()) {
            log.debug("Implicit MX fallback disabled for domain {}", domain);
            return Optional.empty();
        }

        Optional<List<DnsRecord>> addresses = getARecords(domain);
        if (addresses.isPresent()) {
            // RFC 5321 implicit MX: if no MX exists, treat the domain itself as the mail exchanger.
            return Optional.of(List.of(new SimpleDnsRecord(domain, 0)));
        }
        return Optional.empty();
    }

    /**
     * Resolves delivery MX records without treating DNS outages or Null MX as
     * absence of MX data. Unlike the exploratory lookup API, failures are explicit.
     */
    public List<DnsRecord> getDeliveryMxRecords(String domain) {
        Record[] mx = getDeliveryRecords(domain, Type.MX);
        List<DnsRecord> records = new ArrayList<>();
        for (Record record : mx) {
            if (record instanceof MXRecord) {
                records.add(new XBillDnsRecord(record));
            }
        }
        if (isNullMx(records)) {
            throw new MailRoutingException("Domain publishes Null MX: " + domain, true);
        }
        if (!records.isEmpty()) {
            return records;
        }
        if (!dnsConfig().isMxImplicitFallbackEnabled()) {
            throw new MailRoutingException("No MX records for " + domain, true);
        }
        MailRoutingException addressFailure = null;
        for (int type : new int[]{Type.A, Type.AAAA}) {
            try {
                if (getDeliveryRecords(domain, type).length > 0) {
                    return List.of(new SimpleDnsRecord(domain, 0));
                }
            } catch (MailRoutingException e) {
                if (addressFailure == null || !e.isPermanent()) {
                    addressFailure = e;
                }
            }
        }
        if (addressFailure != null) {
            throw addressFailure;
        }
        throw new MailRoutingException("No MX or address records for " + domain, true);
    }

    private Record[] getDeliveryRecords(String domain, int type) {
        try {
            Lookup lookup = new Lookup(Name.fromString(domain, Name.root), type);
            lookup.setResolver(Lookup.getDefaultResolver());
            Record[] records = lookup.run();
            if (lookup.getResult() == Lookup.HOST_NOT_FOUND) {
                throw new MailRoutingException("NXDOMAIN: " + domain, true);
            }
            if (lookup.getResult() != Lookup.SUCCESSFUL && lookup.getResult() != Lookup.TYPE_NOT_FOUND) {
                throw new MailRoutingException("DNS lookup failed for " + domain + ": "
                        + lookup.getErrorString(), false);
            }
            return records != null ? records : new Record[0];
        } catch (TextParseException e) {
            throw new MailRoutingException("Invalid destination domain: " + domain, true);
        }
    }

    public boolean isAuthenticatedMx(String domain, List<DnsRecord> mxRecords) {
        if (!dnsConfig().isTrustAuthenticatedData()) {
            return false;
        }
        try {
            Message query = Message.newQuery(Record.newRecord(Name.fromString(domain, Name.root), Type.MX, DClass.IN));
            query.addRecord(new OPTRecord(1232, 0, 0, ExtendedFlags.DO), Section.ADDITIONAL);
            Message response = Lookup.getDefaultResolver().send(query);
            if (response.getRcode() != Rcode.NOERROR && response.getRcode() != Rcode.NXDOMAIN) {
                throw new MailRoutingException("MX validation lookup failed for " + domain, false);
            }
            if (!response.getHeader().getFlag(Flags.AD)) {
                return false;
            }
            Set<String> authenticated = new HashSet<>();
            for (Record record : response.getSection(Section.ANSWER)) {
                if (record instanceof MXRecord mx && mx.getName().equals(query.getQuestion().getName())) {
                    authenticated.add(mx.getPriority() + ":" + mx.getTarget().toString(true).toLowerCase(java.util.Locale.ROOT));
                }
            }
            return !mxRecords.isEmpty() && mxRecords.stream().allMatch(mx ->
                    authenticated.contains(mx.getPriority() + ":" + mx.getValue().replaceFirst("\\.$", "")
                            .toLowerCase(java.util.Locale.ROOT)));
        } catch (IOException e) {
            throw new MailRoutingException("MX validation lookup failed for " + domain + ": " + e.getMessage(), false);
        }
    }

    /**
     * Gets DNS PTR record for a given IP address.
     *
     * @param ipAddress IPv4/IPv6 string.
     * @return Optional with the first PTR target (FQDN) if present.
     */
    public Optional<String> getPtrRecord(String ipAddress) {
        PtrCacheEntry cached = PTR_CACHE.get(ipAddress);
        if (cached != null && cached.expiresAt > Instant.now().toEpochMilli()) {
            return cached.value == null ? Optional.empty() : Optional.of(cached.value);
        }

        try {
            Name addr = org.xbill.DNS.ReverseMap.fromAddress(ipAddress);
            Record[] records = getRecord(addr.toString(true), Type.PTR);
            if (records != null) {
                for (org.xbill.DNS.Record record : records) {
                    if (record instanceof PTRRecord) {
                        String target = ((PTRRecord) record).getTarget().toString(true);
                        cachePtr(ipAddress, target);
                        return Optional.of(target);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("PTR lookup failed for {}: {}", ipAddress, e.getMessage());
        }
        cachePtr(ipAddress, null);
        return Optional.empty();
    }

    /**
     * Gets DNS TXT record.
     *
     * @param uri  Lookup URI string.
     * @param type Lookup type int.
     * @return Optional of StsRecord instance.
     */
    private Record[] getRecord(String uri, int type) {
        try {
            Lookup lookup = new Lookup(Name.fromString(uri, Name.root), type);
            // Use default resolver (respects Lookup.setDefaultResolver() for tests)
            // Falls back to ExtendedResolver if no default is set
            Resolver resolver = Lookup.getDefaultResolver();
            if (resolver == null) {
                resolver = new ExtendedResolver();
            }
            lookup.setResolver(resolver);
            return lookup.run();
        } catch (Exception e) {
            log.error("Record URI could not resolve: {} - {}", uri, e.getMessage());
        }

        return new org.xbill.DNS.Record[0];
    }

    /**
     * Caches PTR lookup result.
     *
     * @param ipAddress IP address string.
     * @param value     PTR target string.
     */
    static void cachePtr(String ipAddress, String value) {
        long ttlMs = Config.getServer().getDnsNegativeTtl() * 1000L;
        long expires = Instant.now().toEpochMilli() + ttlMs;
        PTR_CACHE.put(ipAddress, new PtrCacheEntry(value, expires));
    }

    /**
     * @return How many PTR results are cached.
     */
    static int ptrCacheSize() {
        return PTR_CACHE.size();
    }

    private void collectAddressRecords(List<DnsRecord> out, Record[] recordList) {
        if (recordList == null) return;
        for (org.xbill.DNS.Record record : recordList) {
            if (record instanceof ARecord || record instanceof AAAARecord) {
                out.add(new XBillDnsRecord(record));
            }
        }
    }

    private List<DnsRecord> resolveAddressRecords(String domain, Set<String> seen, int depth) {
        if (domain == null || domain.isBlank() || depth > 8) {
            return List.of();
        }

        String normalized = domain.endsWith(".")
                ? domain.substring(0, domain.length() - 1)
                : domain;
        String key = normalized.toLowerCase();
        if (!seen.add(key)) {
            return List.of();
        }

        List<DnsRecord> records = new ArrayList<>();
        collectAddressRecords(records, getRecord(normalized, Type.A));
        collectAddressRecords(records, getRecord(normalized, Type.AAAA));
        if (!records.isEmpty()) {
            return records;
        }

        Record[] cnameRecords = getRecord(normalized, Type.CNAME);
        if (cnameRecords != null) {
            for (Record record : cnameRecords) {
                if (record instanceof CNAMERecord cname) {
                    List<DnsRecord> aliasRecords = resolveAddressRecords(cname.getTarget().toString(true), seen, depth + 1);
                    if (!aliasRecords.isEmpty()) {
                        return aliasRecords;
                    }
                }
            }
        }

        return List.of();
    }

    private boolean isNullMx(List<DnsRecord> records) {
        for (DnsRecord record : records) {
            String value = record.getValue();
            if (record.getPriority() == 0 && ".".equals(value)) {
                return true;
            }
        }
        return false;
    }

    private DnsConfig dnsConfig() {
        try {
            return Config.getServer().getDnsConfig();
        } catch (Exception e) {
            return new DnsConfig(null);
        }
    }
}
