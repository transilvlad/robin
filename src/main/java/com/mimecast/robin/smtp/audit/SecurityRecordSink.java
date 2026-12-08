package com.mimecast.robin.smtp.audit;

import java.sql.SQLException;
import java.util.List;

/**
 * Persists security record operations.
 */
public interface SecurityRecordSink {
    void persist(List<SecurityRecordOperation> operations) throws SQLException;

    /**
     * Periodic housekeeping such as retention; called from the background writer only.
     */
    default void maintain() throws SQLException {
    }
}