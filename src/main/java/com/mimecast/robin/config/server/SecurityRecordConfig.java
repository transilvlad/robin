package com.mimecast.robin.config.server;

import com.mimecast.robin.config.ConfigFoundation;

import java.util.Map;
import java.util.Set;

/**
 * Configuration for the optional per-message security record.
 */
public final class SecurityRecordConfig extends ConfigFoundation {
    private static final Set<String> FAILURE_ACTIONS = Set.of("continue", "defer", "reject");

    public SecurityRecordConfig(Map<String, Object> map) {
        super(map);
    }

    public boolean isEnabled() {
        return getPgsql().getBooleanProperty("enabled", false);
    }

    public String getOnFailure() {
        String action = getStringProperty("onFailure", "continue");
        if (!FAILURE_ACTIONS.contains(action)) {
            throw new IllegalArgumentException("securityRecord onFailure must be continue, defer or reject");
        }
        return action;
    }

    public PgsqlConfig getPgsql() {
        return new PgsqlConfig(getMapProperty("pgsql"));
    }

    public void validate() {
        getOnFailure();
        if (isEnabled()) getPgsql().validate();
    }

    public static final class PgsqlConfig extends ConfigFoundation {
        private PgsqlConfig(Map<String, Object> map) {
            super(map);
        }

        public String getJdbcUrl() {
            return getStringProperty("jdbcUrl", "jdbc:postgresql://localhost:5432/robin");
        }

        public String getUsername() {
            return getStringProperty("username", "robin");
        }

        public String getPassword() {
            return getStringProperty("password", "");
        }

        public String getTableName() {
            String tableName = getStringProperty("tableName", "robin_security_record");
            if (!tableName.matches("[a-z_][a-z0-9_]{0,34}")) {
                throw new IllegalArgumentException("securityRecord tableName must be a lowercase SQL identifier of at most 35 characters");
            }
            return tableName;
        }

        public int getRetentionMonths() {
            return Math.toIntExact(getLongProperty("retentionMonths", 12, 1, 120));
        }

        public int getMaxPoolSize() {
            return Math.toIntExact(getLongProperty("maxPoolSize", 4, 1, 16));
        }

        public int getWriteTimeoutMillis() {
            return Math.toIntExact(getLongProperty("writeTimeoutMillis", 5000, 250, 30000));
        }

        public void validate() {
            if (!getJdbcUrl().startsWith("jdbc:postgresql://")) {
                throw new IllegalArgumentException("securityRecord jdbcUrl must use PostgreSQL");
            }
            if (getUsername().isBlank() || getPassword().isBlank()) {
                throw new IllegalArgumentException("securityRecord PostgreSQL username and secret password are required");
            }
            getTableName();
            getRetentionMonths();
            getMaxPoolSize();
            getWriteTimeoutMillis();
        }
    }
}
