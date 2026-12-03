package com.byteplus.auth;

import com.byteplus.ApiException;
import com.google.gson.Gson;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;

/**
 * SSO {@link Provider} that resolves STS credentials from the {@code bp sso login}
 * token cache via CloudIdentity OAuth and Portal GetRoleCredentials.
 *
 * <p>Contract:
 * <ul>
 *   <li>The token cache is re-read from disk on every refresh, so tokens
 *       refreshed by {@code bp} or other processes are reused. When the cache
 *       was deleted ({@code bp sso logout}) refresh fails instead of reusing an
 *       old refresh_token.</li>
 *   <li>Fast path: if the cached access_token is outside the 60-second expiry
 *       buffer, the OAuth refresh is skipped; Portal GetRoleCredentials is
 *       still called to obtain the STS credentials.</li>
 *   <li>Slow path: exchanges the cached refresh_token at CloudIdentity OAuth.
 *       By default the new token is kept in memory only; when {@code persist}
 *       is enabled it is written back following the shared cache protocol
 *       ({@link CLITokenCacheStore}) before Portal GetRoleCredentials is
 *       called. Role STS credentials are kept in memory only.</li>
 * </ul>
 */
class SsoRefreshProvider implements Provider {

    private static final String PROVIDER_NAME = "CLIConfigCredentialProvider";
    private static final long EXPIRE_BUFFER_SECONDS = 60;
    /** Fields that must be unchanged on disk for a write-back to proceed. */
    private static final String[] BASELINE_KEYS = {
            "start_url", "session_name", "client_id", "client_secret",
            "access_token", "refresh_token", "expires_at",
    };

    private final String accountId;
    private final String roleName;
    private final String region;
    private final Path tokenCachePath;
    private final boolean persist;
    private final SsoPortalClientFactory clientFactory;

    private CredentialValue credentials;
    private long expirationEpoch;
    private CLITokenCacheStore.RefreshOutcome outcome = new CLITokenCacheStore.RefreshOutcome();

    SsoRefreshProvider(Path tokenCachePath, String accountId, String roleName, String region,
                       boolean persist) {
        this(tokenCachePath, accountId, roleName, region, persist, DEFAULT_FACTORY);
    }

    /** Test-only constructor accepting a client factory for HTTP injection. */
    SsoRefreshProvider(Path tokenCachePath, String accountId, String roleName, String region,
                       boolean persist, SsoPortalClientFactory clientFactory) {
        this.tokenCachePath = tokenCachePath;
        this.accountId = accountId;
        this.roleName = roleName;
        this.region = region;
        this.persist = persist;
        this.clientFactory = clientFactory;
    }

    @Override
    public boolean isExpired() {
        if (credentials == null || expirationEpoch == 0) {
            return true;
        }
        return System.currentTimeMillis() / 1000 + EXPIRE_BUFFER_SECONDS >= expirationEpoch;
    }

    @Override
    public CredentialValue retrieve() throws ApiException {
        if (credentials == null) {
            throw new ApiException(PROVIDER_NAME
                    + ": SSO credentials not refreshed; call refresh() first or use CredentialProvider");
        }
        return credentials;
    }

    /** Refresh / write-back result of the latest {@link #refresh()}. */
    CLITokenCacheStore.RefreshOutcome lastOutcome() {
        return outcome;
    }

    @Override
    public void refresh() throws ApiException {
        outcome = new CLITokenCacheStore.RefreshOutcome();
        JsonObject raw = loadCacheFromDisk();
        SsoTokenCache tokenCache;
        try {
            tokenCache = new Gson().fromJson(raw, SsoTokenCache.class);
        } catch (Exception e) {
            throw new ApiException(PROVIDER_NAME + ": failed to parse SSO token cache"
                    + " - please run 'bp sso login'. Cause: " + e.getMessage());
        }
        // A missing access_token is treated as expired and refreshed with the refresh_token.
        String accessToken = tokenCache.getAccessToken();
        if (!isNullOrEmpty(accessToken) && !isTokenExpired(tokenCache.getExpiresAt())) {
            fetchRoleCredentials(accessToken);
            return;
        }

        SsoPortalClient.OAuthTokenResponse resp;
        try {
            resp = doRefreshAccessToken(tokenCache);
        } catch (InvalidGrantException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": SSO refresh token rejected by OAuth server; please run 'bp sso login'."
                    + " underlying error: " + e.getMessage());
        }
        String expiresAt = Instant.now().plusSeconds(resp.expiresIn)
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        outcome.refreshed = true;
        if (persist) {
            JsonObject patch = new JsonObject();
            patch.addProperty("access_token", resp.accessToken);
            patch.addProperty("expires_at", expiresAt);
            if (!isNullOrEmpty(resp.refreshToken)) {
                patch.addProperty("refresh_token", resp.refreshToken);
            }
            CLITokenCacheStore.persistRefreshedToken(tokenCachePath, raw, BASELINE_KEYS, patch,
                    PROVIDER_NAME, outcome);
        }

        fetchRoleCredentials(resp.accessToken);
    }

    private void fetchRoleCredentials(String accessToken) throws ApiException {
        SsoPortalClient portalClient = clientFactory.create(region);
        SsoPortalClient.RoleCredentialsResult creds;
        try {
            creds = portalClient.getRoleCredentials(accessToken, accountId, roleName);
        } catch (ApiException e) {
            throw new ApiException(PROVIDER_NAME + ": SSO Portal GetRoleCredentials failed"
                    + " - please run 'bp sso login' if the token is expired. Cause: " + e.getMessage());
        }

        long expirationSeconds = (creds.expiration > 0)
                ? normalizeTimestamp(creds.expiration)
                : System.currentTimeMillis() / 1000 + 3600;
        credentials = new CredentialValue(creds.accessKeyId, creds.secretAccessKey,
                creds.sessionToken, PROVIDER_NAME);
        expirationEpoch = expirationSeconds;
    }

    private SsoPortalClient.OAuthTokenResponse doRefreshAccessToken(SsoTokenCache cache)
            throws ApiException, InvalidGrantException {
        String refreshToken = cache.getRefreshToken();
        if (isNullOrEmpty(refreshToken)) {
            throw new ApiException(PROVIDER_NAME
                    + ": SSO token cache missing refresh_token, please run 'bp sso login'");
        }
        long clientSecretExpiresAt = cache.getClientSecretExpiresAt();
        if (clientSecretExpiresAt > 0) {
            long expSeconds = normalizeTimestamp(clientSecretExpiresAt);
            if (System.currentTimeMillis() / 1000 >= expSeconds) {
                throw new ApiException(PROVIDER_NAME
                        + ": SSO refresh token has expired, please run 'bp sso login'");
            }
        }
        String clientId = cache.getClientId();
        String clientSecret = cache.getClientSecret();
        if (isNullOrEmpty(clientId) || isNullOrEmpty(clientSecret)) {
            throw new ApiException(PROVIDER_NAME
                    + ": SSO token cache missing client_id or client_secret, please run 'bp sso login'");
        }

        SsoPortalClient portalClient = clientFactory.create(region);
        try {
            return portalClient.refreshToken(clientId, clientSecret, refreshToken);
        } catch (ApiException e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (msg.contains("invalid_grant") || msg.contains("InvalidGrant")
                    || msg.contains("status 400") || msg.contains("status 401")) {
                throw new InvalidGrantException(msg);
            }
            throw new ApiException(PROVIDER_NAME
                    + ": SSO access token refresh failed, please run 'bp sso login'. Cause: " + msg);
        }
    }

    private JsonObject loadCacheFromDisk() throws ApiException {
        if (tokenCachePath == null) {
            throw new ApiException(PROVIDER_NAME
                    + ": SSO cache path not available; please run 'bp sso login'");
        }
        try {
            return CLITokenCacheStore.readObject(tokenCachePath);
        } catch (NoSuchFileException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": SSO token cache file not found: " + tokenCachePath
                    + ", please run 'bp sso login'");
        } catch (IOException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": failed to read SSO token cache: " + tokenCachePath
                    + " - please run 'bp sso login'. Cause: " + e.getMessage());
        }
    }

    /** True when {@code expiresAt} is missing, unparsable or within the expiry buffer. */
    private static boolean isTokenExpired(String expiresAt) {
        if (isNullOrEmpty(expiresAt)) {
            return true;
        }
        try {
            Instant exp = Instant.parse(expiresAt.trim());
            return !Instant.now().plusSeconds(EXPIRE_BUFFER_SECONDS).isBefore(exp);
        } catch (java.time.format.DateTimeParseException e) {
            return true;
        }
    }

    private static long normalizeTimestamp(long ts) {
        if (ts >= 1_000_000_000_000_000_000L) {
            return ts / 1_000_000_000L;
        } else if (ts >= 1_000_000_000_000_000L) {
            return ts / 1_000_000L;
        } else if (ts >= 1_000_000_000_000L) {
            return ts / 1_000L;
        }
        return ts;
    }

    private static boolean isNullOrEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static class InvalidGrantException extends Exception {
        InvalidGrantException(String msg) {
            super(msg);
        }
    }

    /** Pluggable client factory; production uses DEFAULT_FACTORY. */
    interface SsoPortalClientFactory {
        SsoPortalClient create(String region);
    }

    private static final SsoPortalClientFactory DEFAULT_FACTORY =
            new SsoPortalClientFactory() {
                @Override
                public SsoPortalClient create(String region) {
                    return new SsoPortalClient(region);
                }
            };
}
