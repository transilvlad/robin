package com.mimecast.robin.signing;

import com.mimecast.robin.config.server.RspamdConfig.DkimSigningConfig;
import com.mimecast.robin.scanners.DkimSigningLookup;
import com.mimecast.robin.signing.DkimSigningMetrics.Reason;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * DKIM keys of the {@code file} key source: selectors from the signing query, keys from {@code keyPath} files.
 * <p>A key file is read for every message, so a rotated key is used at once, without a restart.
 */
public class FileDkimKeySource implements DkimKeySource {
    private final DkimSigningConfig config;
    private final String keyPathTemplate;

    /**
     * Constructs a new FileDkimKeySource.
     *
     * @param config DKIM signing configuration.
     */
    public FileDkimKeySource(DkimSigningConfig config) {
        this.config = config;
        this.keyPathTemplate = config.getKeyPath();
    }

    @Override
    public List<SigningKey> lookup(String senderDomain) throws DkimLookupException {
        List<String[]> rows;
        try {
            rows = DkimSigningLookup.getInstance(config).lookup(senderDomain);
        } catch (SQLException e) {
            throw new DkimLookupException(Reason.LOOKUP_FAILED, e.getMessage(), e);
        }
        List<SigningKey> keys = new ArrayList<>(rows.size());
        for (String[] row : rows) {
            String domain = row[0];
            String selector = row[1];
            String keyPath = keyPathTemplate.replace("$domain", domain).replace("$selector", selector);
            keys.add(new SigningKey(domain, selector, keyPath, () -> Files.readString(Path.of(keyPath))));
        }
        return keys;
    }
}
