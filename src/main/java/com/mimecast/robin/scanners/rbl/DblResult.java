package com.mimecast.robin.scanners.rbl;

import java.util.List;

/**
 * Result of a domain blocklist (DBL) lookup for a single domain + provider pair.
 */
public class DblResult {

    private final String domain;
    private final String dblProvider;
    private final boolean listed;
    private final List<String> responseRecords;
    private final boolean failed;

    public DblResult(String domain, String dblProvider, boolean listed, List<String> responseRecords) {
        this(domain, dblProvider, listed, responseRecords, false);
    }

    /**
     * A result whose lookup may have failed, such as on a DNS timeout or the DBL refusing the query.
     * <p>A failed lookup is not listed, and says nothing about the domain.
     */
    public DblResult(String domain, String dblProvider, boolean listed, List<String> responseRecords, boolean failed) {
        this.failed = failed;
        this.domain = domain;
        this.dblProvider = dblProvider;
        this.listed = listed;
        this.responseRecords = responseRecords;
    }

    public String getDomain() { return domain; }
    public String getDblProvider() { return dblProvider; }
    public boolean isListed() { return listed; }
    public boolean isFailed() { return failed; }
    public List<String> getResponseRecords() { return responseRecords; }
}
