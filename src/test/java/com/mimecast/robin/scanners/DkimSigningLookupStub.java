package com.mimecast.robin.scanners;

import java.lang.reflect.Field;
import java.util.List;

/**
 * Signing lookup answering every sender domain with the same rows, for tests outside this package.
 * <p>{@link DkimSigningLookup#close()} removes it.
 */
public final class DkimSigningLookupStub extends DkimSigningLookup {
    private final List<String[]> rows;

    private DkimSigningLookupStub(List<String[]> rows) {
        super(null, "");
        this.rows = rows;
    }

    @Override
    public List<String[]> lookup(String domain) {
        return rows;
    }

    /**
     * Makes a stub answering with the given rows the shared lookup.
     *
     * @param rows {@code [domain, selector]} pairs.
     */
    public static void install(List<String[]> rows) throws ReflectiveOperationException {
        DkimSigningLookup.close();
        Field field = DkimSigningLookup.class.getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, new DkimSigningLookupStub(rows));
    }
}
