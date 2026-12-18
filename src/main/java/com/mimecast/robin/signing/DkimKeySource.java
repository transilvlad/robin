package com.mimecast.robin.signing;

import java.io.IOException;
import java.util.List;

/**
 * Where the DKIM selectors and private keys a sender domain is signed with come from.
 *
 * @see FileDkimKeySource
 * @see RobinAdminDkimKeySource
 */
public interface DkimKeySource {

    /**
     * Looks up the keys to sign a sender domain's mail with.
     *
     * @param senderDomain Sender domain (e.g., "example.com").
     * @return Keys to sign with, one signature each; empty if the domain is not signed.
     * @throws DkimLookupException When the keys cannot be looked up, its reason telling whether to defer.
     */
    List<SigningKey> lookup(String senderDomain) throws DkimLookupException;

    /**
     * A signing domain and selector, and its private key.
     *
     * @param domain   Signing domain ({@code d=}).
     * @param selector Selector ({@code s=}).
     * @param source   Where the key comes from, for logs; never the key itself.
     * @param pem      Reads the PEM private key.
     */
    record SigningKey(String domain, String selector, String source, PemReader pem) {
    }

    /**
     * Reads a PEM private key.
     */
    @FunctionalInterface
    interface PemReader {
        /**
         * @return PEM private key.
         * @throws IOException If the key is missing or cannot be read.
         */
        String read() throws IOException;
    }
}
