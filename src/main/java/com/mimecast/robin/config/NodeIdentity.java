package com.mimecast.robin.config;

/**
 * Names this node for the features that tell nodes apart: the queue's {@code nodeId}
 * and the configuration store's {@code serverId}.
 * <p>A value in a feature's own configuration wins. Otherwise the feature takes the
 * {@code ROBIN_NODE_ID} environment variable, so one setting per node names it everywhere.
 */
public final class NodeIdentity {

    /**
     * Environment variable naming this node.
     */
    public static final String ENVIRONMENT_VARIABLE = "ROBIN_NODE_ID";

    private NodeIdentity() {
        throw new IllegalStateException("Static class");
    }

    /**
     * Gets a feature's node name, falling back to {@code ROBIN_NODE_ID}.
     *
     * @param configured Name from the feature's configuration, or blank.
     * @return Trimmed name, or empty when neither is set.
     */
    public static String orEnvironment(String configured) {
        return choose(configured, System.getenv(ENVIRONMENT_VARIABLE));
    }

    /**
     * Chooses the configured name over the environment's.
     *
     * @param configured  Name from the feature's configuration, or blank.
     * @param environment Value of {@code ROBIN_NODE_ID}, or null.
     * @return Trimmed name, or empty when neither is set.
     */
    static String choose(String configured, String environment) {
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        return environment == null ? "" : environment.trim();
    }
}
