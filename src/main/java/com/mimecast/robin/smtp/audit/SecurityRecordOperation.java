package com.mimecast.robin.smtp.audit;

/**
 * A pending-record insert or a final-outcome upsert for the security record table.
 */
public record SecurityRecordOperation(Type type, SecurityRecord record) {
    public enum Type {
        INSERT,
        COMPLETE
    }
}