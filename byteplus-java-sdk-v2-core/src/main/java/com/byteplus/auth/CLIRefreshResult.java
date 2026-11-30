package com.byteplus.auth;

/**
 * Result of {@link CLIConfigCredentialProvider#refreshCliCredentials(String, String)}.
 */
public class CLIRefreshResult {
    private final CredentialValue value;
    private final boolean refreshed;
    private final boolean persisted;
    private final Exception persistError;

    CLIRefreshResult(CredentialValue value, boolean refreshed, boolean persisted,
                               Exception persistError) {
        this.value = value;
        this.refreshed = refreshed;
        this.persisted = persisted;
        this.persistError = persistError;
    }

    /** Usable credentials. */
    public CredentialValue getValue() {
        return value;
    }

    /** True when an OAuth refresh was performed; false when the cached token was still valid. */
    public boolean isRefreshed() {
        return refreshed;
    }

    /** True when the refreshed token was written back to the token cache. */
    public boolean isPersisted() {
        return persisted;
    }

    /**
     * Reason the refreshed token could not be written back (e.g. unwritable
     * directory, disk full). The credentials are still usable and the next
     * process will refresh again. When another process is writing back, the
     * cache was deleted by logout, or it was already updated by another
     * process, nothing is written: {@link #isPersisted()} is false and this
     * returns null.
     */
    public Exception getPersistError() {
        return persistError;
    }
}
