package com.mimecast.robin.config;

import java.io.IOException;
import java.io.Serial;
import java.util.Map;

/**
 * Config generic implemetation.
 */
public class BasicConfig extends ConfigFoundation {

    /**
     * Fixed to the value of earlier releases, so queued envelopes that hold one stay readable.
     */
    @Serial
    private static final long serialVersionUID = -3066739134155692712L;

    /**
     * Constructs a new BasicConfig instance with given path.
     *
     * @param path Configuration pathj.
     * @throws IOException Unable to read file.
     */
    @SuppressWarnings("rawtypes")
    public BasicConfig(String path) throws IOException {
        super(path);
    }

    /**
     * Constructs a new BasicConfig instance with given map.
     *
     * @param map Configuration map.
     */
    @SuppressWarnings("rawtypes")
    public BasicConfig(Map map) {
        super(map);
    }
}
